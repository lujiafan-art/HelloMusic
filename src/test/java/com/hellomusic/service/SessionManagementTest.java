/*
 * 会话管理回归测试（连接 / 心跳 / 超时 stale / 超时删除），不依赖 Mockito。
 *
 * 心跳超时阈值以常量给出（2 分钟 stale、3 分钟删除）。为在单测里确定性地触发，
 * 用反射把 ClientSession 的 lastHeartbeatEpoch 回拨到「很久以前」，再调用
 * inspectSessions() 验证 stale / 删除行为，避免真的等待数分钟。
 */
package com.hellomusic.service;

import com.hellomusic.config.ConfigManager;
import com.hellomusic.control.CommandDispatcher;
import com.hellomusic.model.MusicFile;
import com.hellomusic.model.MusicMetadata;
import com.hellomusic.util.Json;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionManagementTest {

    static class FakeScanner extends MusicScannerService {
        private final Map<String, MusicFile> lib = new HashMap<>();
        FakeScanner() { super(null); }
        void add(MusicFile f) { lib.put(f.getId(), f); }
        @Override public Optional<MusicFile> getMusicById(String id) { return Optional.ofNullable(lib.get(id)); }
        @Override public List<MusicFile> getAllMusic() { return new ArrayList<>(lib.values()); }
    }

    static class FakeConfig extends ConfigManager {
        private final boolean heartbeat;
        FakeConfig() { this(true); }
        FakeConfig(boolean heartbeat) {
            super(new ObjectMapper(), Validation.buildDefaultValidatorFactory().getValidator());
            this.heartbeat = heartbeat;
        }
        @Override public String getLastPlayMode() { return "FORWARD"; }
        @Override public void savePlayMode(String mode) {}
        @Override public boolean isEnableHeartbeat() { return heartbeat; }
    }

    private static MusicFile song(String id, int dur) {
        MusicFile f = new MusicFile(id, id + ".mp3", "/m/" + id + ".mp3", 1024, "mp3", LocalDateTime.now());
        MusicMetadata m = new MusicMetadata();
        m.setTitle(id); m.setDuration(dur);
        f.setMetadata(m);
        return f;
    }

    private final ObjectMapper mapper = Json.newMapper();
    private SessionRegistry registry;
    private PlaybackService svc;
    private FakeConfig config;
    private CommandDispatcher dispatcher;

    private void newService() {
        newService(true);
    }

    private void newService(boolean heartbeat) {
        FakeScanner s = new FakeScanner();
        s.add(song("A", 100));
        s.add(song("B", 100));
        FakeConfig cfg = new FakeConfig(heartbeat);
        config = cfg;
        registry = new SessionRegistry(cfg);
        QueueManager qm = new QueueManager(registry, s, new PlaylistService(s, new ObjectMapper()), cfg);
        PlaybackEngine engine = new PlaybackEngine(registry, s, cfg, new ProgressMapper(), new PreloadService(s));
        svc = new PlaybackService(registry, engine, qm);
        dispatcher = new CommandDispatcher(svc, new PlaylistService(s, new ObjectMapper()), s,
                new BroadcastService(cfg, s, new ObjectMapper()), cfg, new ObjectMapper(),
                Validation.buildDefaultValidatorFactory().getValidator(), null);
    }

    /** 读取内部自建默认会话的令牌（仅测试用于按令牌回拨心跳）。 */
    private String defaultToken() throws Exception {
        Field f = SessionRegistry.class.getDeclaredField("defaultSessionToken");
        f.setAccessible(true);
        return (String) f.get(registry);
    }

    /** 回拨某会话的心跳时间，模拟「已 N 毫秒未上报心跳」。 */
    private void backdateHeartbeat(String sessionId, long msAgo) throws Exception {
        Field f = SessionRegistry.class.getDeclaredField("sessions");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, ClientSession> map = (Map<String, ClientSession>) f.get(registry);
        ClientSession cs = map.get(sessionId);
        Field hb = ClientSession.class.getDeclaredField("lastHeartbeatEpoch");
        hb.setAccessible(true);
        hb.set(cs, System.currentTimeMillis() - msAgo);
    }

    @Test
    void connectReturnsSessionTokenAndHeartbeatKeepsAlive() {
        newService();
        Map<String, Object> r = svc.connect("127.0.0.1", "127.0.0.1");
        String token = (String) r.get("sessionId");
        assertNotNull(token, "connect 应返回 sessionId（令牌）");
        assertEquals(32, token.length(), "令牌应为 32 位十六进制");
        assertFalse("0".equals(token), "令牌不应是可预测的固定值");
        assertEquals("connected", r.get("status"));
        assertEquals(60_000L, r.get("heartbeatIntervalMs"));

        assertTrue(svc.heartbeat(token), "有效会话心跳应成功");
        assertEquals("alive", svc.sessionStatus(token).get("status"));
    }

    @Test
    void sessionTokensAreUniqueAndNotReused() {
        newService();
        String t0 = (String) svc.connect("127.0.0.1", "127.0.0.1").get("sessionId");
        String t1 = (String) svc.connect("127.0.0.1", "127.0.0.1").get("sessionId");
        String t2 = (String) svc.connect("127.0.0.1", "127.0.0.1").get("sessionId");
        assertFalse(t0.equals(t1) || t1.equals(t2) || t0.equals(t2), "三个连接的令牌应互不相同");

        // 断开 t1 后再连接：新令牌不复用旧令牌（消除旧端持有旧 ID 串台的可能）
        svc.disconnect(t1);
        String t3 = (String) svc.connect("127.0.0.1", "127.0.0.1").get("sessionId");
        assertFalse(t3.equals(t1), "断开后的令牌不应被复用");
    }

    @Test
    void disconnectRemovesSession() {
        newService();
        String id = (String) svc.connect("127.0.0.1", "127.0.0.1").get("sessionId");
        assertTrue(svc.disconnect(id), "断开应成功");
        assertEquals("not_found", svc.sessionStatus(id).get("status"));
    }

    @Test
    void defaultSessionCannotBeDisconnected() {
        newService();
        // 默认会话（"0"）不可被断开：它仅供未带令牌的请求共用
        assertFalse(svc.disconnect("0"));
    }

    @Test
    void disconnectUnknownTokenThrowsUnknownSession() {
        newService();
        // disconnect 无效令牌应与 heartbeat / session.status 一致（404 unknown_session），
        // 而不是静默返回 false 被误映射为 400 cannot_disconnect。
        assertThrows(SessionRegistry.UnknownSessionException.class,
                () -> svc.disconnect("ffffffffffffffffffffffffffffffff"),
                "disconnect 无效令牌应抛 UnknownSessionException，由命令层映射为 404");
    }

    @Test
    void unknownTokenIsRejectedInsteadOfFallingBackToDefaultSession() {
        newService();
        assertThrows(SessionRegistry.UnknownSessionException.class,
                () -> svc.getProgress("ffffffffffffffffffffffffffffffff"),
                "携带无效令牌应被拒绝，而非静默落到默认会话");
    }

    @Test
    void tokenSessionsAreIsolatedFromEachOther() {
        newService();
        String a = (String) svc.connect("127.0.0.1", "127.0.0.1").get("sessionId");
        String b = (String) svc.connect("127.0.0.1", "127.0.0.1").get("sessionId");

        svc.loadPlaylist(List.of("A"), a);
        svc.loadPlaylist(List.of("A", "B"), b);

        assertEquals(List.of("A"), svc.getQueue(a), "会话 a 的队列不应被会话 b 影响");
        assertEquals(List.of("A", "B"), svc.getQueue(b), "会话 b 的队列不应被会话 a 影响");
    }

    @Test
    void heartbeatTimeoutDoesNotDeleteSession() throws Exception {
        newService();
        String id = (String) svc.connect("127.0.0.1", "127.0.0.1").get("sessionId");

        // 心跳停在 150 秒前：超过 stale 阈值(120s)，但未到删除阈值(180s)。服务端不持有时钟，
        // 此处只记录 stale 日志、不删除会话。
        backdateHeartbeat(id, 150_000L);
        svc.inspectSessions();

        assertEquals("alive", svc.sessionStatus(id).get("status"), "150s 未到删除阈值，会话应仍在");
    }

    @Test
    void noHeartbeatBeyond3MinDeletesSession() throws Exception {
        newService();
        String id = (String) svc.connect("127.0.0.1", "127.0.0.1").get("sessionId");

        // 心跳停在 200 秒前：超过删除阈值(180s)，扫描应结束并删除会话
        backdateHeartbeat(id, 200_000L);
        svc.inspectSessions();

        assertEquals("not_found", svc.sessionStatus(id).get("status"), "超 3 分钟无响应应删除会话");
    }

    @Test
    void defaultSessionNeverGovernedBySweep() throws Exception {
        newService();
        // 即便把内部默认会话的心跳回拨到很久以前，扫描也不应删除它（默认会话不治理）
        backdateHeartbeat(defaultToken(), 200_000L);
        svc.inspectSessions();
        assertEquals("alive", svc.sessionStatus("0").get("status"),
                "默认会话不参与心跳治理，不应被删除");
    }

    @Test
    void compatModeReturnsZeroAndRoutesToDefaultSession() {
        newService(false);
        Map<String, Object> r = svc.connect("127.0.0.1", "127.0.0.1");
        assertEquals("0", r.get("sessionId"), "兼容模式对外应返回固定代号 \"0\"");
        assertEquals(false, r.get("heartbeatEnabled"));

        // 兼容模式下所有命令都路由到内部自建默认会话，sessionId 参数被忽略
        svc.loadPlaylist(List.of("A"), "ignored-session-id");
        assertEquals(List.of("A"), svc.getQueue("0"), "兼容模式请求应落到默认会话");
        assertEquals("alive", svc.sessionStatus("0").get("status"));
    }

    // ===== 内置会话 "0" 仅限本机访问（CommandDispatcher 传输层守卫） =====

    @Test
    void startSessionRejectedOverRemoteTransport() throws Exception {
        newService();
        // 显式携带 sessionId="0"
        Map<String, Object> r = dispatcher.dispatch(
                mapper.readTree("{\"cmd\":\"play\",\"sessionId\":\"0\"}"), "192.168.1.5");
        assertFalse((Boolean) r.get("ok"));
        assertEquals(403, r.get("status"));

        // 省略 sessionId（隐式回退到 "0"）同样拒绝
        Map<String, Object> r2 = dispatcher.dispatch(
                mapper.readTree("{\"cmd\":\"play\"}"), "192.168.1.5");
        assertFalse((Boolean) r2.get("ok"));
        assertEquals(403, r2.get("status"));
    }

    @Test
    void startSessionAllowedOverLocalTransport() throws Exception {
        newService();
        // 本机 Unix Socket（remoteAddr="local"）仍可使用 "0"
        Map<String, Object> r = dispatcher.dispatch(
                mapper.readTree("{\"cmd\":\"mode\",\"sessionId\":\"0\"}"), "local");
        assertTrue((Boolean) r.get("ok"));
        // 未指定对端（本机/测试兜底）也可用
        Map<String, Object> r2 = dispatcher.dispatch(
                mapper.readTree("{\"cmd\":\"mode\",\"sessionId\":\"0\"}"));
        assertTrue((Boolean) r2.get("ok"));
    }

    @Test
    void remoteTransportRequiresTokenNotStartSession() throws Exception {
        newService();
        String token = (String) svc.connect("127.0.0.1", "192.168.1.5").get("sessionId");
        Map<String, Object> r = dispatcher.dispatch(
                mapper.readTree("{\"cmd\":\"mode\",\"sessionId\":\"" + token + "\"}"),
                "192.168.1.5");
        assertTrue((Boolean) r.get("ok"), "远程客户端用自有令牌应放行");
    }

    @Test
    void nonSessionCommandsUnaffectedOverRemoteTransport() throws Exception {
        newService();
        Map<String, Object> r = dispatcher.dispatch(
                mapper.readTree("{\"cmd\":\"info\"}"), "192.168.1.5");
        assertTrue((Boolean) r.get("ok"), "非会话绑定命令不受守卫影响");
    }

    @Test
    void compatModeStartSessionNotRestrictedOverRemoteTransport() throws Exception {
        newService(false);
        Map<String, Object> r = dispatcher.dispatch(
                mapper.readTree("{\"cmd\":\"mode\",\"sessionId\":\"0\"}"), "192.168.1.5");
        assertTrue((Boolean) r.get("ok"), "兼容模式单会话无隔离，不受守卫限制");
    }

    @Test
    void concurrentConnectDisconnectIsSafe() throws Exception {
        // 令牌化后不再有「空闲数字池复用」的双重占用窗口；这里用并发压力锁死
        // 「并发 connect / heartbeat / disconnect 不抛异常」这一基本安全不变式。
        newService();
        int threads = 8;
        int rounds = 150;
        java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            workers.add(new Thread(() -> {
                try {
                    for (int i = 0; i < rounds; i++) {
                        Map<String, Object> r = svc.connect("127.0.0.1", "127.0.0.1");
                        String id = (String) r.get("sessionId");
                        svc.heartbeat(id);
                        if (i % 3 == 0) {
                            svc.disconnect(id);
                        }
                        svc.getProgress("0"); // 默认会话始终可用
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                }
            }));
        }
        for (Thread w : workers) {
            w.start();
        }
        for (Thread w : workers) {
            w.join();
        }
        assertNull(failure.get(), () -> "并发连接/断开不应抛异常: " + failure.get());
    }
}
