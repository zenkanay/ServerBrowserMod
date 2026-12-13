package com.serverbrowser.audio;

import java.util.Arrays;

/**
 * 48kHz モノラル PCM 用のスレッドセーフ循環リングバッファ。
 * 最大バッファ量 (MAX_BUFFERED_SAMPLES = 350ms) を超えた古いサンプルを自動破棄し、
 * 映像と音声の遅延ドリフトを防止する。
 */
public class PcmRingBuffer {
    public static final int DEFAULT_CAPACITY = 48000;
    public static final int MAX_BUFFERED_SAMPLES = 16800; // 350ms at 48kHz

    private final short[] buffer;
    private final int maxBuffered;
    private int readPos = 0;
    private int writePos = 0;
    private int size = 0;

    public PcmRingBuffer() {
        this(DEFAULT_CAPACITY);
    }

    public PcmRingBuffer(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive");
        }
        this.buffer = new short[capacity];
        this.maxBuffered = Math.min(capacity, MAX_BUFFERED_SAMPLES);
    }

    public synchronized void write(short[] samples, int offset, int length) {
        if (samples == null || length <= 0 || offset < 0 || offset + length > samples.length) {
            return;
        }

        int effectiveOffset = offset;
        int effectiveLength = length;
        if (effectiveLength > maxBuffered) {
            effectiveOffset += (effectiveLength - maxBuffered);
            effectiveLength = maxBuffered;
        }

        int overflow = (size + effectiveLength) - maxBuffered;
        if (overflow > 0) {
            readPos = (readPos + overflow) % buffer.length;
            size -= overflow;
        }

        int firstChunk = Math.min(effectiveLength, buffer.length - writePos);
        System.arraycopy(samples, effectiveOffset, buffer, writePos, firstChunk);
        int remaining = effectiveLength - firstChunk;
        if (remaining > 0) {
            System.arraycopy(samples, effectiveOffset + firstChunk, buffer, 0, remaining);
        }
        writePos = (writePos + effectiveLength) % buffer.length;
        size += effectiveLength;
    }

    public synchronized int read(short[] dest, int count) {
        if (dest == null || count <= 0 || count > dest.length) {
            return 0;
        }
        if (size == 0) {
            return 0;
        }

        int toRead = Math.min(size, count);
        int firstChunk = Math.min(toRead, buffer.length - readPos);
        System.arraycopy(buffer, readPos, dest, 0, firstChunk);
        int remaining = toRead - firstChunk;
        if (remaining > 0) {
            System.arraycopy(buffer, 0, dest, firstChunk, remaining);
        }
        readPos = (readPos + toRead) % buffer.length;
        size -= toRead;

        if (toRead < count) {
            Arrays.fill(dest, toRead, count, (short) 0);
        }
        return toRead;
    }

    public synchronized int available() {
        return size;
    }

    public synchronized void clear() {
        readPos = 0;
        writePos = 0;
        size = 0;
    }

    /**
     * リトルエンディアン 16bit PCM バイト列を short[] に変換する。
     */
    public static short[] decodeLePcm16(byte[] bytes) {
        if (bytes == null || bytes.length < 2) {
            return new short[0];
        }
        int sampleCount = bytes.length / 2;
        short[] samples = new short[sampleCount];
        for (int i = 0; i < sampleCount; i++) {
            int lo = bytes[i * 2] & 0xFF;
            int hi = bytes[i * 2 + 1];
            samples[i] = (short) ((hi << 8) | lo);
        }
        return samples;
    }

    /**
     * 音量ゲインを適用し、16bit PCM 範囲 [-32768, 32767] に安全にクランプする。
     */
    public static void applyGain(short[] samples, float gain) {
        if (samples == null || Math.abs(gain - 1.0f) < 0.001f) {
            return;
        }
        for (int i = 0; i < samples.length; i++) {
            int scaled = Math.round(samples[i] * gain);
            if (scaled > Short.MAX_VALUE) {
                samples[i] = Short.MAX_VALUE;
            } else if (scaled < Short.MIN_VALUE) {
                samples[i] = Short.MIN_VALUE;
            } else {
                samples[i] = (short) scaled;
            }
        }
    }
}
