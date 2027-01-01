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

package com.hellomusic.transport;

import com.hellomusic.media.MetadataExtractor;
import com.hellomusic.media.TranscodeService;
import com.hellomusic.model.MusicFile;
import com.hellomusic.service.MusicScannerService;
import com.hellomusic.service.PreloadService;
import com.hellomusic.util.Json;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.URLEncoder;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 统一 HTTP 网关：对外唯一的一扇 HTTP 门。以 boss/worker（管理线程 + N 处理线程）模型自建
 * 传输层（{@code ServerSocketChannel}/{@code SocketChannel}），替换掉 JDK 内置
 * {@code com.sun.net.httpserver}——因为后者是同步 exchange 模型，无法在 handler 线程之外
 * 异步把连接路由给别的线程，也就无法实现「管理线程路由、处理线程转码与通信」的目标架构。
 *
 * <p>线程模型：</p>
 * <ul>
 *   <li><b>管理线程（boss，1 个）</b>：阻塞 accept，把新连接按轮询均匀分发给 worker；
 *       同时维护 {@code sessionId → worker} 的亲和表，让同一「前端」固定落在同一处理线程。</li>
 *   <li><b>处理线程（worker，N 个，可配置，默认 2）</b>：每个 worker 串行处理名下连接的
 *       HTTP 请求——控制转发、转码推流、封面、歌词。串行即并发上限：每 worker 同一时刻只跑
 *       一个 FFmpeg，故转码并发 = worker 数。</li>
 * </ul>
 *
 * <p>路由语义：boss 轮询分配连接；worker 读到首个请求后按 {@code sessionId}（控制命令取自
 * JSON body，媒体端点取自 {@code ?sessionId=}）做亲和——首次出现的 session 钉在当前 worker，
 * 已钉到其它 worker 的连接会被整体迁移过去。无 {@code sessionId} 的请求留在轮询分配的 worker
 * 上，天然均匀。</p>
 *
 * <p>它同时承载两类内容，兑现「对外都是 HTTP」的约定：</p>
 * <ul>
 *   <li><b>控制面（Unix Socket 的外壳）</b>：{@code POST /control} —— 把 JSON 请求体注入
 *       观测到的对端地址后，经 {@link UnixSocketClient} 转发给本机 {@link UnixSocketServer}，
 *       再把其响应里的 {@code status} 映射为真实 HTTP 状态码。控制面逻辑的唯一入口仍是
 *       {@link CommandDispatcher}，HTTP 只是它的外壳；</li>
 *   <li><b>数据面（媒体）</b>：{@code GET /stream/{id}}（音频流，支持 {@code Range} 拖动）、
 *       {@code GET /cover/{id}}（封面图）、{@code GET /lyrics/{id}}（歌词文本）。</li>
 * </ul>
 */
public class HttpGateway {

    private static final Logger log = LoggerFactory.getLogger(HttpGateway.class);

    /** 控制面请求体大小上限（256KB）。命令都是短 JSON，超限返回 413。 */
    static final int MAX_CONTROL_BODY_BYTES = 256 * 1024;
    /** 单条请求行 / 头部累计字节上限，防止恶意客户端发超长头部撑爆内存。 */
    private static final int MAX_HEADER_BYTES = 32 * 1024;
    /** 每个 worker 等待队列的容量上限：满时 boss 的 {@code put} 阻塞，形成背压而非无限堆积。 */
    private static final int WORKER_QUEUE_CAPACITY = 100;
    /** 未显式指定 worker 数时的默认值（与 {@code ConfigManager.DEFAULT_WORKER_THREADS} 一致）。 */
    private static final int DEFAULT_WORKER_THREADS = 2;

    private final int port;
    private final MusicScannerService scannerService;
    private final PreloadService preloadService;
    private final UnixSocketClient controlClient;
    private final ObjectMapper objectMapper;
    /** 控制面 HTTP 访问令牌；为 {@code null} 时不启用鉴权（向后兼容）。 */
    private final String controlToken;
    /** 服务端转码服务；为 {@code null}（测试/未装配）时转码不可用，回退直通。 */
    private final TranscodeService transcodeService;
    /** 处理线程（worker）个数。 */
    private final int workerThreads;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile ServerSocketChannel serverChannel;
    private final List<Worker> workers = new ArrayList<>();
    private Thread bossThread;

