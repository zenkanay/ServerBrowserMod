package com.serverbrowser.audio;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 音声バックエンド（Simple Voice Chat）との安全なブリッジ。
 * Simple Voice Chat が未導入の場合は何もしないため、映像のみの動作を妨げない。
 */
public final class AudioBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger(AudioBridge.class);

    private static volatile IScreenAudioSink sink;
    private static volatile Runnable onSinkAvailableCallback;

    private AudioBridge() {}

    public static void setSink(IScreenAudioSink newSink) {
        sink = newSink;
        Runnable cb = onSinkAvailableCallback;
        if (newSink != null && cb != null) {
            try {
                cb.run();
            } catch (Throwable t) {
                LOGGER.warn("[ServerBrowser] Failed to run audio sink sync callback: {}", t.getMessage());
            }
        }
    }

    public static void clearSink() {
        sink = null;
    }

    public static void setOnSinkAvailableCallback(Runnable cb) {
        onSinkAvailableCallback = cb;
        if (sink != null && cb != null) {
            try {
                cb.run();
            } catch (Throwable t) {
                LOGGER.warn("[ServerBrowser] Failed to run audio sink sync callback: {}", t.getMessage());
            }
        }
    }

    public static boolean isAvailable() {
        return sink != null;
    }

    public static void registerOrUpdateScreen(int screenId, ServerLevel level, Vec3 centerPos, float distance, int volumePercent, boolean muted) {
        IScreenAudioSink current = sink;
        if (current == null || level == null || centerPos == null) return;
        try {
            current.registerOrUpdateScreen(screenId, level, centerPos, distance, volumePercent, muted);
        } catch (Throwable t) {
            LOGGER.warn("[ServerBrowser] AudioBridge registerOrUpdateScreen failed for #{}: {}", screenId, t.getMessage());
        }
    }

    public static void updateAudioSettings(int screenId, float distance, int volumePercent, boolean muted) {
        IScreenAudioSink current = sink;
        if (current == null) return;
        try {
            current.updateAudioSettings(screenId, distance, volumePercent, muted);
        } catch (Throwable t) {
            LOGGER.warn("[ServerBrowser] AudioBridge updateAudioSettings failed for #{}: {}", screenId, t.getMessage());
        }
    }

    public static void pushPcm(int screenId, short[] pcm48kMono) {
        IScreenAudioSink current = sink;
        if (current == null || pcm48kMono == null || pcm48kMono.length == 0) return;
        try {
            current.pushPcm(screenId, pcm48kMono);
        } catch (Throwable t) {
            LOGGER.debug("[ServerBrowser] AudioBridge pushPcm failed for #{}: {}", screenId, t.getMessage());
        }
    }

    public static void removeScreen(int screenId) {
        IScreenAudioSink current = sink;
        if (current == null) return;
        try {
            current.removeScreen(screenId);
        } catch (Throwable t) {
            LOGGER.warn("[ServerBrowser] AudioBridge removeScreen failed for #{}: {}", screenId, t.getMessage());
        }
    }

    public static void stopAll() {
        IScreenAudioSink current = sink;
        if (current == null) return;
        try {
            current.stopAll();
        } catch (Throwable t) {
            LOGGER.warn("[ServerBrowser] AudioBridge stopAll failed: {}", t.getMessage());
        }
    }
}
