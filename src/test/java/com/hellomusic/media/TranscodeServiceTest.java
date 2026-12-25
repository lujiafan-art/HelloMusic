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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 服务端转码服务的单元测试。
 *
 * <p>纯逻辑用例（参数解析）不依赖 ffmpeg；需要真跑 ffmpeg 的用例（并发、转码输出、断开）
 * 用 JUnit {@code assumeTrue(ffmpeg 可用)} 跳过而非失败，遵守「测试不依赖外部资源」原则。
 * 输入音频用 {@code @TempDir} 手写最小 WAV 文件，不读宿主机音乐目录。</p>
 */
class TranscodeServiceTest {

    /** 检测 ffmpeg 是否可用，用于跳过需真跑 ffmpeg 的用例。 */
    private static boolean ffmpegAvailable() {
        try {
            Process p = new ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** 返回一个开启转码、指向 ffmpeg 的 ConfigManager 桩。 */
    private static ConfigManager configStub() {
        ConfigManager config = mock(ConfigManager.class);
        when(config.isTranscodeEnabled()).thenReturn(true);
        when(config.getTranscodeBitrate()).thenReturn(128);
        when(config.getTranscodeMaxConcurrent()).thenReturn(2);
        when(config.getTranscodeFfmpegPath()).thenReturn("ffmpeg");
        return config;
    }

    // ===== 参数解析（纯逻辑，不依赖 ffmpeg） =====

    @Test
    void parseStartSecondsDefaultsToZero() {
        assertEquals(0, TranscodeService.parseStartSeconds(null));
        assertEquals(0, TranscodeService.parseStartSeconds(""));
        assertEquals(0, TranscodeService.parseStartSeconds("foo=bar"));
    }

    @Test
    void parseStartSecondsParsesAndClamps() {
        assertEquals(30, TranscodeService.parseStartSeconds("start=30"));
        assertEquals(30, TranscodeService.parseStartSeconds("foo=1&start=30"));
        assertEquals(0, TranscodeService.parseStartSeconds("start=-5"), "负数应回到 0");
        assertEquals(0, TranscodeService.parseStartSeconds("start=abc"), "非数字应回到 0");
    }

    // ===== 并发限流 =====

    @Test
    void acquireBlocksBeyondConcurrencyLimit() throws Exception {
        assumeTrue(ffmpegAvailable(), "需要 ffmpeg 可用");
        ConfigManager config = configStub();
        when(config.getTranscodeMaxConcurrent()).thenReturn(1);
        TranscodeService svc = new TranscodeService(config);

        TranscodeService.Lease first = svc.acquire();
        try {
            assertThrows(TranscodeService.BusyException.class, svc::acquire);
        } finally {
            first.close();
        }
        try (TranscodeService.Lease again = svc.acquire()) {
            // 释放后可再次获取
        }
    }

    @Test
    void acquireThrowsUnavailableWhenDisabled() throws Exception {
        ConfigManager config = configStub();
        when(config.isTranscodeEnabled()).thenReturn(false);
        TranscodeService svc = new TranscodeService(config);

        assertThrows(TranscodeService.UnavailableException.class, svc::acquire);
    }

    // ===== 转码输出 =====

    @Test
    void transcodesWavToAdtsAac(@TempDir Path tempDir) throws Exception {
        assumeTrue(ffmpegAvailable(), "需要 ffmpeg 可用");
        Path wav = tempDir.resolve("tone.wav");
        writeToneWav(wav, 1);

        TranscodeService svc = new TranscodeService(configStub());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (TranscodeService.Lease lease = svc.acquire()) {
            svc.stream(wav.toFile(), 0, out);
        }

        byte[] bytes = out.toByteArray();
        assertTrue(bytes.length > 0, "应输出非空 ADTS 流");
        assertEquals((byte) 0xFF, bytes[0], "ADTS 首字节应为 sync word 高字节 0xFF");
        assertEquals(0xF0, bytes[1] & 0xF0, "ADTS 次字节高 4 位应为 0xF（sync word 低 4 位）");
    }

    // ===== 客户端断开 =====

    @Test
    void streamPropagatesClientDisconnect(@TempDir Path tempDir) throws Exception {
        assumeTrue(ffmpegAvailable(), "需要 ffmpeg 可用");
        Path wav = tempDir.resolve("tone.wav");
        writeToneWav(wav, 10);  // 足够长，确保转码进行中断开

        TranscodeService svc = new TranscodeService(configStub());
        // 首次写即抛 IOException，模拟客户端立即断开
        OutputStream disconnecting = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("client disconnected");
            }
        };

        assertThrows(IOException.class, () -> {
            try (TranscodeService.Lease lease = svc.acquire()) {
                svc.stream(wav.toFile(), 0, disconnecting);
            }
        });
    }

    /** 手写最小锯齿波 WAV（44 字节 RIFF 头 + 非零 PCM），纯 JDK 生成、无外部依赖。 */
    private static void writeToneWav(Path path, int seconds) throws IOException {
        int sampleRate = 8000;
        int channels = 1;
        int bitsPerSample = 16;
        int dataSize = sampleRate * channels * (bitsPerSample / 8) * seconds;
        int byteRate = sampleRate * channels * (bitsPerSample / 8);
        int blockAlign = channels * (bitsPerSample / 8);

        byte[] wav = new byte[44 + dataSize];
        wav[0] = 'R'; wav[1] = 'I'; wav[2] = 'F'; wav[3] = 'F';
        writeIntLE(wav, 4, 36 + dataSize);
        wav[8] = 'W'; wav[9] = 'A'; wav[10] = 'V'; wav[11] = 'E';
        wav[12] = 'f'; wav[13] = 'm'; wav[14] = 't'; wav[15] = ' ';
        writeIntLE(wav, 16, 16);                 // fmt chunk 大小
        writeShortLE(wav, 20, 1);                // PCM 编码
        writeShortLE(wav, 22, channels);
        writeIntLE(wav, 24, sampleRate);
        writeIntLE(wav, 28, byteRate);
        writeShortLE(wav, 32, blockAlign);
        writeShortLE(wav, 34, bitsPerSample);
        wav[36] = 'd'; wav[37] = 'a'; wav[38] = 't'; wav[39] = 'a';
        writeIntLE(wav, 40, dataSize);
        // PCM 数据：锯齿波（非静音），确保 AAC 编码输出非空
        for (int i = 0; i < dataSize / 2; i++) {
            short sample = (short) ((i * 256) & 0xFFFF);
            wav[44 + i * 2] = (byte) (sample & 0xFF);
            wav[44 + i * 2 + 1] = (byte) ((sample >> 8) & 0xFF);
        }
        Files.write(path, wav);
    }

    private static void writeIntLE(byte[] buf, int off, int value) {
        buf[off] = (byte) (value & 0xFF);
        buf[off + 1] = (byte) ((value >> 8) & 0xFF);
        buf[off + 2] = (byte) ((value >> 16) & 0xFF);
        buf[off + 3] = (byte) ((value >> 24) & 0xFF);
    }

    private static void writeShortLE(byte[] buf, int off, int value) {
        buf[off] = (byte) (value & 0xFF);
        buf[off + 1] = (byte) ((value >> 8) & 0xFF);
    }
}
