package com.serverbrowser;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.serialization.DataResult;
import com.serverbrowser.command.BrowserCommand;
import com.serverbrowser.config.ServerBrowserConfig;
import com.serverbrowser.display.DisplayManager;
import com.serverbrowser.display.ScreenInstance;
import com.serverbrowser.engine.CdpBrowserEngine;
import com.serverbrowser.gui.BrowserDialogGui;
import com.serverbrowser.i18n.ServerBrowserI18n;
import com.serverbrowser.mixin.ItemFrameAccessor;
import com.serverbrowser.client.ResolutionScaleSlider;
import com.serverbrowser.gui.DialogEnterSubmitHost;
import com.serverbrowser.render.MapColorPalette;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.dialog.DialogControlSet;
import net.minecraft.client.gui.screens.dialog.DialogScreen;
import net.minecraft.client.gui.screens.dialog.MultiButtonDialogScreen;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.dialog.Dialog;
import net.minecraft.server.dialog.body.PlainMessage;
import net.minecraft.server.dialog.input.NumberRangeInput;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ServerBrowserModTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void testMixinsAppliedOnMinecraft263() throws Exception {
        // ItemFrameAccessor Mixin が実際に ItemFrame に適用されていることを確認
        assertTrue(ItemFrameAccessor.class.isAssignableFrom(ItemFrame.class),
            "ItemFrameAccessor mixin should be applied to ItemFrame");

        // ServerCommonPacketListenerImplMixin / ServerGamePacketListenerImplMixin がクラスロード時にエラーなく適用されることを確認
        assertNotNull(ServerCommonPacketListenerImpl.class.getName());
        assertNotNull(ServerGamePacketListenerImpl.class.getName());

        if (FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT) {
            assertTrue(DialogEnterSubmitHost.class.isAssignableFrom(DialogScreen.class),
                "DialogScreenMixin should implement DialogEnterSubmitHost on client");
            assertNotNull(DialogControlSet.class.getName());
            assertNotNull(MultiButtonDialogScreen.class.getName());
            assertNotNull(Screen.class.getName());
        }

        // 26.3 の黒コンクリート取得を確認
        assertNotNull(Blocks.CONCRETE.black());
        assertNotNull(Blocks.CONCRETE.black().defaultBlockState());
    }

    @Test
    void testLangFilesAreConsistentAndComplete() throws Exception {
        Map<String, String> en = loadLang("assets/serverbrowser/lang/en_us.json");
        Map<String, String> ja = loadLang("assets/serverbrowser/lang/ja_jp.json");

        assertFalse(en.isEmpty(), "en_us.json must not be empty");
        assertFalse(ja.isEmpty(), "ja_jp.json must not be empty");

        Set<String> enKeys = en.keySet();
        Set<String> jaKeys = ja.keySet();
        assertEquals(enKeys, jaKeys, "en_us.json and ja_jp.json must have identical keys");

        // 以前欠落していたキーと修正されたキーを検証
        assertTrue(en.containsKey("serverbrowser.wand.lore.drag"));
        assertTrue(en.get("serverbrowser.wand.lore.scroll_down").contains("Left Click"),
            "scroll_down in en_us.json should describe Shift + Left Click");

        // バニラクライアント向けフォールバック付き Component が生成されることを確認
        Component comp = ServerBrowserI18n.tr("serverbrowser.msg.created", 1, 3, 2);
        String rendered = comp.getString();
        assertFalse(rendered.equals("serverbrowser.msg.created"), "Fallback should prevent raw key output");
        assertTrue(rendered.contains("#1"), "Formatted fallback should include screen id");
    }

    @Test
    void testMapColorPaletteFullAndSubimageConversion() {
        // 1. フルサイズ 128x128 赤画像
        BufferedImage full = new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = full.createGraphics();
        g.setColor(Color.RED);
        g.fillRect(0, 0, 128, 128);
        g.dispose();

        byte expectedRed = MapColorPalette.getNearestColor(255, 0, 0);
        byte[] fullBytes = MapColorPalette.convertImageToMapBytes(full);
        assertEquals(128 * 128, fullBytes.length);
        assertEquals(expectedRed, fullBytes[0]);
        assertEquals(expectedRed, fullBytes[127 * 128 + 127]);

        // 2. 狭幅 (64x64) で行パディングが崩れないことを確認
        BufferedImage narrow = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        Graphics2D gn = narrow.createGraphics();
        gn.setColor(Color.BLUE);
        gn.fillRect(0, 0, 64, 64);
        gn.dispose();

        byte expectedBlue = MapColorPalette.getNearestColor(0, 0, 255);
        byte[] narrowBytes = MapColorPalette.convertImageToMapBytes(narrow);
        assertEquals(expectedBlue, narrowBytes[0]);
        assertEquals(expectedBlue, narrowBytes[63 * 128 + 63]);
        assertEquals(0, narrowBytes[64], "Pixels outside narrow width must remain 0, not shifted from next row");

        // 3. サブイメージ (非ゼロオフセット) が正しく読まれることを確認
        BufferedImage parent = new BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB);
        Graphics2D gp = parent.createGraphics();
        gp.setColor(Color.BLACK);
        gp.fillRect(0, 0, 200, 200);
        gp.setColor(Color.GREEN);
        gp.fillRect(40, 50, 64, 64);
        gp.dispose();

        BufferedImage sub = parent.getSubimage(40, 50, 64, 64);
        byte expectedGreen = MapColorPalette.getNearestColor(0, 255, 0);
        byte[] subBytes = MapColorPalette.convertImageToMapBytes(sub);
        assertEquals(expectedGreen, subBytes[0]);
        assertEquals(expectedGreen, subBytes[63 * 128 + 63]);
    }

    @Test
    void testCdpUrlAndJsonEscaping() {
        assertTrue(CdpBrowserEngine.isUrl("https://example.com"));
        assertTrue(CdpBrowserEngine.isUrl("example.com/path"));
        assertFalse(CdpBrowserEngine.isUrl("minecraft fabric 26.3"));

        assertEquals("https://example.com", CdpBrowserEngine.formatUrl("example.com"));
        assertTrue(CdpBrowserEngine.formatUrl("マイクラ 検索").startsWith("https://www.google.co.jp/search?hl=ja&q="));

        String escaped = CdpBrowserEngine.escapeJson("a\"b\\c\nd\te\u0001");
        assertEquals("a\\\"b\\\\c\\nd\\te\\u0001", escaped);
    }

    @Test
    void testCommandRegistrationAndParsing() {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        BrowserCommand.register(dispatcher);

        String[] sampleCommands = {
            "browser",
            "browser help",
            "browser help op",
            "browser create",
            "browser create 4 3",
            "browser destroy",
            "browser open https://www.google.com",
            "browser open minecraft 26.3",
            "browser reload",
            "browser back",
            "browser forward",
            "browser home",
            "browser type hello world",
            "browser enter",
            "browser backspace 5",
            "browser click",
            "browser rclick",
            "browser dclick",
            "browser drag",
            "browser scroll up 100",
            "browser scroll down 100",
            "browser wand",
            "browser list",
            "browser info",
            "browser fps 20",
            "browser res 0.005",
            "browser quality 80",
            "browser cursor 1.5",
            "browser destroy_near",
            "browser destroy_id 1",
            "browser reset",
            "browser wand_id 1",
            "browser info_id 1",
            "browser fps_id 1 30",
            "browser res_id 1 2.0",
            "browser quality_id 1 90",
            "browser cursor_id 1 2.5",
            "browser max_fps 60",
            "browser max_res 4.0",
            "browser max_quality 95",
            "browser volume 120",
            "browser mute",
            "browser audio",
            "browser audio on",
            "browser audio off",
            "browser audio_dist 48",
            "browser volume_id 1 80",
            "browser audio_id 1 on",
            "browser audio_id 1 off",
            "browser audio_dist_id 1 64",
            "browser max_audio_dist 128",
            "browser",
            "browser gui",
            "browser menu"
        };

        for (String cmd : sampleCommands) {
            ParseResults<CommandSourceStack> parsed = dispatcher.parse(cmd, null);
            assertTrue(parsed.getExceptions().isEmpty(), "Command should parse cleanly: " + cmd);
            assertNotNull(parsed.getContext().getCommand(), "Command should have executable node: " + cmd);
        }
    }

    @Test
    void testConfigPreservesValidLowerLimitsAndExecutorsRecoverAfterStop() {
        ServerBrowserConfig defaults = new ServerBrowserConfig();
        assertEquals(60, defaults.maxFps, "Default maxFps should be 60");
        assertEquals(60, defaults.defaultFps, "Default display FPS should be 60");

        ServerBrowserConfig config = ServerBrowserConfig.get();
        double origMaxScale = config.maxScale;
        int origMaxWidth = config.maxDisplayWidth;
        try {
            config.maxScale = 4.0;
            config.maxDisplayWidth = 16;
            ServerBrowserConfig.save();
            ServerBrowserConfig.load();

            ServerBrowserConfig reloaded = ServerBrowserConfig.get();
            assertEquals(4.0, reloaded.maxScale, 0.0001, "Valid admin maxScale should not be overwritten on load");
            assertEquals(16, reloaded.maxDisplayWidth, "Valid admin maxDisplayWidth should not be overwritten on load");
        } finally {
            config.maxScale = origMaxScale;
            config.maxDisplayWidth = origMaxWidth;
            ServerBrowserConfig.save();
        }

        // onServerStopping 後でも Executor が自動復旧して RejectedExecutionException が出ないことを確認
        DisplayManager dm = DisplayManager.getInstance();
        dm.onServerStopping(null);
        assertFalse(dm.getRenderExecutor().isShutdown(), "RenderExecutor must recreate after stop");
        assertFalse(dm.getScheduledExecutor().isShutdown(), "ScheduledExecutor must recreate after stop");
        dm.onServerStopping(null);
    }

    @Test
    void testLegacyConfigMigratesDefaultFpsFrom14To60Once() throws Exception {
        Path configPath = FabricLoader.getInstance().getConfigDir().resolve("serverbrowser.json");
        Files.createDirectories(configPath.getParent());
        try {
            Files.writeString(configPath, "{\"maxFps\": 30, \"defaultFps\": 14}\n", StandardCharsets.UTF_8);
            ServerBrowserConfig.load();

            ServerBrowserConfig migrated = ServerBrowserConfig.get();
            assertEquals(ServerBrowserConfig.CURRENT_CONFIG_VERSION, migrated.configVersion);
            assertEquals(60, migrated.maxFps, "Legacy maxFps=30 should migrate to 60");
            assertEquals(60, migrated.defaultFps, "Legacy defaultFps=14 should migrate to 60");

            ScreenInstance screen = new ScreenInstance(
                99, null, new BlockPos(0, 64, 0), Direction.SOUTH, Direction.EAST, Direction.DOWN, 3, 2, 99000
            );
            assertEquals(60, screen.getFps(), "Newly created display must default to 60 fps");

            migrated.maxFps = 30;
            migrated.defaultFps = 14;
            ServerBrowserConfig.save();
            ServerBrowserConfig.load();

            ServerBrowserConfig intentional = ServerBrowserConfig.get();
            assertEquals(30, intentional.maxFps, "Intentional maxFps=30 on v2 config must be preserved");
            assertEquals(14, intentional.defaultFps, "Intentional defaultFps=14 on v2 config must be preserved");
        } finally {
            ServerBrowserConfig current = ServerBrowserConfig.get();
            current.configVersion = ServerBrowserConfig.CURRENT_CONFIG_VERSION;
            current.maxFps = 60;
            current.defaultFps = 60;
            ServerBrowserConfig.save();
        }
    }

    @Test
    void testScreenCenterPositionForWallFloorAndCeiling() {
        ScreenInstance wall = new ScreenInstance(1, null, new BlockPos(0, 10, 0), Direction.SOUTH, Direction.EAST, Direction.DOWN, 3, 2, 1000);
        Vec3 wallCenter = wall.getCenterPosition();
        assertEquals(1.5, wallCenter.x, 1e-6);
        assertEquals(10.0, wallCenter.y, 1e-6);
        assertEquals(1.0, wallCenter.z, 1e-6);

        ScreenInstance floor = new ScreenInstance(2, null, new BlockPos(0, 64, 0), Direction.UP, Direction.EAST, Direction.SOUTH, 3, 2, 2000);
        Vec3 floorCenter = floor.getCenterPosition();
        assertEquals(1.5, floorCenter.x, 1e-6);
        assertEquals(65.0, floorCenter.y, 1e-6);
        assertEquals(1.0, floorCenter.z, 1e-6);

        ScreenInstance ceiling = new ScreenInstance(3, null, new BlockPos(0, 70, 0), Direction.DOWN, Direction.EAST, Direction.NORTH, 3, 2, 3000);
        Vec3 ceilingCenter = ceiling.getCenterPosition();
        assertEquals(1.5, ceilingCenter.x, 1e-6);
        assertEquals(70.0, ceilingCenter.y, 1e-6);
        assertEquals(0.0, ceilingCenter.z, 1e-6);
    }

    @Test
    void testAllDialogGuisEncodeCleanlyIncludingEdgeCases() {
        ScreenInstance screen = new ScreenInstance(
            1, null, new BlockPos(0, 64, 0), Direction.SOUTH, Direction.EAST, Direction.DOWN, 3, 2, 1000
        );

        List<Dialog> dialogs = List.of(
            BrowserDialogGui.buildLauncherDialog(null, true),
            BrowserDialogGui.buildLauncherDialog(null, false),
            BrowserDialogGui.buildControlPanelDialog(null, screen, true),
            BrowserDialogGui.buildControlPanelDialog(null, screen, false),
            BrowserDialogGui.buildSearchDialog(null, screen),
            BrowserDialogGui.buildSettingsDialog(null, screen),
            BrowserDialogGui.buildOpMenuDialog(null, 1),
            BrowserDialogGui.buildOpMenuDialog(null, null),
            BrowserDialogGui.buildOpScreensDialog(null, 1),
            BrowserDialogGui.buildServerLimitsDialog(null, 1),
            BrowserDialogGui.buildCreateDialog(null, 1),
            BrowserDialogGui.buildDestroyConfirmDialog(null, screen),
            BrowserDialogGui.buildResetConfirmDialog(null, 1)
        );

        for (int i = 0; i < dialogs.size(); i++) {
            DataResult<Tag> encoded = Dialog.DIRECT_CODEC.encodeStart(NbtOps.INSTANCE, dialogs.get(i));
            assertTrue(encoded.result().isPresent(), "Dialog #" + i + " failed to encode: " + encoded.error());
            assertTrue(encoded.error().isEmpty(), "Dialog #" + i + " produced encode error: " + encoded.error());
        }

        screen.setScale(2.0);
        try {
            assertEquals(768, screen.getRenderWidth(), "3x2 screen at 2.0x scale should render at 768 px width");
            assertEquals(512, screen.getRenderHeight(), "3x2 screen at 2.0x scale should render at 512 px height");
            Dialog scaledDialog = BrowserDialogGui.buildSettingsDialog(null, screen);
            assertTrue(
                scaledDialog.common().body().stream()
                    .filter(b -> b instanceof PlainMessage)
                    .map(b -> ((PlainMessage) b).contents().getString())
                    .anyMatch(s -> s.contains("768x512 px")),
                "Settings status line should show scaled pixel resolution 768x512 px"
            );
            DataResult<Tag> scaledSettings = Dialog.DIRECT_CODEC.encodeStart(NbtOps.INSTANCE, scaledDialog);
            assertTrue(scaledSettings.result().isPresent(), "Scaled settings dialog failed to encode: " + scaledSettings.error());
            assertTrue(scaledSettings.error().isEmpty(), "Scaled settings dialog produced encode error: " + scaledSettings.error());

            if (FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT) {
                ResolutionScaleSlider slider = new ResolutionScaleSlider(
                    new NumberRangeInput(
                        250,
                        Component.literal("Scale"),
                        "options.generic_value",
                        new NumberRangeInput.RangeInfo(0.25f, 4.0f, Optional.of(2.0f), Optional.of(0.25f))
                    ),
                    384,
                    256
                );
                assertTrue(slider.getMessage().getString().contains("768x512 px"),
                    "ResolutionScaleSlider should display live scaled pixel resolution: " + slider.getMessage().getString());
                assertEquals(FloatTag.valueOf(2.0f), slider.asTag());

                java.util.List<net.minecraft.nbt.CompoundTag> livePayloads = new java.util.ArrayList<>();
                java.util.List<net.minecraft.resources.Identifier> liveIds = new java.util.ArrayList<>();
                com.serverbrowser.gui.DialogEnterSubmitHost hostStub = new com.serverbrowser.gui.DialogEnterSubmitHost() {
                    @Override public void serverbrowser$setEnterAction(Runnable action, boolean autoFocusEditBox) {}
                    @Override public boolean serverbrowser$trySubmitOnEnter() { return false; }
                    @Override public boolean serverbrowser$shouldAutoFocusEditBox() { return false; }
                    @Override public Dialog serverbrowser$getDialog() { return null; }
                    @Override public void serverbrowser$markInlineAction(String actionPath) {}
                    @Override public boolean serverbrowser$isInlineAction(String actionPath) { return false; }
                    @Override public void serverbrowser$sendBackgroundCustomAction(
                            net.minecraft.resources.Identifier id,
                            net.minecraft.nbt.CompoundTag payload) {
                        liveIds.add(id);
                        livePayloads.add(payload);
                    }
                };
                com.serverbrowser.client.LiveVolumeSlider volumeSlider = new com.serverbrowser.client.LiveVolumeSlider(
                    new NumberRangeInput(
                        250,
                        Component.literal("Volume"),
                        "options.generic_value",
                        new NumberRangeInput.RangeInfo(0.0f, 200.0f, Optional.of(100.0f), Optional.of(1.0f))
                    ),
                    42,
                    hostStub
                );
                assertTrue(volumeSlider.getMessage().getString().contains("100"),
                    "LiveVolumeSlider should display initial volume: " + volumeSlider.getMessage().getString());
                assertEquals("100", volumeSlider.asTemplateSubstitution());
                assertEquals(FloatTag.valueOf(100.0f), volumeSlider.asTag());
                try {
                    java.lang.reflect.Method setValueMethod =
                        net.minecraft.client.gui.components.AbstractSliderButton.class.getDeclaredMethod("setValue", double.class);
                    setValueMethod.setAccessible(true);
                    setValueMethod.invoke(volumeSlider, 0.75d);
                    setValueMethod.invoke(volumeSlider, 0.90d);
                } catch (ReflectiveOperationException e) {
                    fail("Failed to simulate slider drag on LiveVolumeSlider", e);
                }
                assertEquals(1, liveIds.size(), "Rapid consecutive drags within throttle window should emit one live packet");
                assertEquals("gui/live_volume", liveIds.get(0).getPath());
                assertEquals(42, livePayloads.get(0).getInt("screen_id").orElse(0));
                assertEquals(150, livePayloads.get(0).getInt("volume").orElse(-1));
                assertFalse(livePayloads.get(0).getBoolean("persist").orElse(true));
                assertEquals("180", volumeSlider.asTemplateSubstitution());
                assertEquals(FloatTag.valueOf(180.0f), volumeSlider.asTag());
            }
        } finally {
            screen.setScale(1.0);
        }

        ServerBrowserConfig config = ServerBrowserConfig.get();
        int origMaxFps = config.maxFps;
        int origMaxQuality = config.maxQuality;
        double origMaxScale = config.maxScale;
        float origMaxAudioDist = config.maxAudioDistance;
        int origMaxWidth = config.maxDisplayWidth;
        int origMaxHeight = config.maxDisplayHeight;
        try {
            config.maxFps = 1;
            config.maxQuality = 1;
            config.maxScale = 0.2;
            config.maxAudioDistance = 1.0f;
            config.maxDisplayWidth = 1;
            config.maxDisplayHeight = 1;

            List<Dialog> edgeDialogs = List.of(
                BrowserDialogGui.buildSettingsDialog(null, screen),
                BrowserDialogGui.buildCreateDialog(null, 1),
                BrowserDialogGui.buildServerLimitsDialog(null, 1)
            );
            for (int i = 0; i < edgeDialogs.size(); i++) {
                DataResult<Tag> encoded = Dialog.DIRECT_CODEC.encodeStart(NbtOps.INSTANCE, edgeDialogs.get(i));
                assertTrue(encoded.result().isPresent(), "Edge Dialog #" + i + " failed to encode: " + encoded.error());
                assertTrue(encoded.error().isEmpty(), "Edge Dialog #" + i + " produced encode error: " + encoded.error());
            }
        } finally {
            config.maxFps = origMaxFps;
            config.maxQuality = origMaxQuality;
            config.maxScale = origMaxScale;
            config.maxAudioDistance = origMaxAudioDist;
            config.maxDisplayWidth = origMaxWidth;
            config.maxDisplayHeight = origMaxHeight;
            ServerBrowserConfig.save();
        }
    }

    @Test
    void testPerScreenBrowserDataPersistenceAndIsolation() throws Exception {
        ServerBrowserConfig deserializedDefault = new Gson().fromJson("{}", ServerBrowserConfig.class);
        assertTrue(deserializedDefault.persistBrowserData, "persistBrowserData should default to true");

        Dialog nonOpLauncher = BrowserDialogGui.buildLauncherDialog(null, false);
        assertTrue(nonOpLauncher instanceof net.minecraft.server.dialog.MultiActionDialog);
        net.minecraft.server.dialog.MultiActionDialog launcherDialog = (net.minecraft.server.dialog.MultiActionDialog) nonOpLauncher;
        boolean hasSelectScreen = launcherDialog.actions().stream()
            .anyMatch(btn -> btn.action().isPresent()
                && btn.action().get() instanceof net.minecraft.server.dialog.action.CustomAll custom
                && "gui/select_screen".equals(custom.id().getPath()));
        assertFalse(hasSelectScreen, "Non-OP launcher dialog must not expose display list entries");

        CdpBrowserEngine engine = CdpBrowserEngine.findAndCreate();
        if (engine == null || !engine.isAvailable()) {
            return;
        }

        com.sun.net.httpserver.HttpServer httpServer = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 0), 0
        );
        byte[] htmlBytes = "<!doctype html><html><body>sb-test</body></html>".getBytes(StandardCharsets.UTF_8);
        httpServer.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, htmlBytes.length);
            try (java.io.OutputStream os = exchange.getResponseBody()) {
                os.write(htmlBytes);
            }
        });
        httpServer.start();
        Path profilesRoot = Files.createTempDirectory("sb_unit_profiles_");
        String testUrl = "http://127.0.0.1:" + httpServer.getAddress().getPort() + "/";
        try {
            engine.setProfilesRootDir(profilesRoot);
            assertEquals(profilesRoot.resolve("screen_1"), engine.getProfileDir(1));

            assertNotNull(engine.renderPageForScreen(1, testUrl, 384, 256, 75, 30, 1.0, 0));
            assertNotNull(engine.renderPageForScreen(2, testUrl, 384, 256, 75, 30, 1.0, 0));

            CdpBrowserEngine.TabSession s1 = engine.getOrCreateSession(1, testUrl, 384, 256);
            CdpBrowserEngine.TabSession s2 = engine.getOrCreateSession(2, testUrl, 384, 256);

            s1.sendCommand("Runtime.evaluate", Map.of(
                "expression", "document.cookie='sb_user=alice; max-age=86400; path=/'; localStorage.setItem('sb_key','s1_val'); 'ok'",
                "returnByValue", true
            )).get(5, java.util.concurrent.TimeUnit.SECONDS);

            s2.sendCommand("Runtime.evaluate", Map.of(
                "expression", "document.cookie='sb_user=bob; max-age=86400; path=/'; localStorage.setItem('sb_key','s2_val'); 'ok'",
                "returnByValue", true
            )).get(5, java.util.concurrent.TimeUnit.SECONDS);

            String s1Immediate = extractEvalString(s1.sendCommand("Runtime.evaluate", Map.of(
                "expression", "document.cookie + ' | ' + localStorage.getItem('sb_key')",
                "returnByValue", true
            )).get(5, java.util.concurrent.TimeUnit.SECONDS));
            String s2Immediate = extractEvalString(s2.sendCommand("Runtime.evaluate", Map.of(
                "expression", "document.cookie + ' | ' + localStorage.getItem('sb_key')",
                "returnByValue", true
            )).get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(s1Immediate.contains("sb_user=alice") && s1Immediate.contains("s1_val") && !s1Immediate.contains("bob"),
                "Screen 1 immediate state mismatch: " + s1Immediate);
            assertTrue(s2Immediate.contains("sb_user=bob") && s2Immediate.contains("s2_val") && !s2Immediate.contains("alice"),
                "Screen 2 immediate state mismatch: " + s2Immediate);

            // Simulate world exit -> graceful Chrome shutdown without wiping persistent profiles
            engine.stop();
            assertTrue(Files.isDirectory(profilesRoot.resolve("screen_1")), "Screen 1 profile should persist after engine.stop()");
            assertTrue(Files.isDirectory(profilesRoot.resolve("screen_2")), "Screen 2 profile should persist after engine.stop()");

            // Simulate re-entering the world -> reopen screens against saved profiles
            engine.setProfilesRootDir(profilesRoot);
            assertNotNull(engine.renderPageForScreen(1, testUrl, 384, 256, 75, 30, 1.0, 0));
            assertNotNull(engine.renderPageForScreen(2, testUrl, 384, 256, 75, 30, 1.0, 0));

            CdpBrowserEngine.TabSession s1Reopened = engine.getOrCreateSession(1, testUrl, 384, 256);
            CdpBrowserEngine.TabSession s2Reopened = engine.getOrCreateSession(2, testUrl, 384, 256);

            String s1Restored = extractEvalString(s1Reopened.sendCommand("Runtime.evaluate", Map.of(
                "expression", "document.cookie + ' | ' + localStorage.getItem('sb_key')",
                "returnByValue", true
            )).get(5, java.util.concurrent.TimeUnit.SECONDS));
            String s2Restored = extractEvalString(s2Reopened.sendCommand("Runtime.evaluate", Map.of(
                "expression", "document.cookie + ' | ' + localStorage.getItem('sb_key')",
                "returnByValue", true
            )).get(5, java.util.concurrent.TimeUnit.SECONDS));

            assertTrue(s1Restored.contains("sb_user=alice") && s1Restored.contains("s1_val") && !s1Restored.contains("bob"),
                "Screen 1 did not persist browser state across restart: " + s1Restored);
            assertTrue(s2Restored.contains("sb_user=bob") && s2Restored.contains("s2_val") && !s2Restored.contains("alice"),
                "Screen 2 did not persist browser state across restart: " + s2Restored);

            // Destroying screen 1 should remove only screen_1 profile while preserving screen_2
            engine.closeTabAndDeleteProfile(1);
            engine.awaitPendingCleanup(1);
            assertFalse(Files.exists(profilesRoot.resolve("screen_1")), "Screen 1 profile should be deleted on destroy");
            assertTrue(Files.isDirectory(profilesRoot.resolve("screen_2")), "Screen 2 profile should remain untouched");
        } finally {
            engine.stop();
            httpServer.stop(0);
            try (var walk = Files.walk(profilesRoot)) {
                walk.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
            }
        }
    }

    private static String extractEvalString(String cdpJson) {
        com.google.gson.JsonObject root = com.google.gson.JsonParser.parseString(cdpJson).getAsJsonObject();
        return root.getAsJsonObject("result").getAsJsonObject("result").get("value").getAsString();
    }

    private static Map<String, String> loadLang(String path) throws Exception {
        try (InputStream is = ServerBrowserModTest.class.getClassLoader().getResourceAsStream(path)) {
            assertNotNull(is, "Missing lang resource: " + path);
            try (InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
                Type type = new TypeToken<Map<String, String>>() {}.getType();
                return new Gson().fromJson(reader, type);
            }
        }
    }
}
