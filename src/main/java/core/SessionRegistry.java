/*
 * HelloMusic - Local music server with Unix socket control plane and HTTP media stream
 * Copyright (C) 2026 Lu Jiafan
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 前端会话注册表：会话的「创建、心跳、断开、超时治理」的唯一拥有者。
 *
 * <p>原 {@link PlaybackService} 把会话治理与播放控制、队列管理、进度组装揉在一个类里，
 * 现拆出本类，只负责 {@code sessions} 这份状态及其生命周期；播放状态本身仍挂在每个
 * {@link ClientSession} 内的 {@link PlaybackSession} 上，由 {@link PlaybackEngine} /
 * {@link QueueManager} 通过 {@link #playbackSession(String)} 取用。</p>
 *
 * <p><b>会话标识约定：</b>每个「连接」的客户端由服务端下发一个<strong>高熵随机令牌</strong>
 * （128-bit，32 位十六进制），令牌即会话的唯一凭证——持有令牌才能操作对应会话，客户端之间
 * 因令牌不可预测而彼此隔离。此外，服务端在启动时<strong>内部自建一个「内置客户端」会话</strong>
 * （走与真实前端相同的令牌创建路径，仅多一个 {@link ClientSession#isBuiltin()} 标记），对外暴露
 * 固定代号 {@code "0"}：未携带 {@code sessionId} 的请求、历史别名 {@code "default"}，以及
 * 「兼容模式」（{@code enableHeartbeat=0}）的所有前端，都经 {@link #resolveToken(String)}
 * <strong>单一归一化入口</strong>映射到它。内置客户端即「一个带 builtin 标记的普通客户端」，
 * 不参与治理 / 不可断开，与其他前端令牌会话同构且不串台。</p>
 */
public class SessionRegistry {

    private static final Logger log = LoggerFactory.getLogger(SessionRegistry.class);

    /** 默认会话对外暴露的固定代号 "0"。未带 sessionId 的请求、兼容别名 "default"、兼容模式（enableHeartbeat=0）都路由到它。 */
    public static final String START_SESSION_ID = "0";
    /**
     * 兼容模式下历史遗留的对外别名，输入时归一化到 {@link #START_SESSION_ID}（输出恒为 "0"）。
     *
     * @deprecated 纯历史包袱，仅作向后兼容保留；新客户端请用 {@code "0"} 或走 {@code connect} 令牌流程。
     */
    @Deprecated
    public static final String COMPAT_SESSION_ALIAS = "default";

    /** 心跳期望间隔：客户端应每这么久上报一次心跳（毫秒）。 */
    private static final long HEARTBEAT_EXPECTED_MS = 60 * 1000;
    /** 心跳超时（连续未达该时长）→ 记为 stale（仅记录日志；服务端没有可暂停的播放状态）。 */
    private static final long SESSION_PAUSE_AFTER_MS = 2 * HEARTBEAT_EXPECTED_MS;
    /** 会话无响应超过该时长（毫秒）→ 删除会话 ID 并结束会话。 */
    private static final long SESSION_DELETE_AFTER_MS = 3 * HEARTBEAT_EXPECTED_MS;
    /** 会话巡检周期：每 30 秒一次，做「心跳存活治理」。 */
    private static final long SESSION_INSPECTION_PERIOD_MS = 30 * 1000;

    /** 会话表：key 为随机令牌；默认会话同样以令牌为 key，仅由 {@link #defaultSessionToken} 定位。 */
    private final Map<String, ClientSession> sessions = new ConcurrentHashMap<>();

    private final ConfigManager configManager;
    /** 默认会话的初始播放模式（构造器解析一次，懒重建时复用）。 */
    private final PlayMode initialPlayMode;
    /** 内部自建「默认客户端」会话的令牌（对外代号 "0"）。 */
    private final String defaultSessionToken;

    /** 生成会话令牌的密码学安全随机源。 */
    private static final SecureRandom RANDOM = new SecureRandom();

    public SessionRegistry(ConfigManager configManager) {
        this.configManager = configManager;
        this.initialPlayMode = parseMode(configManager.getLastPlayMode());

        // 内部自建一个「默认客户端」会话（走与真实前端相同的令牌创建路径），对外代号 "0"：
        // 兼容模式（enableHeartbeat=0）与「未带 sessionId」的裸调用都路由到它。
        ClientSession def = registerSession("127.0.0.1", "local", true);
        def.getPlayback().setPlayMode(initialPlayMode);
        this.defaultSessionToken = def.getSessionId();
    }