    /** 轮询计数器：boss 用它把新连接均匀分给 worker。 */
    private final AtomicInteger roundRobin = new AtomicInteger();
    /** sessionId → worker 下标的亲和表：同一「前端」固定落在同一处理线程。 */
    private final ConcurrentHashMap<String, Integer> sessionAffinity = new ConcurrentHashMap<>();
    /** 当前存活的连接（accept 后加入，关闭时移除），供 {@link #stop()} 统一回收。 */
    private final Set<SocketChannel> activeChannels = ConcurrentHashMap.newKeySet();

    public HttpGateway(int port,
                       MusicScannerService scannerService,
                       PreloadService preloadService,
                       UnixSocketClient controlClient,
                       ObjectMapper objectMapper,
                       String controlToken) {
        this(port, scannerService, preloadService, controlClient, objectMapper, controlToken, null);
    }

    public HttpGateway(int port,
                       MusicScannerService scannerService,
                       PreloadService preloadService,
                       UnixSocketClient controlClient,
                       ObjectMapper objectMapper,
                       String controlToken,
                       TranscodeService transcodeService) {
        this(port, scannerService, preloadService, controlClient, objectMapper, controlToken,
                transcodeService, DEFAULT_WORKER_THREADS);
    }

    public HttpGateway(int port,
                       MusicScannerService scannerService,
                       PreloadService preloadService,
                       UnixSocketClient controlClient,
                       ObjectMapper objectMapper,
                       String controlToken,
                       TranscodeService transcodeService,
                       int workerThreads) {
        this.port = port;
        this.scannerService = scannerService;
        this.preloadService = preloadService;
        this.controlClient = controlClient;
        this.objectMapper = objectMapper;
        this.controlToken = controlToken;
        this.transcodeService = transcodeService;
        this.workerThreads = Math.max(1, workerThreads);
    }

    /** 启动 HTTP 网关：绑定端口，起 N 个 worker，再起 1 个 boss 接受连接。 */
    public void start() throws IOException {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        serverChannel = ServerSocketChannel.open();
        serverChannel.bind(new InetSocketAddress(port));
        for (int i = 0; i < workerThreads; i++) {
            Worker w = new Worker(i);
            workers.add(w);
            w.start();
        }
        bossThread = new Thread(this::acceptLoop, "hellomusic-boss");
        bossThread.setDaemon(true);
        bossThread.start();
        log.info("HTTP 网关已监听: http://localhost:" + getPort()
                + "（1 个管理线程 + " + workerThreads + " 个处理线程）");
    }

