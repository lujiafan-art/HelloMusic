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

import com.hellomusic.control.CommandDispatcher;
import com.hellomusic.util.Json;
import com.hellomusic.util.ThreadPools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 控制面服务器：在 Unix domain socket 上监听，使用「JSON 行协议」与客户端通信。
 *
 * <p>每个连接一条线程（交给线程池管理）：逐行读取 JSON 请求，交给 {@link CommandDispatcher}
 * 分发，再把 JSON 响应写回一行。相比 HTTP，它零 TCP/IP 协议栈、不占端口、无端口冲突，适合
 * 本机高并发进程间控制。</p>
 *
 * <p>它是控制面的唯一实现：本机客户端直连它，HTTP 网关也把它当作后端——HTTP 只是它的一个
 * 「外壳」（见 {@link HttpGateway}），不是另一条独立的控制路径。因此所有控制命令无论走哪条
 * 传输层，最终都汇聚到本类。</p>
 *
 * <p>协议约定：</p>
 * <ul>
 *   <li>请求：一行 JSON 对象（以 {@code \n} 结尾），如 {@code {"cmd": "play", "sessionId": "0"}}；</li>
 *   <li>响应：一行 JSON 对象，如 {@code {"ok": true, "data": {...}}}；</li>
 *   <li>连接双方任一方关闭 socket 即结束会话；服务端不主动断开（除非客户端断开或连接出错）。</li>
 * </ul>
 */
public class UnixSocketServer {

    private static final Logger log = LoggerFactory.getLogger(UnixSocketServer.class);

    /** 单行请求的字节数上限（64KB）。命令都是短 JSON，超限即拒绝并断开，防止恶意客户端发无限长行撑爆内存。 */
    static final int MAX_LINE_BYTES = 64 * 1024;

    /**
     * 传输层保留字段：HTTP 外壳在转发前把观测到的对端地址写入该字段，
     * 服务端在分发前剥离它并作为 {@code remoteAddr} 传给 {@link CommandDispatcher}。
     * 以 {@code @} 开头，避免与任何业务命令字段冲突。
     */
    static final String REMOTE_ADDR_FIELD = "@remoteAddr";

    private final Path socketPath;
    private final CommandDispatcher dispatcher;
    private final ObjectMapper objectMapper;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService connectionPool =
            ThreadPools.bounded("hellomusic-socket-conn", 8, 100,
                    new ThreadPoolExecutor.AbortPolicy());

    private volatile ServerSocketChannel serverChannel;

    public UnixSocketServer(Path socketPath, CommandDispatcher dispatcher, ObjectMapper objectMapper) {
        this.socketPath = socketPath;
        this.dispatcher = dispatcher;
        this.objectMapper = objectMapper;
    }

