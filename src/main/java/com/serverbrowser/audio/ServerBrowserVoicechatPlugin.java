package com.serverbrowser.audio;

import com.serverbrowser.config.ServerBrowserConfig;
import com.serverbrowser.display.DisplayManager;
import com.serverbrowser.display.ScreenInstance;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.VolumeCategory;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.LocationalAudioChannel;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStoppedEvent;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;
import de.maxhenkel.voicechat.api.opus.OpusEncoderMode;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Simple Voice Chat 連携プラグイン。
 * fabric.mod.json の "voicechat" エントリーポイント経由で、Simple Voice Chat が導入されている場合のみ読み込まれる。
 * 未導入時はクラスロード自体が行われないため、映像のみの動作を一切妨げない。
 */
public class ServerBrowserVoicechatPlugin implements VoicechatPlugin, IScreenAudioSink {
    private static final Logger LOGGER = LoggerFactory.getLogger(ServerBrowserVoicechatPlugin.class);

    public static final String PLUGIN_ID = "serverbrowser";
    public static final String CATEGORY_ID = "serverbrowser";
    public static final int FRAME_SIZE = 960;           // 20ms @ 48kHz mono
    public static final int PREBUFFER_SAMPLES = 960 * 3; // 60ms
    public static final int MAX_EMPTY_FRAMES = 30;       // 600ms silence before auto-stop
    private static final short[] SILENCE_FRAME = new short[FRAME_SIZE];

    private volatile VoicechatServerApi serverApi;
    private final Map<Integer, ScreenAudioState> screenStates = new ConcurrentHashMap<>();

    @Override
    public String getPluginId() {
        return PLUGIN_ID;
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(VoicechatServerStartedEvent.class, this::onServerStarted);
        registration.registerEvent(VoicechatServerStoppedEvent.class, this::onServerStopped);
    }

    private void onServerStarted(VoicechatServerStartedEvent event) {
        onServerStarted(event.getVoicechat());
    }

    void onServerStarted(VoicechatServerApi api) {
        if (api == null) return;
        this.serverApi = api;

        try {
            VolumeCategory category = api.volumeCategoryBuilder()
                .setId(CATEGORY_ID)
                .setName("Server Browser")
                .setDescription("Audio from ServerBrowser in-game displays")
                .build();
            api.registerVolumeCategory(category);
        } catch (Exception e) {
            LOGGER.warn("[ServerBrowser] Failed to register Simple Voice Chat volume category: {}", e.getMessage());
        }

        AudioBridge.setSink(this);

        // VoicechatServerStartedEvent より先にロードされた画面があれば即時登録
        for (ScreenInstance screen : DisplayManager.getInstance().getAllScreens().values()) {
            registerOrUpdateScreen(
                screen.getId(),
                screen.getLevel(),
                screen.getCenterPosition(),
                screen.getAudioDistance(),
                screen.getVolume(),
                screen.isAudioMuted()
            );
        }

        LOGGER.info("[ServerBrowser] Simple Voice Chat 3D audio integration enabled.");
    }

    private void onServerStopped(VoicechatServerStoppedEvent event) {
        onServerStopped();
    }

    void onServerStopped() {
        stopAll();
        AudioBridge.clearSink();
        this.serverApi = null;
        LOGGER.info("[ServerBrowser] Simple Voice Chat audio integration stopped.");
    }

    @Override
    public void registerOrUpdateScreen(int screenId, ServerLevel level, Vec3 centerPos, float distance, int volumePercent, boolean muted) {
        VoicechatServerApi api = this.serverApi;
        if (api == null || level == null || centerPos == null) {
            return;
        }

        float clampedDist = Math.max(1.0f, distance);
        float gain = Math.max(0.0f, Math.min(2.0f, volumePercent / 100.0f));

        ScreenAudioState existing = screenStates.get(screenId);
        if (existing != null && !existing.closed && existing.mcLevel == level && !existing.channel.isClosed()) {
            existing.channel.updateLocation(api.createPosition(centerPos.x, centerPos.y, centerPos.z));
            existing.channel.setDistance(clampedDist);
            existing.distance = clampedDist;
            existing.gain = gain;
            existing.muted = muted;
            if (muted || gain <= 0.001f) {
                existing.stopPlaybackAndClear();
            }
            return;
        }

        UUID channelId = UUID.nameUUIDFromBytes(("serverbrowser-screen-" + screenId).getBytes(StandardCharsets.UTF_8));
        LocationalAudioChannel channel = api.createLocationalAudioChannel(
            channelId,
            api.fromServerLevel(level),
            api.createPosition(centerPos.x, centerPos.y, centerPos.z)
        );
        if (channel == null) {
            return;
        }

        channel.setCategory(CATEGORY_ID);
        channel.setDistance(clampedDist);

        ScreenAudioState newState = new ScreenAudioState(screenId, level, channel, clampedDist, gain, muted);
        ScreenAudioState old = screenStates.put(screenId, newState);
        if (old != null) {
            old.close();
        }
    }

