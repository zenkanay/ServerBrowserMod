package com.serverbrowser.audio;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

/**
 * Simple Voice Chat 等の外部音声エンジンとコア Mod を疎結合に接続するシンクインターフェース。
 * 実装クラスがロードされない環境でも安全に扱えるよう、純粋な Java / Minecraft 型のみを使用する。
 */
public interface IScreenAudioSink {
    void registerOrUpdateScreen(int screenId, ServerLevel level, Vec3 centerPos, float distance, int volumePercent, boolean muted);

    void updateAudioSettings(int screenId, float distance, int volumePercent, boolean muted);

    void pushPcm(int screenId, short[] pcm48kMono);

    void removeScreen(int screenId);

    void stopAll();
}