    /**
     * 启动并阻塞在当前线程：准备 socket 路径 → 绑定 → 循环 accept 分发连接。
     *
     * <p>应放在独立线程里调用（见 {@code HelloMusicApplication}）。</p>
     */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        prepareSocketPath();
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socketPath));
            serverChannel = server;
            log.info("控制面已监听 Unix Socket: " + socketPath);
            while (running.get()) {
                SocketChannel channel;
                try {
                    channel = server.accept();
                } catch (IOException e) {
                    if (!running.get()) {
                        break; // 正常关闭
                    }
                    log.warn("accept 失败: " + e.getMessage());
                    continue;
                }
                connectionPool.execute(() -> handle(channel));
            }
        } catch (IOException e) {
            log.error("控制面启动失败: " + e.getMessage(), e);
        } finally {
            connectionPool.shutdown();
        }
    }

    /** 是否已完成 bind（socket 文件已创建、可接受连接）。供装配方在 HTTP 外壳启动前等待。 */
    public boolean isBound() {
        return serverChannel != null;
    }

    /**
     * 请求停止：关闭监听 channel，让 accept 循环退出，并同步删除 socket 文件。
     *
     * <p>删除必须在这里（关闭 channel 之后、方法返回之前）完成，而不是放在 {@link #start()}
     * 的 {@code finally} 里：{@code finally} 运行在 accept 线程上，与 {@code stop()} 是异步的。
     * 若 {@code stop()} 返回后新实例立即重新 {@code bind} 同一路径，旧实例的 {@code finally}
     * 才迟迟执行删除，会把新实例刚建好的 socket 文件一并删掉——这就是「删除竞争」。放到
     * {@code stop()} 内同步删除后，{@code stop()} 返回即意味着路径已清理干净，后续
     * {@code start()} 可直接复用。</p>
     */
    public void stop() {
        running.set(false);
        ServerSocketChannel server = serverChannel;
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
            }
        }
        cleanupSocketPath();
    }

    /** 单个连接的处理：读一行 JSON → 分发 → 写一行 JSON 响应，直到连接关闭。 */
    private void handle(SocketChannel channel) {
        try (channel) {
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    Channels.newInputStream(channel), StandardCharsets.UTF_8));
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                    Channels.newOutputStream(channel), StandardCharsets.UTF_8));

            String line;
            while ((line = readLineBounded(reader)) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String response = dispatchLine(line);
                writer.write(response);
                writer.write('\n');
                writer.flush();
            }
        } catch (LineTooLongException e) {
            // 行超过上限：拒绝并断开连接，防止内存被无限长行撑爆
            log.warn("拒绝超长请求行并断开连接: " + e.getMessage());
        } catch (IOException e) {
            // 客户端断开或读写失败：结束该连接即可，不影响服务
            log.debug("连接结束: " + e.getMessage());
        }
    }

    /**
     * 读取一行请求（以 {@code \n} 结尾，兼容 {@code \r\n}）。
     * 行长超过 {@link #MAX_LINE_BYTES} 时抛 {@link LineTooLongException}，
     * 防止恶意客户端发无限长行把内存撑爆（原 {@code readLine()} 无上限）。
     *
     * @return 行内容（不含行结束符）；流已结束且无内容时返回 {@code null}
     */
    private String readLineBounded(BufferedReader reader) throws IOException {
        StringBuilder sb = new StringBuilder(128);
        while (true) {
            int c = reader.read();
            if (c == -1) {
                return sb.length() == 0 ? null : sb.toString();
            }
            if (c == '\n') {
                return sb.toString();
            }
            if (c == '\r') {
                return sb.toString(); // 兼容 \r\n：紧跟的 \n 会在下一轮被当作空行跳过
            }
            if (sb.length() >= MAX_LINE_BYTES) {
                throw new LineTooLongException();
            }
            sb.append((char) c);
        }
    }

    /** 请求行超过 {@link #MAX_LINE_BYTES} 时抛出，用于在连接层拒绝恶意超长行。 */
    private static final class LineTooLongException extends IOException {
        LineTooLongException() {
            super("请求行超过 " + MAX_LINE_BYTES + " 字节上限");
        }
    }

    /** 解析一行请求并返回一行响应（抽成独立方法便于测试）。 */
    String dispatchLine(String line) {
        JsonNode request;
        try {
            request = objectMapper.readTree(line);
        } catch (IOException e) {
            return objectMapper.valueToTree(
                    Map.of("ok", false, "error", "请求不是合法 JSON", "status", 400)).toString();
        }
        if (request == null || !request.isObject()) {
            return objectMapper.valueToTree(
                    Map.of("ok", false, "error", "请求必须是 JSON 对象", "status", 400)).toString();
        }
        try {
            // 剥离传输层保留字段：HTTP 外壳会注入 @remoteAddr（观测到的真实对端地址），
            // 本机直连客户端则无此字段，统一记为 "local"。
            String remoteAddr = "local";
            JsonNode addr = request.get(REMOTE_ADDR_FIELD);
            if (addr != null && addr.isTextual() && !addr.asText().isBlank()) {
                remoteAddr = addr.asText();
                ((ObjectNode) request).remove(REMOTE_ADDR_FIELD);
            }
            return objectMapper.writeValueAsString(dispatcher.dispatch(request, remoteAddr));
        } catch (IOException e) {
            return objectMapper.valueToTree(
                    Map.of("ok", false, "error", "响应序列化失败", "status", 500)).toString();
        }
    }

    /** 确保 socket 父目录存在，并清理上次异常退出残留的 socket 文件。 */
    private void prepareSocketPath() {
        try {
            Path parent = socketPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.deleteIfExists(socketPath);
        } catch (IOException e) {
            throw new IllegalStateException("无法准备 Unix Socket 路径: " + socketPath, e);
        }
    }

    /** 关闭时清理 socket 文件，避免下次启动 bind 冲突。仅由 {@link #stop()} 调用。 */
    private void cleanupSocketPath() {
        try {
            Files.deleteIfExists(socketPath);
        } catch (IOException ignored) {
        }
    }
}