    @Override
    public void updateAudioSettings(int screenId, float distance, int volumePercent, boolean muted) {
        ScreenAudioState state = screenStates.get(screenId);
        if (state == null || state.closed) {
            return;
        }

        float clampedDist = Math.max(1.0f, distance);
        float gain = Math.max(0.0f, Math.min(2.0f, volumePercent / 100.0f));
        state.distance = clampedDist;
        state.gain = gain;
        state.muted = muted;

        if (!state.channel.isClosed()) {
            state.channel.setDistance(clampedDist);
        }
        if (muted || gain <= 0.001f) {
            state.stopPlaybackAndClear();
        }
    }

    @Override
    public void pushPcm(int screenId, short[] pcm48kMono) {
        VoicechatServerApi api = this.serverApi;
        if (api == null || pcm48kMono == null || pcm48kMono.length == 0) {
            return;
        }
        if (!ServerBrowserConfig.get().enableAudio) {
            return;
        }

        ScreenAudioState state = screenStates.get(screenId);
        if (state == null || state.closed || state.muted || state.gain <= 0.001f) {
            return;
        }

        state.buffer.write(pcm48kMono, 0, pcm48kMono.length);
        state.ensurePlayerStarted(api);
    }

    @Override
    public void removeScreen(int screenId) {
        ScreenAudioState removed = screenStates.remove(screenId);
        if (removed != null) {
            removed.close();
        }
    }

    @Override
    public void stopAll() {
        for (ScreenAudioState state : screenStates.values()) {
            state.close();
        }
        screenStates.clear();
    }

    private static void closeEncoderQuietly(OpusEncoder encoder) {
        if (encoder == null) return;
        try {
            if (!encoder.isClosed()) {
                encoder.close();
            }
        } catch (Exception ignored) {}
    }

    private static final class ScreenAudioState {
        final int screenId;
        final ServerLevel mcLevel;
        final LocationalAudioChannel channel;
        final PcmRingBuffer buffer = new PcmRingBuffer(PcmRingBuffer.DEFAULT_CAPACITY);
        volatile float distance;
        volatile float gain;
        volatile boolean muted;
        volatile boolean closed = false;

        final Object playerLock = new Object();
        AudioPlayer currentPlayer;
        OpusEncoder currentEncoder;
        boolean playerActive = false;

        ScreenAudioState(int screenId, ServerLevel mcLevel, LocationalAudioChannel channel, float distance, float gain, boolean muted) {
            this.screenId = screenId;
            this.mcLevel = mcLevel;
            this.channel = channel;
            this.distance = distance;
            this.gain = gain;
            this.muted = muted;
        }

        void ensurePlayerStarted(VoicechatServerApi api) {
            synchronized (playerLock) {
                if (closed || muted || api == null || channel.isClosed()) {
                    return;
                }
                if (playerActive && currentPlayer != null && !currentPlayer.isStopped()) {
                    return;
                }
                if (buffer.available() < PREBUFFER_SAMPLES) {
                    return;
                }

                OpusEncoder encoder = api.createEncoder(OpusEncoderMode.AUDIO);
                AtomicInteger emptyFrames = new AtomicInteger(0);

                Supplier<short[]> supplier = () -> {
                    if (closed || muted || !ServerBrowserConfig.get().enableAudio) {
                        return null;
                    }
                    short[] frame = new short[FRAME_SIZE];
                    int read = buffer.read(frame, FRAME_SIZE);
                    if (read > 0) {
                        emptyFrames.set(0);
                        float g = gain;
                        if (Math.abs(g - 1.0f) > 0.001f) {
                            PcmRingBuffer.applyGain(frame, g);
                        }
                        return frame;
                    }
                    if (emptyFrames.incrementAndGet() >= MAX_EMPTY_FRAMES) {
                        return null;
                    }
                    return SILENCE_FRAME;
                };

                AudioPlayer player = api.createAudioPlayer(channel, encoder, supplier);
                player.setOnStopped(() -> {
                    synchronized (playerLock) {
                        if (currentPlayer == player) {
                            playerActive = false;
                            currentPlayer = null;
                        }
                        if (currentEncoder == encoder) {
                            currentEncoder = null;
                        }
                    }
                    closeEncoderQuietly(encoder);
                });

                this.currentPlayer = player;
                this.currentEncoder = encoder;
                this.playerActive = true;
                player.startPlaying();
            }
        }

        void stopPlaybackAndClear() {
            buffer.clear();
            AudioPlayer playerToStop;
            synchronized (playerLock) {
                playerToStop = currentPlayer;
                currentPlayer = null;
                playerActive = false;
            }
            if (playerToStop != null) {
                try {
                    if (!playerToStop.isStopped()) {
                        playerToStop.stopPlaying();
                    }
                } catch (Exception ignored) {}
            }
        }

        void close() {
            closed = true;
            buffer.clear();
            AudioPlayer playerToStop;
            OpusEncoder encoderToClose;
            synchronized (playerLock) {
                playerToStop = currentPlayer;
                encoderToClose = currentEncoder;
                currentPlayer = null;
                currentEncoder = null;
                playerActive = false;
            }
            if (playerToStop != null) {
                try {
                    if (!playerToStop.isStopped()) {
                        playerToStop.stopPlaying();
                    }
                } catch (Exception ignored) {}
            }
            closeEncoderQuietly(encoderToClose);
            try {
                if (!channel.isClosed()) {
                    channel.flush();
                }
            } catch (Exception ignored) {}
        }
    }
}