    /** 停止 HTTP 网关：关闭监听、回收存活连接、中断 boss 与 worker。 */
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ServerSocketChannel server = serverChannel;
        if (server != null) {
            closeQuietly(server);
        }
        for (SocketChannel ch : activeChannels) {
            closeQuietly(ch);
        }
        activeChannels.clear();
        Thread boss = bossThread;
        if (boss != null) {
            boss.interrupt();
        }
        for (Worker w : workers) {
            w.stop();
        }
    }

    /** 实际绑定的端口（端口传 0 时由系统分配，供测试读取）。 */
    public int getPort() {
        ServerSocketChannel server = serverChannel;
        if (server == null) {
            return port;
        }
        try {
            SocketAddress addr = server.getLocalAddress();
            if (addr instanceof InetSocketAddress isa) {
                return isa.getPort();
            }
        } catch (IOException ignored) {
        }
        return port;
    }

    // ===== 管理线程（boss）：接受连接 + 轮询分发 =====

    private void acceptLoop() {
        while (running.get()) {
            SocketChannel ch;
            try {
                ch = serverChannel.accept();
            } catch (IOException e) {
                if (running.get()) {
                    log.warn("accept 失败: " + e.getMessage());
                }
                break;
            }
            activeChannels.add(ch);
            int idx = roundRobin.getAndIncrement() % workers.size();
            Worker target = workers.get(idx);
            try {
                target.enqueue(() -> serve(idx, new HttpConnection(ch, activeChannels), null));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                closeQuietly(ch);
                break;
            }
        }
    }

    // ===== 处理线程（worker）：串行处理连接 =====

    /**
     * 串行处理一条连接：读请求 → 按 sessionId 亲和路由（必要时迁移到目标 worker）→ 处理 →
     * 写响应，keep-alive 则循环。{@code first} 非空表示这是「迁移来的连接」（首个请求已读好、
     * 亲和已判定），跳过再次路由。
     */
    private void serve(int workerIndex, HttpConnection conn, HttpRequest first) {
        try {
            HttpRequest req = first != null ? first : conn.readRequest();
            boolean routed = first != null;
            while (req != null) {
                if (!routed) {
                    routed = true;
                    int target = route(req, workerIndex);
                    if (target != workerIndex) {
                        handoff(target, conn, req);
                        return; // 连接所有权已交给目标 worker，此处不再关闭
                    }
                }
                if (!handle(conn, req)) {
                    conn.close();
                    return;
                }
                req = conn.readRequest();
            }
            conn.close();
        } catch (IOException e) {
            log.debug("连接结束: " + e.getMessage());
            conn.close();
        } catch (RuntimeException e) {
            log.error("处理请求时发生内部错误", e);
            conn.close();
        }
    }

    /** 确定请求应落在哪个 worker：有 sessionId 则按亲和表，无则留在当前 worker。 */
    private int route(HttpRequest req, int workerIndex) {
        String sessionId = sessionIdOf(req);
        if (sessionId == null) {
            return workerIndex;
        }
        return sessionAffinity.computeIfAbsent(sessionId, k -> workerIndex);
    }

    /** 把连接（连同已读出的首个请求）迁移到目标 worker。 */
    private void handoff(int target, HttpConnection conn, HttpRequest req) {
        try {
            workers.get(target).enqueue(() -> serve(target, conn, req));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            conn.close();
        }
    }

    /** 从请求中提取路由键 sessionId：控制命令在 JSON body，媒体端点在 {@code ?sessionId=}。 */
    private String sessionIdOf(HttpRequest req) {
        if ("/control".equals(req.path())) {
            byte[] body = req.body();
            if (body != null && body.length > 0) {
                try {
                    JsonNode sid = objectMapper.readTree(body).get("sessionId");
                    if (sid != null && sid.isTextual() && !sid.asText().isBlank()) {
                        return sid.asText();
                    }
                } catch (IOException ignored) {
                    // 非 JSON body：留给控制面处理器返回 400，这里仅不参与亲和
                }
            }
            return null;
        }
        return queryParam(req.query(), "sessionId");
    }

    /** 从 query string 解析单个参数值（大小写不敏感、值非空）。 */
    private static String queryParam(String query, String name) {
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String key = pair.substring(0, eq).trim();
            String value = eq + 1 < pair.length() ? pair.substring(eq + 1).trim() : "";
            if (key.equalsIgnoreCase(name) && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    // ===== 请求分发 =====

    /** 分发一条已解析的请求，返回是否 keep-alive（流式端点恒关闭）。 */
    private boolean handle(HttpConnection conn, HttpRequest req) throws IOException {
        String path = req.path();
        if ("/control".equals(path)) {
            handleControl(conn, req);
            return req.keepAlive();
        }
        if (path.startsWith("/stream/")) {
            handleStream(conn, req);
            return false;
        }
        if (path.startsWith("/cover/")) {
            handleCover(conn, req);
            return req.keepAlive();
        }
        if (path.startsWith("/lyrics/")) {
            handleLyrics(conn, req);
            return req.keepAlive();
        }
        conn.writeFull(404, reason(404), Map.of(), new byte[0]);
        return req.keepAlive();
    }

    // ===== 控制面 =====

    private void handleControl(HttpConnection conn, HttpRequest req) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(req.method())) {
            conn.writeHeadOnly(204, reason(204), controlHeaders());
            return;
        }
        if (!"POST".equalsIgnoreCase(req.method())) {
            writeJson(conn, 405, Map.of("ok", false, "error", "仅支持 POST", "status", 405));
            return;
        }
        // 控制面鉴权：配置了 controlToken 时，HTTP 控制面须带正确令牌（Unix Socket 本机通道不受此约束）。
        if (controlToken != null && !authorized(req)) {
            Map<String, String> headers = new LinkedHashMap<>(controlHeaders());
            headers.put("WWW-Authenticate", "Bearer");
            writeJson(conn, 401, Map.of("ok", false, "error", "未授权：缺少或错误的访问令牌", "status", 401), headers);
            return;
        }
        if (req.contentLength() > MAX_CONTROL_BODY_BYTES) {
            writeJson(conn, 413, Map.of("ok", false, "error", "请求体过大", "status", 413));
            return;
        }
        if (controlClient == null) {
            writeJson(conn, 502, Map.of("ok", false, "error", "控制面不可达", "status", 502));
            return;
        }

        JsonNode request;
        try {
            request = objectMapper.readTree(req.body() == null ? new byte[0] : req.body());
        } catch (IOException e) {
            writeJson(conn, 400, Map.of("ok", false, "error", "请求不是合法 JSON", "status", 400));
            return;
        }
        if (request == null || !request.isObject()) {
            writeJson(conn, 400, Map.of("ok", false, "error", "请求必须是 JSON 对象", "status", 400));
            return;
        }

        // HTTP 是 Unix Socket 控制面的「外壳」：把观测到的对端地址写入保留字段再转发。
        ((ObjectNode) request).put(UnixSocketServer.REMOTE_ADDR_FIELD, conn.remoteAddr());

        JsonNode response;
        try {
            response = controlClient.dispatch(request);
        } catch (IOException e) {
            log.warn("控制面转发失败: " + e.getMessage());
            writeJson(conn, 502, Map.of("ok", false, "error", "控制面不可达", "status", 502));
            return;
        }
        writeJson(conn, httpStatusOf(response), response);
    }

    /** 校验请求是否携带正确的 {@code Authorization: Bearer <token>} 头（常量时间比较）。 */
    private boolean authorized(HttpRequest req) {
        String auth = req.header("authorization");
        if (auth == null) {
            return false;
        }
        return MessageDigest.isEqual(
                ("Bearer " + controlToken).getBytes(StandardCharsets.UTF_8),
                auth.getBytes(StandardCharsets.UTF_8));
    }

    private void writeJson(HttpConnection conn, int status, Object body) throws IOException {
        writeJson(conn, status, body, null);
    }

    private void writeJson(HttpConnection conn, int status, Object body, Map<String, String> extra)
            throws IOException {
        byte[] bytes = objectMapper.writeValueAsBytes(body);
        Map<String, String> headers = new LinkedHashMap<>(controlHeaders());
        if (extra != null) {
            headers.putAll(extra);
        }
        conn.writeFull(status, reason(status), headers, bytes);
    }

    /** 控制面响应的固定头部：JSON 内容类型 + 跨域（浏览器跨源调用时先发 OPTIONS 预检）。 */
    private static Map<String, String> controlHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/json; charset=utf-8");
        h.put("Access-Control-Allow-Origin", "*");
        h.put("Access-Control-Allow-Methods", "POST, OPTIONS");
        h.put("Access-Control-Allow-Headers", "Content-Type, Authorization");
        h.put("Access-Control-Max-Age", "86400");
        return h;
    }

    /** 从命令响应中取 {@code status} 字段映射为 HTTP 状态码；成功响应无该字段，默认 200。 */
    private static int httpStatusOf(JsonNode response) {
        JsonNode status = response.get("status");
        if (status != null && status.isNumber()) {
            int code = status.asInt();
            return code >= 100 && code <= 599 ? code : 500;
        }
        return 200;
    }

    // ===== 音频流 =====

    private void handleStream(HttpConnection conn, HttpRequest req) throws IOException {
        String id = pathSegment(req.path(), "/stream/");
        MusicFile musicFile = id == null ? null : scannerService.getMusicById(id).orElse(null);
        if (musicFile == null) {
            conn.writeFull(404, reason(404), Map.of(), new byte[0]);
            return;
        }
        File file = Paths.get(musicFile.getFilePath()).toFile();
        if (!file.exists()) {
            conn.writeFull(404, reason(404), Map.of(), new byte[0]);
            return;
        }

        // 默认转码成 ADTS AAC；FFmpeg 不可用（软依赖缺失）则回退下方直通逻辑
        if (transcodeService != null && transcodeService.isAvailable()) {
            handleTranscoded(conn, req, musicFile, file);
            return;
        }

        long fileLength = file.length();
        String contentType = getContentType(musicFile.getExtension());
        String rangeHeader = req.header("range");

        if (rangeHeader == null) {
            // 无 Range → 流式返回完整文件。Content-Length 取自本次打开的文件句柄。
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Type", contentType);
            headers.put("Accept-Ranges", "bytes");
            headers.put("X-File-Name", encodeFileName(musicFile.getFileName()));
            try (FileInputStream in = new FileInputStream(file)) {
                long size = in.getChannel().size();
                conn.writeHead(200, reason(200), headers, size);
                in.transferTo(conn.output());
                conn.output().flush();
            }
            return;
        }

        List<long[]> ranges = parseRanges(rangeHeader, fileLength);
        if (ranges == null || ranges.isEmpty()) {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Range", "bytes */" + fileLength);
            conn.writeHead(416, reason(416), headers, 0);
            return;
        }

        // 多段 Range 只返回第一段（见 parseRanges 注释）。
        long start = ranges.get(0)[0];
        long end = ranges.get(0)[1];
        long contentLength = end - start + 1;

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", contentType);
        headers.put("Accept-Ranges", "bytes");
        headers.put("Content-Range", "bytes " + start + "-" + end + "/" + fileLength);
        headers.put("X-File-Name", encodeFileName(musicFile.getFileName()));

        // 预缓冲加速：从 0 开始、且落在已预载首段内的请求，直接从内存返回
        byte[] cached = preloadService != null ? preloadService.getPreloaded(id) : null;
        if (start == 0 && cached != null && end < cached.length) {
            byte[] chunk = Arrays.copyOfRange(cached, (int) start, (int) (end + 1));
            headers.put("X-Preloaded", "1");
            conn.writeFull(206, reason(206), headers, chunk);
            return;
        }

        conn.writeHead(206, reason(206), headers, contentLength);
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(start);
            byte[] buffer = new byte[64 * 1024];
            long remaining = contentLength;
            while (remaining > 0) {
                int toRead = (int) Math.min(buffer.length, remaining);
                int read = raf.read(buffer, 0, toRead);
                if (read < 0) {
                    break;
                }
                conn.output().write(buffer, 0, read);
                remaining -= read;
            }
            conn.output().flush();
        }
    }

    /**
     * 转码流响应：发送 ADTS AAC 流（chunked）。ADTS 是 VBR 裸流，字节偏移≠时间偏移，
     * 不支持 HTTP 字节 Range，因此忽略 Range 头、恒返回 200；seek 用 {@code ?start=<秒>}。
     */
    private void handleTranscoded(HttpConnection conn, HttpRequest req, MusicFile musicFile, File file)
            throws IOException {
        int startSeconds = TranscodeService.parseStartSeconds(req.query());
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "audio/aac");
        headers.put("Accept-Ranges", "none");
        if (startSeconds > 0) {
            headers.put("X-Start-Offset", String.valueOf(startSeconds));
        }
        if (musicFile.getMetadata() != null && musicFile.getMetadata().getDuration() > 0) {
            headers.put("X-Duration", String.valueOf(musicFile.getMetadata().getDuration()));
        }
        conn.beginChunked(200, reason(200), headers);
        transcodeService.stream(file, startSeconds, conn.chunkedBody());
        conn.endChunked();
    }

    // ===== 封面 =====

    private void handleCover(HttpConnection conn, HttpRequest req) throws IOException {
        String id = pathSegment(req.path(), "/cover/");
        MusicFile musicFile = id == null ? null : scannerService.getMusicById(id).orElse(null);
        if (musicFile == null) {
            conn.writeFull(404, reason(404), Map.of(), new byte[0]);
            return;
        }
        MetadataExtractor.Cover cover = MetadataExtractor.extractCover(
                Paths.get(musicFile.getFilePath()).toFile());
        if (cover == null) {
            conn.writeFull(404, reason(404), Map.of(), new byte[0]);
            return;
        }
        String mime = cover.mime();
        if (mime == null || mime.isEmpty() || !mime.contains("/")) {
            mime = "application/octet-stream";
        }
        conn.writeFull(200, reason(200), Map.of("Content-Type", mime), cover.data());
    }

    // ===== 歌词 =====

    private void handleLyrics(HttpConnection conn, HttpRequest req) throws IOException {
        String id = pathSegment(req.path(), "/lyrics/");
        MusicFile musicFile = id == null ? null : scannerService.getMusicById(id).orElse(null);
        if (musicFile == null) {
            conn.writeFull(404, reason(404), Map.of(), new byte[0]);
            return;
        }
        String lyrics = MetadataExtractor.extractLyrics(Paths.get(musicFile.getFilePath()).toFile());
        if (lyrics == null) {
            conn.writeFull(404, reason(404), Map.of(), new byte[0]);
            return;
        }
        byte[] body = lyrics.getBytes(StandardCharsets.UTF_8);
        conn.writeFull(200, reason(200), Map.of("Content-Type", "text/plain; charset=utf-8"), body);
    }

    // ===== 工具 =====

    /** 从请求路径中提取 {@code /prefix/{id}} 的 {@code id} 段。 */
    private static String pathSegment(String path, String prefix) {
        if (!path.startsWith(prefix)) {
            return null;
        }
        String rest = path.substring(prefix.length());
        if (rest.isEmpty()) {
            return null;
        }
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }

    /**
     * 解析 Range 头，返回一组 {@code [start, end]}（含端点，闭区间）。
     * 无法解析、含未知单位或任一子段非法时返回 {@code null}。
     */
    static List<long[]> parseRanges(String rangeHeader, long fileLength) {
        if (rangeHeader == null || !rangeHeader.toLowerCase(Locale.ROOT).startsWith("bytes=")) {
            return null;
        }
        String spec = rangeHeader.substring("bytes=".length()).trim();
        if (spec.isEmpty()) {
            return null;
        }
        List<long[]> result = new ArrayList<>();
        for (String part : spec.split(",")) {
            part = part.trim();
            if (part.isEmpty()) {
                return null;
            }
            int dash = part.indexOf('-');
            if (dash < 0) {
                return null;
            }
            String startStr = part.substring(0, dash);
            String endStr = part.substring(dash + 1);
            long start, end;
            if (startStr.isEmpty()) {
                long suffix;
                try {
                    suffix = Long.parseLong(endStr);
                } catch (NumberFormatException e) {
                    return null;
                }
                if (suffix <= 0) {
                    return null;
                }
                start = Math.max(0, fileLength - suffix);
                end = fileLength - 1;
            } else {
                try {
                    start = Long.parseLong(startStr);
                } catch (NumberFormatException e) {
                    return null;
                }
                if (endStr.isEmpty()) {
                    end = fileLength - 1;
                } else {
                    try {
                        end = Long.parseLong(endStr);
                    } catch (NumberFormatException e) {
                        return null;
                    }
                }
            }
            if (start < 0 || end < 0 || start > end || start >= fileLength) {
                return null;
            }
            if (end >= fileLength) {
                end = fileLength - 1;
            }
            result.add(new long[]{start, end});
        }
        return result;
    }

    /** 文件名放入自定义头前做 URL 编码：HTTP 头按 ISO-8859-1 写，中文会乱码。 */
    private static String encodeFileName(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8);
    }

    private static String getContentType(String extension) {
        return switch (extension.toLowerCase(Locale.ROOT)) {
            case "mp3" -> "audio/mpeg";
            case "mkv" -> "video/x-matroska";
            case "flac" -> "audio/flac";
            case "wav" -> "audio/wav";
            case "m4a" -> "audio/mp4a-latm";
            case "ogg" -> "audio/ogg";
            default -> "application/octet-stream";
        };
    }

    private static String reason(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 204 -> "No Content";
            case 206 -> "Partial Content";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 413 -> "Payload Too Large";
            case 416 -> "Range Not Satisfiable";
            case 500 -> "Internal Server Error";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            default -> "OK";
        };
    }

    private static String remoteAddressOf(SocketChannel channel) {
        try {
            SocketAddress addr = channel.getRemoteAddress();
            if (addr instanceof InetSocketAddress isa && isa.getAddress() != null) {
                return isa.getAddress().getHostAddress();
            }
        } catch (IOException ignored) {
        }
        return "unknown";
    }

    private static void closeQuietly(java.nio.channels.Channel channel) {
        try {
            channel.close();
        } catch (IOException ignored) {
        }
    }

    // ===== 处理线程（worker） =====

    /** 单个处理线程：串行地从有界队列取任务执行。 */
    private final class Worker implements Runnable {
        final int index;
        final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>(WORKER_QUEUE_CAPACITY);
        final Thread thread;

        Worker(int index) {
            this.index = index;
            this.thread = new Thread(this, "hellomusic-worker-" + index);
            this.thread.setDaemon(true);
        }

        void start() {
            thread.start();
        }

        /** 入队；队列满则阻塞（背压），中断时抛 {@link InterruptedException} 由调用方回收连接。 */
        void enqueue(Runnable task) throws InterruptedException {
            queue.put(task);
        }

        void stop() {
            thread.interrupt();
            queue.clear();
        }

        @Override
        public void run() {
            while (running.get()) {
                try {
                    queue.take().run();
                } catch (InterruptedException e) {
                    if (!running.get()) {
                        break;
                    }
                    Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                    log.error("处理线程 " + index + " 处理连接出错", e);
                }
            }
        }
    }

    // ===== HTTP 连接封装 =====

    /** 已解析的一条 HTTP 请求。 */
    private record HttpRequest(String method, String path, String query,
                               Map<String, String> headers, byte[] body, int contentLength) {
        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        boolean keepAlive() {
            String connection = header("connection");
            return connection == null || !connection.toLowerCase(Locale.ROOT).contains("close");
        }
    }

    /** 封装一条 socket 连接的读写：请求解析（有界）与响应写出（Content-Length / chunked）。 */
    private static final class HttpConnection {
        private final SocketChannel channel;
        private final BufferedInputStream in;
        private final BufferedOutputStream out;
        private final String remoteAddr;
        private final Set<SocketChannel> registry;

        HttpConnection(SocketChannel channel, Set<SocketChannel> registry) {
            this.channel = channel;
            this.registry = registry;
            this.in = new BufferedInputStream(Channels.newInputStream(channel), 8192);
            this.out = new BufferedOutputStream(Channels.newOutputStream(channel), 8192);
            this.remoteAddr = remoteAddressOf(channel);
        }

        String remoteAddr() {
            return remoteAddr;
        }

        OutputStream output() {
            return out;
        }

        /** 读一条完整请求；连接干净关闭（EOF 且无内容）时返回 {@code null}。 */
        HttpRequest readRequest() throws IOException {
            String line = readLine();
            if (line == null) {
                return null;
            }
            String[] parts = line.split(" ", 3);
            if (parts.length != 3) {
                throw new IOException("非法请求行: " + line);
            }
            String method = parts[0];
            String target = parts[1];
            String path;
            String query;
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            } else {
                path = target;
                query = null;
            }

            Map<String, String> headers = new HashMap<>();
            String h;
            while (true) {
                h = readLine();
                if (h == null) {
                    throw new IOException("连接在读取头部时关闭");
                }
                if (h.isEmpty()) {
                    break;
                }
                int colon = h.indexOf(':');
                if (colon > 0) {
                    String name = h.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String value = h.substring(colon + 1).trim();
                    headers.merge(name, value, (a, b) -> a + "," + b);
                }
            }

            int contentLength = -1;
            String cl = headers.get("content-length");
            if (cl != null) {
                try {
                    contentLength = Integer.parseInt(cl.trim());
                } catch (NumberFormatException e) {
                    contentLength = -1;
                }
            }
            byte[] body = null;
            if (contentLength > 0) {
                // 最多读 MAX_CONTROL_BODY_BYTES，超限部分留给控制面返回 413 后关闭连接
                body = in.readNBytes(Math.min(contentLength, MAX_CONTROL_BODY_BYTES));
            }
            return new HttpRequest(method, path, query, headers, body, contentLength);
        }

        /** 读一行（以 {@code \n} 结尾，兼容 {@code \r\n}），行长有上限。 */
        private String readLine() throws IOException {
            StringBuilder sb = new StringBuilder(64);
            while (true) {
                int b = in.read();
                if (b == -1) {
                    return sb.length() == 0 ? null : sb.toString();
                }
                if (b == '\n') {
                    return sb.toString();
                }
                if (b == '\r') {
                    in.mark(1);
                    if (in.read() != '\n') {
                        in.reset();
                    }
                    return sb.toString();
                }
                sb.append((char) b);
                if (sb.length() > MAX_HEADER_BYTES) {
                    throw new IOException("请求行/头部超过 " + MAX_HEADER_BYTES + " 字节上限");
                }
            }
        }

        /** 写状态行 + 头部 + {@code Content-Length}（{@code contentLength<0} 表示不写）+ 空行，不写 body。 */
        void writeHead(int status, String reason, Map<String, String> headers, long contentLength)
                throws IOException {
            StringBuilder sb = new StringBuilder(160);
            sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            if (contentLength >= 0) {
                sb.append("Content-Length: ").append(contentLength).append("\r\n");
            }
            sb.append("\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        /** 写完整响应：状态行 + 头部 + Content-Length + body。 */
        void writeFull(int status, String reason, Map<String, String> headers, byte[] body)
                throws IOException {
            writeHead(status, reason, headers, body == null ? -1 : body.length);
            if (body != null) {
                out.write(body);
                out.flush();
            }
        }

        /** 只写状态行 + 头部（无 body、无 Content-Length），用于 204 等无体响应。 */
        void writeHeadOnly(int status, String reason, Map<String, String> headers) throws IOException {
            writeHead(status, reason, headers, -1);
        }

        /** 开始一个 chunked 响应（写状态行 + 头部 + {@code Transfer-Encoding: chunked}）。 */
        void beginChunked(int status, String reason, Map<String, String> headers) throws IOException {
            StringBuilder sb = new StringBuilder(160);
            sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            sb.append("Transfer-Encoding: chunked\r\n\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        /** 供转码服务写入 chunked 流式 body 的 {@link OutputStream}。 */
        OutputStream chunkedBody() {
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    writeChunk(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    writeChunk(b, off, len);
                }

                @Override
                public void flush() throws IOException {
                    out.flush();
                }
            };
        }

        private void writeChunk(byte[] data, int off, int len) throws IOException {
            out.write(Integer.toHexString(len).getBytes(StandardCharsets.UTF_8));
            out.write("\r\n".getBytes(StandardCharsets.UTF_8));
            out.write(data, off, len);
            out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }

        /** 结束 chunked 流：写终止块 {@code 0\r\n\r\n}。 */
        void endChunked() throws IOException {
            out.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        void close() {
            registry.remove(channel);
            try {
                channel.close();
            } catch (IOException ignored) {
            }
        }
    }
}
