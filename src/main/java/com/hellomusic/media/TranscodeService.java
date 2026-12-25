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

package com.hellomusic.media;

import com.hellomusic.config.ConfigManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 服务端音频转码服务（数据面只读）。
 *
 * <p>把任意受支持的音频格式实时转码成 ADTS 裸 AAC 流，供客户端统一播放。封装 FFmpeg 软依赖
 * 检测、命令构造、子进程生命周期与并发限流。转码是纯数据面能力，绝不写业务状态。</p>
 *
 * <p>FFmpeg 是软依赖：构造时检测一次并缓存结果；可用才支持转码，不可用（或
 * {@code transcodeEnabled=0}）时 {@link #acquire()} 抛 {@link UnavailableException}，
 * 由调用方回退到原文件直通。</p>
 *
 * <p>子进程生命周期：{@link #stream} 阻塞地把 FFmpeg 的 stdout（ADTS 流）拷贝到 HTTP 响应；
 * 客户端中途断开时，对响应流的写会抛 {@link IOException}，从而进入 {@code finally} 里杀掉
 * FFmpeg 并回收，避免僵尸进程。stderr 由独立守护线程消费，绝不与 stdout 混流。</p>
 */
public class TranscodeService {

    private static final Logger log = LoggerFactory.getLogger(TranscodeService.class);

    /** FFmpeg 检测结果（构造时检测一次并缓存）。 */
    private enum Availability { AVAILABLE, MISSING }

    private final ConfigManager configManager;
    private volatile Availability availability;
    /** 并发转码信号量：非阻塞限流，超限抛 {@link BusyException}，避免占满 HTTP 线程池。 */
    private final Semaphore concurrency;

    public TranscodeService(ConfigManager configManager) {
        this.configManager = configManager;
        this.concurrency = new Semaphore(configManager.getTranscodeMaxConcurrent());
        this.availability = detectFfmpeg();
        if (availability == Availability.AVAILABLE) {
            log.info("已检测到 FFmpeg，服务端转码可用（码率 {} kbps，并发上限 {}）",
                    configManager.getTranscodeBitrate(), configManager.getTranscodeMaxConcurrent());
        } else {
            log.warn("未检测到 FFmpeg（{}），转码不可用，/stream 将回退直通原文件",
                    configManager.getTranscodeFfmpegPath());
        }
    }

    // ===== 并发租约 =====

    /**
     * 占用一个转码槽；FFmpeg 不可用或转码被关闭抛 {@link UnavailableException}，
     * 并发已满抛 {@link BusyException}。
     */
    public Lease acquire() throws UnavailableException, BusyException {
        if (!configManager.isTranscodeEnabled() || availability != Availability.AVAILABLE) {
            throw new UnavailableException();
        }
        if (!concurrency.tryAcquire()) {
            throw new BusyException();
        }
        return new Lease(concurrency);
    }

    /** 转码槽租约：{@link #close()} 释放信号量，供调用方 try-with-resources 使用。 */
    public static final class Lease implements AutoCloseable {
        private final Semaphore semaphore;
        private boolean released;

        public Lease(Semaphore semaphore) {
            this.semaphore = semaphore;
        }

        @Override
        public void close() {
            if (!released) {
                released = true;
                semaphore.release();
            }
        }
    }

    // ===== 转码流 =====

    /**
     * 启动 FFmpeg 并把转码后的 ADTS 流拷贝到 {@code out}（阻塞直到转码完成或客户端断开）。
     *
     * @param source       源音频文件
     * @param startSeconds 起始时间（秒，0 表示从头开始）
     * @param out          目标输出流（HTTP 响应体）
     * @throws IOException 客户端断开或 IO 错误（此时进程已在 finally 中被清理）
     */
    public void stream(File source, int startSeconds, OutputStream out) throws IOException {
        Process process = null;
        try {
            process = startFfmpeg(source, startSeconds);
            copyTo(process, out);
            int exit = process.waitFor();
            if (exit != 0) {
                log.warn("ffmpeg 转码非正常结束，退出码 {}", exit);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("转码被中断");
        } finally {
            destroyQuietly(process);
        }
    }

    /** 构造并启动 FFmpeg 子进程：所有格式统一重编码成 ADTS AAC。 */
    private Process startFfmpeg(File source, int startSeconds) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(configManager.getTranscodeFfmpegPath());
        cmd.add("-v");
        cmd.add("error");
        cmd.add("-nostdin");                      // 避免 ffmpeg 挂起等待 stdin
        if (startSeconds > 0) {
            cmd.add("-ss");
            cmd.add(Integer.toString(startSeconds));  // input seeking：低延迟
        }
        cmd.add("-i");
        cmd.add(source.getAbsolutePath());
        cmd.add("-vn");                           // 丢弃视频轨（supportedExtensions 含 mkv）
        cmd.add("-c:a");
        cmd.add("aac");
        cmd.add("-b:a");
        cmd.add(configManager.getTranscodeBitrate() + "k");
        cmd.add("-f");
        cmd.add("adts");
        cmd.add("pipe:1");                        // 写 stdout

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectError(ProcessBuilder.Redirect.PIPE);  // stderr 独立，另起线程 drain
        Process p = pb.start();
        drainStderrAsync(p);
        return p;
    }

    /** 把 FFmpeg 的 stdout 用 64KB 缓冲流式拷贝到目标输出。 */
    private static void copyTo(Process p, OutputStream out) throws IOException {
        try (InputStream in = p.getInputStream()) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        }
    }

    /** 消费 FFmpeg 的 stderr：防止 stderr 管道缓冲写满导致 ffmpeg 阻塞（死锁）。 */
    private void drainStderrAsync(Process p) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    log.debug("ffmpeg: " + line);
                }
            } catch (IOException ignored) {
                // stderr 关闭或读取失败：忽略
            }
        }, "hellomusic-ffmpeg-stderr");
        t.setDaemon(true);
        t.start();
    }

    /** 优雅终止并回收子进程：先 SIGTERM，2 秒未退再 SIGKILL，最后 waitFor 防僵尸。 */
    private static void destroyQuietly(Process p) {
        if (p == null) {
            return;
        }
        if (p.isAlive()) {
            p.destroy();
            try {
                if (!p.waitFor(2, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                p.destroyForcibly();
            }
        }
        try {
            p.waitFor(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ===== FFmpeg 软依赖检测 =====

    /** 试跑 {@code ffmpeg -version} 检测可用性（比 {@code File.canExecute} 更能覆盖 PATH 场景）。 */
    private Availability detectFfmpeg() {
        String path = configManager.getTranscodeFfmpegPath();
        try {
            Process p = new ProcessBuilder(path, "-version")
                    .redirectErrorStream(true).start();
            boolean ok = p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
            return ok ? Availability.AVAILABLE : Availability.MISSING;
        } catch (Exception e) {
            return Availability.MISSING;
        }
    }

    // ===== 参数解析 =====

    /** 解析 {@code ?start=<非负整数秒>}；缺失或非法一律按 0（从头开始）。 */
    public static int parseStartSeconds(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return 0;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String k = pair.substring(0, eq).trim();
            String v = pair.substring(eq + 1).trim();
            if (k.equalsIgnoreCase("start")) {
                try {
                    return Math.max(0, Integer.parseInt(v));
                } catch (NumberFormatException e) {
                    return 0;
                }
            }
        }
        return 0;
    }

    // ===== 异常 =====

    /** FFmpeg 不可用（未安装 / 转码被关闭）。 */
    public static final class UnavailableException extends Exception {
    }

    /** 并发转码已满。 */
    public static final class BusyException extends Exception {
    }
}