    // ===== 会话管理（连接 / 心跳 / 超时治理） =====

    /**
     * 客户端「连接」：创建一个独立的前端会话并返回会话 ID。
     *
     * @param clientIp   客户端自报的 IP（本机约定为 127.0.0.1 而非 localhost）
     * @param remoteAddr 服务端从请求观测到的真实对端地址
     * @return 连接成功快照（含 sessionId / heartbeatIntervalMs / 超时阈值）
     */
    public Map<String, Object> connect(String clientIp, String remoteAddr) {
        Map<String, Object> r = new HashMap<>();
        r.put("serverTime", System.currentTimeMillis());

        // 心跳未启用：不建立持续连接，所有前端共用唯一的默认会话（对外代号 "0"）。
        // 仍返回与「心跳启用」分支相同的字段集（heartbeatIntervalMs / 超时阈值仅作信息），
        // 避免客户端按统一契约解析时因字段缺失而 NPE。
        if (!configManager.isEnableHeartbeat()) {
            r.put("status", "connected");
            r.put("sessionId", START_SESSION_ID);
            r.put("heartbeatEnabled", false);
            r.put("heartbeatIntervalMs", HEARTBEAT_EXPECTED_MS);
            r.put("sessionPauseAfterMs", SESSION_PAUSE_AFTER_MS);
            r.put("sessionDeleteAfterMs", SESSION_DELETE_AFTER_MS);
            return r;
        }

        ClientSession cs = registerSession(clientIp, remoteAddr, false);
        warnIfNonLoopback(cs.getClientIp());
        r.put("status", "connected");
        r.put("sessionId", cs.getSessionId());
        r.put("heartbeatEnabled", true);
        r.put("heartbeatIntervalMs", HEARTBEAT_EXPECTED_MS);
        r.put("sessionPauseAfterMs", SESSION_PAUSE_AFTER_MS);
        r.put("sessionDeleteAfterMs", SESSION_DELETE_AFTER_MS);
        log.info("[会话] 新前端已连接：sessionId=" + cs.getSessionId() + "，客户端IP=" + cs.getClientIp()
                + "，remoteAddr=" + cs.getRemoteAddr());
        return r;
    }

    /**
     * 生成一个新令牌会话并注册进 map。
     *
     * <p>令牌由 {@link SecureRandom} 生成（128-bit），碰撞概率可忽略；即便极端碰撞，
     * {@code sessions.put} 也只会覆盖同名条目而非产生两个相同 key，不破坏隔离不变式。</p>
     */
    private ClientSession registerSession(String clientIp, String remoteAddr, boolean builtin) {
        String token = newSessionToken();
        ClientSession cs = new ClientSession(token,
                clientIp != null ? clientIp : "unknown",
                remoteAddr != null ? remoteAddr : "unknown",
                builtin);
        sessions.put(token, cs);
        return cs;
    }

    /** 生成一个 128-bit 随机令牌（32 位十六进制），作为会话的唯一凭证。 */
    private static String newSessionToken() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * 校验客户端自报的 IP 是否为本机约定（回环地址 127.0.0.1）。
     *
     * <p>本服务面向局域网内的本地播放场景，客户端应当自报回环地址；若自报的是局域网 IP
     * 或无法解析的字符串，仅记录一条 WARN 提示差异——<strong>不影响</strong>会话创建，
     * 因为 {@code clientIp} 只是展示用字段，真实对端地址由服务端从请求中观测得到。</p>
     */
    private void warnIfNonLoopback(String clientIp) {
        if ("unknown".equals(clientIp)) {
            return; // 未自报，无从校验
        }
        try {
            if (!InetAddress.getByName(clientIp).isLoopbackAddress()) {
                log.warn("[会话] 客户端自报 IP 不是回环地址（本机约定为 127.0.0.1）: " + clientIp);
            }
        } catch (Exception e) {
            log.warn("[会话] 客户端自报 IP 无法解析: " + clientIp);
        }
    }

