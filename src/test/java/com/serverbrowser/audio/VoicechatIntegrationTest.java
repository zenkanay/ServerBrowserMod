package com.serverbrowser.audio;

import de.maxhenkel.voicechat.api.Position;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.VolumeCategory;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.LocationalAudioChannel;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;
import de.maxhenkel.voicechat.api.opus.OpusEncoderMode;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class VoicechatIntegrationTest {

    @AfterEach
    void cleanupBridge() {
        AudioBridge.stopAll();
        AudioBridge.clearSink();
    }

    @Test
    void testPcmRingBufferChunkingPaddingAndLatencyCap() {
        PcmRingBuffer ring = new PcmRingBuffer(PcmRingBuffer.DEFAULT_CAPACITY);

        // 1. 2048 サンプル書き込んで 960 サンプル単位で読み出し
        short[] chunk = new short[2048];
        for (int i = 0; i < chunk.length; i++) {
            chunk[i] = (short) (i + 1);
        }
        ring.write(chunk, 0, chunk.length);
        assertEquals(2048, ring.available());

        short[] out = new short[960];
        assertEquals(960, ring.read(out, 960));
        assertEquals(1, out[0]);
        assertEquals(960, out[959]);

        assertEquals(960, ring.read(out, 960));
        assertEquals(961, out[0]);
        assertEquals(1920, out[959]);

        // 2. 端数 (128サンプル) 読み出し時は末尾を0埋め
        assertEquals(128, ring.read(out, 960));
        assertEquals(1921, out[0]);
        assertEquals(2048, out[127]);
        assertEquals(0, out[128]);
        assertEquals(0, out[959]);

        // 3. 空の時は 0
        assertEquals(0, ring.read(out, 960));

        // 4. MAX_BUFFERED_SAMPLES を超えると古いサンプルを自動破棄して遅延蓄積を防止
        short[] huge = new short[20000];
        for (int i = 0; i < huge.length; i++) {
            huge[i] = (short) (i % 30000);
        }
        ring.write(huge, 0, huge.length);
        assertEquals(PcmRingBuffer.MAX_BUFFERED_SAMPLES, ring.available());

        short[] head = new short[1];
        assertEquals(1, ring.read(head, 1));
        assertEquals((short) (20000 - PcmRingBuffer.MAX_BUFFERED_SAMPLES), head[0]);

        // 5. リトルエンディアン PCM16 デコード & ゲインクランプ
        byte[] le = new byte[] { (byte) 0x34, (byte) 0x12, (byte) 0x00, (byte) 0x80 };
        short[] decoded = PcmRingBuffer.decodeLePcm16(le);
        assertArrayEquals(new short[] { 0x1234, Short.MIN_VALUE }, decoded);

        short[] clampTest = new short[] { 20000, -20000 };
        PcmRingBuffer.applyGain(clampTest, 2.0f);
        assertArrayEquals(new short[] { Short.MAX_VALUE, Short.MIN_VALUE }, clampTest);
    }

    @Test
    void testAudioBridgeNoOpWithoutVoicechat() {
        AudioBridge.clearSink();
        assertFalse(AudioBridge.isAvailable());
        assertDoesNotThrow(() -> {
            AudioBridge.registerOrUpdateScreen(1, null, new Vec3(0, 64, 0), 32.0f, 100, false);
            AudioBridge.updateAudioSettings(1, 16.0f, 50, true);
            AudioBridge.pushPcm(1, new short[] { 1, 2, 3 });
            AudioBridge.removeScreen(1);
            AudioBridge.stopAll();
        });
    }

    @Test
    void testVoicechatPluginLifecycleAndStreamingWithMockApi() throws Exception {
        AtomicReference<VolumeCategory> registeredCategory = new AtomicReference<>();
        AtomicReference<String> channelCategory = new AtomicReference<>();
        AtomicReference<Float> channelDistance = new AtomicReference<>(0.0f);
        AtomicReference<Supplier<short[]>> capturedSupplier = new AtomicReference<>();
        AtomicReference<Runnable> capturedOnStopped = new AtomicReference<>();
        AtomicBoolean playerStarted = new AtomicBoolean(false);
        AtomicBoolean playerStopped = new AtomicBoolean(false);
        AtomicBoolean encoderClosed = new AtomicBoolean(false);
        AtomicInteger encoderCount = new AtomicInteger(0);
        AtomicInteger playerCount = new AtomicInteger(0);
        AtomicReference<OpusEncoderMode> capturedMode = new AtomicReference<>();

        LocationalAudioChannel channelProxy = (LocationalAudioChannel) Proxy.newProxyInstance(
            VoicechatIntegrationTest.class.getClassLoader(),
            new Class<?>[] { LocationalAudioChannel.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "setCategory" -> { channelCategory.set((String) args[0]); yield null; }
                case "getCategory" -> channelCategory.get();
                case "setDistance" -> { channelDistance.set((Float) args[0]); yield null; }
                case "getDistance" -> channelDistance.get();
                case "isClosed" -> false;
                case "updateLocation", "flush", "send", "setFilter" -> null;
                default -> null;
            }
        );

        VoicechatServerApi apiProxy = (VoicechatServerApi) Proxy.newProxyInstance(
            VoicechatIntegrationTest.class.getClassLoader(),
            new Class<?>[] { VoicechatServerApi.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "volumeCategoryBuilder" -> createCategoryBuilderProxy();
                case "registerVolumeCategory" -> { registeredCategory.set((VolumeCategory) args[0]); yield null; }
                case "fromServerLevel" -> Proxy.newProxyInstance(
                    VoicechatIntegrationTest.class.getClassLoader(),
                    new Class<?>[] { de.maxhenkel.voicechat.api.ServerLevel.class },
                    (p, m, a) -> null
                );
                case "createPosition" -> createPositionProxy((Double) args[0], (Double) args[1], (Double) args[2]);
                case "createLocationalAudioChannel" -> channelProxy;
                case "createEncoder" -> {
                    if (args != null && args.length == 1) capturedMode.set((OpusEncoderMode) args[0]);
                    encoderCount.incrementAndGet();
                    encoderClosed.set(false);
                    yield (OpusEncoder) Proxy.newProxyInstance(
                        VoicechatIntegrationTest.class.getClassLoader(),
                        new Class<?>[] { OpusEncoder.class },
                        (ep, em, ea) -> switch (em.getName()) {
                            case "isClosed" -> encoderClosed.get();
                            case "close" -> { encoderClosed.set(true); yield null; }
                            case "encode" -> new byte[10];
                            default -> null;
                        }
                    );
                }
                case "createAudioPlayer" -> {
                    playerCount.incrementAndGet();
                    playerStarted.set(false);
                    playerStopped.set(false);
                    @SuppressWarnings("unchecked")
                    Supplier<short[]> sup = (Supplier<short[]>) args[2];
                    capturedSupplier.set(sup);
                    yield (AudioPlayer) Proxy.newProxyInstance(
                        VoicechatIntegrationTest.class.getClassLoader(),
                        new Class<?>[] { AudioPlayer.class },
                        (pp, pm, pa) -> switch (pm.getName()) {
                            case "startPlaying" -> { playerStarted.set(true); yield null; }
                            case "stopPlaying" -> {
                                playerStopped.set(true);
                                Runnable cb = capturedOnStopped.get();
                                if (cb != null) cb.run();
                                yield null;
                            }
                            case "isStarted" -> playerStarted.get();
                            case "isPlaying" -> playerStarted.get() && !playerStopped.get();
                            case "isStopped" -> playerStopped.get();
                            case "setOnStopped" -> { capturedOnStopped.set((Runnable) pa[0]); yield null; }
                            default -> null;
                        }
                    );
                }
                default -> null;
            }
        );

        ServerBrowserVoicechatPlugin plugin = new ServerBrowserVoicechatPlugin();
        plugin.onServerStarted(apiProxy);

        assertTrue(AudioBridge.isAvailable(), "AudioBridge must become available when plugin starts");
        assertNotNull(registeredCategory.get(), "VolumeCategory must be registered");
        assertEquals(ServerBrowserVoicechatPlugin.CATEGORY_ID, registeredCategory.get().getId());

        ServerLevel dummyLevel = allocateDummyServerLevel();
        AudioBridge.registerOrUpdateScreen(1, dummyLevel, new Vec3(10.0, 65.0, 20.0), 48.0f, 50, false);
        assertEquals(ServerBrowserVoicechatPlugin.CATEGORY_ID, channelCategory.get());
        assertEquals(48.0f, channelDistance.get(), 0.01f);

        // プリバッファ (960 * 3 = 2880) 未満ではまだプレイヤー起動しない
        short[] chunk1 = new short[2048];
        for (int i = 0; i < chunk1.length; i++) chunk1[i] = 1000;
        AudioBridge.pushPcm(1, chunk1);
        assertFalse(playerStarted.get(), "Player should wait until prebuffer threshold is reached");

        // 2つ目のチャンクでプリバッファ到達 -> AudioPlayer 起動
        short[] chunk2 = new short[2048];
        for (int i = 0; i < chunk2.length; i++) chunk2[i] = 1000;
        AudioBridge.pushPcm(1, chunk2);
        assertTrue(playerStarted.get(), "AudioPlayer must start once prebuffer threshold is met");
        assertEquals(OpusEncoderMode.AUDIO, capturedMode.get(), "Should use AUDIO Opus mode for video/music");
        assertEquals(1, playerCount.get());

        // サプライヤから 960 サンプル（音量50% -> 1000 * 0.5 = 500）が得られる
        Supplier<short[]> sup = capturedSupplier.get();
        assertNotNull(sup);
        short[] frame = sup.get();
        assertNotNull(frame);
        assertEquals(960, frame.length);
        assertEquals(500, frame[0]);

        // バッファを全て消費
        for (int i = 0; i < 4; i++) {
            assertNotNull(sup.get());
        }
        // バッファ空直後は無音フレームを返し、MAX_EMPTY_FRAMES 到達で null を返して安全停止
        short[] nullResult = null;
        for (int i = 0; i < ServerBrowserVoicechatPlugin.MAX_EMPTY_FRAMES + 2; i++) {
            nullResult = sup.get();
            if (nullResult == null) break;
        }
        assertNull(nullResult, "Supplier must return null after prolonged underrun");

        // onStopped 発火でエンコーダ解放を確認し、次チャンクで新プレイヤーが生成されることを確認
        capturedOnStopped.get().run();
        assertTrue(encoderClosed.get(), "OpusEncoder must close on player stop");

        AudioBridge.pushPcm(1, chunk1);
        AudioBridge.pushPcm(1, chunk2);
        assertEquals(2, playerCount.get(), "A fresh AudioPlayer must be created when new audio arrives");

        // プラグイン停止時クリーンアップ
        plugin.onServerStopped();
        assertFalse(AudioBridge.isAvailable(), "AudioBridge must clear sink on stop");
        assertTrue(encoderClosed.get(), "Encoder must close when server stops");
    }

    private static VolumeCategory.Builder createCategoryBuilderProxy() {
        AtomicReference<String> id = new AtomicReference<>("serverbrowser");
        AtomicReference<String> name = new AtomicReference<>("Server Browser");
        AtomicReference<String> desc = new AtomicReference<>("");
        List<VolumeCategory.Builder> self = new ArrayList<>(1);
        VolumeCategory.Builder builder = (VolumeCategory.Builder) Proxy.newProxyInstance(
            VoicechatIntegrationTest.class.getClassLoader(),
            new Class<?>[] { VolumeCategory.Builder.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "setId" -> { id.set((String) args[0]); yield self.get(0); }
                case "setName" -> { name.set((String) args[0]); yield self.get(0); }
                case "setDescription" -> { desc.set((String) args[0]); yield self.get(0); }
                case "setNameTranslationKey", "setDescriptionTranslationKey", "setIcon" -> self.get(0);
                case "build" -> (VolumeCategory) Proxy.newProxyInstance(
                    VoicechatIntegrationTest.class.getClassLoader(),
                    new Class<?>[] { VolumeCategory.class },
                    (vp, vm, va) -> switch (vm.getName()) {
                        case "getId" -> id.get();
                        case "getName" -> name.get();
                        case "getDescription" -> desc.get();
                        default -> null;
                    }
                );
                default -> null;
            }
        );
        self.add(builder);
        return builder;
    }

    private static Position createPositionProxy(double x, double y, double z) {
        return (Position) Proxy.newProxyInstance(
            VoicechatIntegrationTest.class.getClassLoader(),
            new Class<?>[] { Position.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "getX" -> x;
                case "getY" -> y;
                case "getZ" -> z;
                default -> 0.0;
            }
        );
    }

    private static ServerLevel allocateDummyServerLevel() throws Exception {
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Unsafe unsafe = (Unsafe) f.get(null);
        return (ServerLevel) unsafe.allocateInstance(ServerLevel.class);
    }
}