    /** 客户端上报心跳：刷新会话存活时间。返回是否成功（会话不存在则返回 false）。 */
    public boolean heartbeat(String sessionId) {
        // 心跳未启用：不需要保活，调用视为成功但不做任何事
        if (!configManager.isEnableHeartbeat()) {
            return true;
        }
        ClientSession cs = resolveSession(sessionId);
        if (cs == null) {
            return false;
        }
        // 内置客户端（"0" / "default" / 未带）：不保活，但视为成功、也不误报（避免触发客户端误重连）
        if (cs.isBuiltin()) {
            return true;
        }
        cs.touch();
        return true;
    }

    /**
     * 客户端主动断开：结束并移除会话（内置客户端不参与）。
     *
     * @param sessionId 会话 ID；内置客户端（"0" / "default" / 未带）不可断开
     * @return 普通令牌断开成功返回 {@code true}；内置客户端不可断开返回 {@code false}
     * @throws UnknownSessionException 携带无效令牌（查不到对应会话）时抛出，由命令层映射为 404，
     *         与 {@code heartbeat} / {@code session.status} 的「无效会话 → 404」语义一致
     */
    public boolean disconnect(String sessionId) {
        String token = resolveToken(sessionId);
        if (defaultSessionToken.equals(token)) {
            return false; // 内置客户端（"0" / "default" / 未带）不可断开
        }
        ClientSession removed = removeSession(token);
        if (removed != null) {
            removed.markEnded();
            log.info("[会话] 客户端主动断开：sessionId=" + token
                    + "，客户端IP=" + removed.getClientIp());
            return true;
        }
        // 无效令牌：查不到对应会话。此前静默返回 false，被命令层误映射为 400 cannot_disconnect，
        // 与 heartbeat / session.status 的 404 语义不一致——现改为抛异常，命令层统一映射 404。
        throw new UnknownSessionException();
    }

    /** 查询某会话的状态快照（调试 / 前端自检用）。 */
    public Map<String, Object> sessionStatus(String sessionId) {
        ClientSession cs = resolveSession(sessionId);
        Map<String, Object> r = new HashMap<>();
        if (cs == null) {
            r.put("status", "not_found");
            return r;
        }
        // 对外：内置客户端显示固定代号 "0"，普通令牌会话显示令牌本身
        String displayId = cs.isBuiltin() ? START_SESSION_ID : cs.getSessionId();
        long now = System.currentTimeMillis();
        r.put("status", "alive");
        r.put("sessionId", displayId);
        r.put("clientIp", cs.getClientIp());
        r.put("remoteAddr", cs.getRemoteAddr());
        r.put("lastHeartbeatEpoch", cs.getLastHeartbeatEpoch());
        r.put("sinceLastHeartbeatMs", now - cs.getLastHeartbeatEpoch());
        r.put("heartbeatIntervalMs", HEARTBEAT_EXPECTED_MS);
        r.put("sessionPauseAfterMs", SESSION_PAUSE_AFTER_MS);
        r.put("sessionDeleteAfterMs", SESSION_DELETE_AFTER_MS);
        return r;
    }

    /**
     * 统一的会话巡检任务：每 {@link #SESSION_INSPECTION_PERIOD_MS} 跑一次（由外部调度器调用），
     * 单次遍历所有前端会话，只做「心跳存活治理」。内部自建默认会话（对外 "0"）永不参与巡检。
     *
     * <ul>
     *   <li>心跳超时：记录一条 stale 日志（服务端没有可暂停的播放状态，不做任何状态改动）；</li>
     *   <li>超过 {@link #SESSION_DELETE_AFTER_MS}：结束并移除会话。</li>
     * </ul>
     */
    public void inspectSessions() {
        // 「是否启用心跳包」= 0 时后端完全放弃会话治理：不记录 stale、不删除。
        // 此时不存在独立前端会话（所有前端共用默认会话），巡检无事可做。
        if (!configManager.isEnableHeartbeat()) {
            return;
        }
        long now = System.currentTimeMillis();
        List<String> toRemove = new ArrayList<>();
        for (ClientSession cs : sessions.values()) {
            // 内部自建内置客户端（对外 "0"）不参与治理：永不因超时暂停或删除
            if (cs.isBuiltin()) {
                continue;
            }

            long since = now - cs.getLastHeartbeatEpoch();
            if (since >= SESSION_PAUSE_AFTER_MS) {
                log.warn("[会话] 会话 " + cs.getSessionId() + "（客户端 " + cs.getClientIp()
                        + "）心跳超时（" + (since / 1000) + " 秒未响应）");
            }
            if (since >= SESSION_DELETE_AFTER_MS) {
                toRemove.add(cs.getSessionId());
            }
        }
        for (String id : toRemove) {
            ClientSession removed = removeSession(id);
            if (removed != null) {
                removed.markEnded();
                log.info("[会话] 会话 " + id + "（客户端 " + removed.getClientIp()
                        + "）超过 " + (SESSION_DELETE_AFTER_MS / 60000)
                        + " 分钟无响应，已结束并删除");
            }
        }
    }

    // ===== 会话解析 =====

    /** 取某会话的播放状态；未带 sessionId 回退默认会话，携带无效令牌则抛 {@link UnknownSessionException}。 */
    public PlaybackSession playbackSession(String sessionId) {
        ClientSession cs = resolveSession(sessionId);
        if (cs == null) {
            throw new UnknownSessionException();
        }
        return cs.getPlayback();
    }

    /**
     * 判断该会话标识是否指向内置客户端（对外 "0"），供「仅默认会话持久化播放模式」判断使用。
     */
    public boolean isStartSession(String sessionId) {
        return defaultSessionToken.equals(resolveToken(sessionId));
    }

    /**
     * 外部 sessionId → 内部令牌的<strong>唯一归一化入口</strong>。
     *
     * <p>兼容模式（{@code enableHeartbeat=0}）：单会话，一律返回内置客户端令牌；心跳开启时：
     * 空 / 空白 / {@code "0"} / 历史别名 {@code "default"} → 内置客户端令牌（兼容裸调用），
     * 其余原样返回（普通令牌）。所有会话查找都经此收敛，全流程只认令牌。</p>
     */
    private String resolveToken(String sessionId) {
        if (!configManager.isEnableHeartbeat()) {
            return defaultSessionToken;
        }
        if (sessionId == null || sessionId.isBlank()
                || START_SESSION_ID.equals(sessionId)
                || COMPAT_SESSION_ALIAS.equals(sessionId)) {
            return defaultSessionToken;
        }
        return sessionId;
    }

    /**
     * 解析会话。
     *
     * <p>归一化后的令牌指向内置客户端时走 {@link #defaultSession()}（懒重建，永不 {@code null}）；
     * 普通令牌 → 精确查找，<strong>查不到返回 {@code null}</strong>（无效会话，由
     * {@link #playbackSession(String)} 抛 {@link UnknownSessionException}，命令层据此返回 404），
     * <em>不再</em>回退到默认会话——这是令牌隔离的关键：带令牌的客户端绝不会静默落到共享会话。</p>
     */
    private ClientSession resolveSession(String sessionId) {
        String token = resolveToken(sessionId);
        if (defaultSessionToken.equals(token)) {
            return defaultSession();
        }
        return sessions.get(token);
    }

    /**
     * 取内部自建默认会话（对外 "0"）；被意外移除后按需懒重建。
     *
     * <p>默认会话因「永不被治理 / 不可主动断开」，正常不会消失，此懒重建仅作防御；
     * 采用 double-checked locking，与 {@link ConcurrentHashMap} 的原子操作配合，避免并发重复重建。</p>
     */
    private ClientSession defaultSession() {
        ClientSession cs = sessions.get(defaultSessionToken);
        if (cs != null) {
            return cs;
        }
        synchronized (this) {
            cs = sessions.get(defaultSessionToken);
            if (cs != null) {
                return cs;
            }
            ClientSession fresh = new ClientSession(defaultSessionToken, "127.0.0.1", "local", true);
            fresh.getPlayback().setPlayMode(initialPlayMode);
            sessions.put(defaultSessionToken, fresh);
            return fresh;
        }
    }

    /** 从会话表移除指定会话；不存在返回 {@code null}。 */
    private ClientSession removeSession(String id) {
        return sessions.remove(id);
    }

    /** 安全解析配置中的播放模式名，非法值回退到 FORWARD。 */
    private PlayMode parseMode(String name) {
        if (name == null) {
            return PlayMode.FORWARD;
        }
        try {
            return PlayMode.valueOf(name.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return PlayMode.FORWARD;
        }
    }

    /** 携带了无效会话令牌（查不到对应会话）时抛出，供命令层映射为 404。 */
    public static final class UnknownSessionException extends RuntimeException {
        UnknownSessionException() {
            super("unknown_session");
        }
    }
}
