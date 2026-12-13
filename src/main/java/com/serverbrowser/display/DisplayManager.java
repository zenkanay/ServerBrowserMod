package com.serverbrowser.display;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.serverbrowser.audio.AudioBridge;
import com.serverbrowser.config.ServerBrowserConfig;
import com.serverbrowser.engine.BuiltinSearchEngine;
import com.serverbrowser.engine.CdpBrowserEngine;
import com.serverbrowser.engine.IBrowserEngine;
import com.serverbrowser.i18n.ServerBrowserI18n;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Prediction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.image.BufferedImage;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class DisplayManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(DisplayManager.class);
    private static final DisplayManager INSTANCE = new DisplayManager();

    public static final String WAND_MARKER = "§6§lブラウザリモコン";
    private static final int MAP_ID_BASE = 2_000_000;
    private static final int MAP_ID_STRIDE = 50_000;

    // 全ての設置されたディスプレイ（ID -> ScreenInstance）
    private final Map<Integer, ScreenInstance> screens = new ConcurrentHashMap<>();
    private final Object executorLock = new Object();
    private ExecutorService renderExecutor;
    private ScheduledExecutorService scheduledExecutor;
    // 追従リフレッシュの多重実行・タスク重複を防止するデバウンス管理
    private final Map<Integer, ScheduledFuture<?>> followUpTasks = new ConcurrentHashMap<>();

    public ExecutorService getRenderExecutor() {
        synchronized (executorLock) {
            if (renderExecutor == null || renderExecutor.isShutdown() || renderExecutor.isTerminated()) {
                renderExecutor = Executors.newFixedThreadPool(4, r -> {
                    Thread t = new Thread(r, "ServerBrowser-Render");
                    t.setDaemon(true);
                    return t;
                });
            }
            return renderExecutor;
        }
    }

    public ScheduledExecutorService getScheduledExecutor() {
        synchronized (executorLock) {
            if (scheduledExecutor == null || scheduledExecutor.isShutdown() || scheduledExecutor.isTerminated()) {
                scheduledExecutor = Executors.newScheduledThreadPool(2, r -> {
                    Thread t = new Thread(r, "ServerBrowser-Scheduler");
                    t.setDaemon(true);
                    return t;
                });
            }
            return scheduledExecutor;
        }
    }

    private final CdpBrowserEngine cdpEngine;
    private final BuiltinSearchEngine builtinEngine;
    private volatile String preferredEngine = "cdp";

    private int tickCounter = 0;
    private volatile boolean screensLoadedForServer = false;

    // チャタリング防止用デバウンス（プレイヤーUUID -> 最終右クリック時刻）
    private final Map<UUID, Long> lastClickTimestamps = new ConcurrentHashMap<>();

    // クリック回数追跡（ダブルクリック判定用: プレイヤーUUID -> 直前クリックカウント）
    private final Map<UUID, Integer> lastClickCounts = new ConcurrentHashMap<>();

    // スクロール連打詰まり防止用デバウンス（プレイヤーUUID -> 最終スクロール時刻）
    private final Map<UUID, Long> lastScrollTimestamps = new ConcurrentHashMap<>();

    // 右クリック直後のスイングパケット誤検知防止用タイムスタンプ
    private final Map<UUID, Long> lastRightClickTimestamps = new ConcurrentHashMap<>();

    // UseEntityCallback と UseItemCallback の同一入力二重発火防止（Tick + 短時間ガード）
    private final Map<UUID, Integer> lastWandActionTicks = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastWandActionTimestamps = new ConcurrentHashMap<>();

    // ドラッグトグルの二重実行防止用タイムスタンプ
    private final Map<UUID, Long> lastDragToggleTimestamps = new ConcurrentHashMap<>();

    // 空振りスイング保留キュー（プレイヤーUUID -> 登録Tick数）
    private final Map<UUID, Integer> pendingSwingTicks = new ConcurrentHashMap<>();

    // 画面の自動ライブ更新実行中フラグ
    private final Set<Integer> activeUpdatingScreens = ConcurrentHashMap.newKeySet();

    private volatile MinecraftServer currentServer;
    private final AtomicInteger nextMapIdCounter = new AtomicInteger(100);

    public int allocateBaseMapId() {
        return MAP_ID_BASE + nextMapIdCounter.getAndIncrement() * MAP_ID_STRIDE;
    }

    private void reserveBaseMapId(int existingBaseMapId) {
        if (existingBaseMapId >= MAP_ID_BASE) {
            int usedSlot = ((existingBaseMapId - MAP_ID_BASE) / MAP_ID_STRIDE) + 1;
            nextMapIdCounter.accumulateAndGet(usedSlot, Math::max);
        }
    }

    private DisplayManager() {
        this.cdpEngine = CdpBrowserEngine.findAndCreate();
        this.builtinEngine = new BuiltinSearchEngine();
        if (this.cdpEngine != null && this.cdpEngine.isAvailable()) {
            this.preferredEngine = "cdp";
            LOGGER.info("Real Chromium Multi-Tab CDP engine is active!");

            this.cdpEngine.setGlobalFrameConsumer((screenId, frame) -> {
                ScreenInstance screen = screens.get(screenId);
                MinecraftServer server = this.currentServer;
                if (screen != null && server != null) {
                    screen.updateDisplayFromAsync(frame, server);
                }
            });
            this.cdpEngine.setGlobalAudioConsumer((screenId, pcm) -> AudioBridge.pushPcm(screenId, pcm));
        } else {
            this.preferredEngine = "builtin";
            LOGGER.info("Chromium not found, using Fast Builtin Engine.");
        }
        AudioBridge.setOnSinkAvailableCallback(this::syncAllScreensAudio);
    }

    public void syncAllScreensAudio() {
        for (ScreenInstance screen : screens.values()) {
            syncScreenAudio(screen);
        }
    }

    public void syncScreenAudio(ScreenInstance screen) {
        if (screen == null) return;
        AudioBridge.registerOrUpdateScreen(
            screen.getId(),
            screen.getLevel(),
            screen.getCenterPosition(),
            screen.getAudioDistance(),
            screen.getVolume(),
            screen.isAudioMuted()
        );
        boolean tabCapture = AudioBridge.isAvailable()
            && ServerBrowserConfig.get().enableAudio
            && !screen.isAudioMuted()
            && screen.getVolume() > 0;
        if (cdpEngine != null) {
            cdpEngine.setScreenAudioEnabled(screen.getId(), tabCapture);
        }
    }

    public static DisplayManager getInstance() {
        return INSTANCE;
    }

    public IBrowserEngine getActiveEngine() {
        if ("builtin".equalsIgnoreCase(preferredEngine) || cdpEngine == null || !cdpEngine.isAvailable()) {
            return builtinEngine;
        }
        return cdpEngine;
    }

    public void setPreferredEngine(String engine) {
        this.preferredEngine = engine.toLowerCase(Locale.ROOT);
    }

    public String getPreferredEngine() {
        return preferredEngine;
    }

    public Map<Integer, ScreenInstance> getAllScreens() {
        return Collections.unmodifiableMap(screens);
    }

    public ScreenInstance getScreen(int id) {
        return screens.get(id);
    }

    public void dispatchMouseMove(int screenId, int x, int y) {
        if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
            cdpEngine.dispatchMouseMove(screenId, x, y);
        }
    }

    public void dispatchMouseDrag(int screenId, int x, int y) {
        if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
            cdpEngine.dispatchMouseDrag(screenId, x, y);
        }
    }

    public void dispatchMousePress(int screenId, int x, int y) {
        if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
            cdpEngine.dispatchMousePress(screenId, x, y);
        }
    }

    public void dispatchMouseRelease(int screenId, int x, int y) {
        if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
            cdpEngine.dispatchMouseRelease(screenId, x, y);
        }
    }

    /**
     * ドラッグ操作のトグル（つかむ / 離す）
     */
    public void toggleDrag(ServerPlayer player, MinecraftServer server) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }
        toggleDrag(player, screen, server);
    }

    public void toggleDrag(ServerPlayer player, ScreenInstance screen, MinecraftServer server) {
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }

        long now = System.currentTimeMillis();
        Long lastToggle = lastDragToggleTimestamps.get(player.getUUID());
        if (lastToggle != null && (now - lastToggle < 400)) {
            return;
        }
        lastDragToggleTimestamps.put(player.getUUID(), now);

        screen.wakePointer();
        screen.updatePointerFromPlayer(player, server);
        int px = screen.getPointerX();
        int py = screen.getPointerY();
        if (px < 0 || py < 0) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.aim_at_screen"));
            return;
        }

        ServerLevel level = player.level();
        int screenId = screen.getId();

        if (!screen.isDragging()) {
            screen.setDragging(true);
            dispatchMousePress(screenId, px, py);
            level.playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.ARMOR_EQUIP_IRON.value(), SoundSource.PLAYERS, 0.9f, 1.4f);
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.drag_started"));
        } else {
            screen.setDragging(false);
            dispatchMouseRelease(screenId, px, py);
            level.playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.ITEM_FRAME_REMOVE_ITEM, SoundSource.PLAYERS, 0.9f, 1.2f);
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.drag_ended"));
        }

        screen.refreshPointerTile(server);
    }

    private void cleanupScreenResources(int screenId) {
        ScheduledFuture<?> f = followUpTasks.remove(screenId);
        if (f != null && !f.isDone()) {
            f.cancel(false);
        }
        activeUpdatingScreens.remove(screenId);
        AudioBridge.removeScreen(screenId);
        if (cdpEngine != null) {
            cdpEngine.closeTabAndDeleteProfile(screenId);
        }
    }

    /**
     * ワールドに存在しない幽霊画面（ブロックも額縁も消滅した画面）を自動検出してクリーンアップ
     */
    public synchronized void cleanupGhostScreens(MinecraftServer server) {
        if (server == null || screens.isEmpty()) return;
        List<Integer> toRemove = new ArrayList<>();
        for (Map.Entry<Integer, ScreenInstance> entry : screens.entrySet()) {
            ScreenInstance s = entry.getValue();
            ServerLevel level = s.getLevel();
            if (level != null) {
                BlockPos wallPos = s.getOriginWallPos();
                if (!level.isLoaded(wallPos)) {
                    continue;
                }
                boolean wallExists = level.getBlockState(wallPos).is(Blocks.CONCRETE.black());
                boolean framesExist = !level.getEntitiesOfClass(ItemFrame.class, s.getScreenBoundingBox()).isEmpty();
                if (!wallExists && !framesExist) {
                    toRemove.add(entry.getKey());
                }
            }
        }
        for (int id : toRemove) {
            ScreenInstance s = screens.remove(id);
            if (s != null) {
                s.destroyScreen();
                cleanupScreenResources(id);
                LOGGER.info("Cleaned up ghost screen #{}", id);
            }
        }
        if (!toRemove.isEmpty()) {
            saveScreens(server);
        }
    }

    public synchronized int getNextAvailableId(MinecraftServer server) {
        cleanupGhostScreens(server);
        int id = 1;
        while (screens.containsKey(id)) {
            id++;
        }
        return id;
    }

    /**
     * 新しいディスプレイを作成（壁面・床面・天井面の6方向設置対応）
     */
    public ScreenInstance createScreen(ServerPlayer player, int widthTiles, int heightTiles) {
        ServerLevel level = player.level();
        MinecraftServer server = level.getServer();
        this.currentServer = server;
        cleanupGhostScreens(server);

        float pitch = player.getXRot();
        Direction forwardDir = player.getDirection();
        Direction screenFacing;
        Direction rightDir;
        Direction downDir;
        BlockPos originWallPos;

        BlockPos playerPos = player.blockPosition();

        if (pitch > 40.0f) {
            // 床面（上向き）ディスプレイ
            screenFacing = Direction.UP;
            rightDir = forwardDir.getClockWise();
            downDir = forwardDir.getOpposite();
            originWallPos = playerPos.below().relative(forwardDir, heightTiles);
        } else if (pitch < -40.0f) {
            // 天井（下向き）ディスプレイ
            screenFacing = Direction.DOWN;
            rightDir = forwardDir.getClockWise();
            downDir = forwardDir;
            originWallPos = playerPos.above(3).relative(forwardDir, 1);
        } else {
            // 通常の壁面ディスプレイ
            screenFacing = forwardDir.getOpposite();
            rightDir = screenFacing.getCounterClockWise();
            downDir = Direction.DOWN;
            BlockPos wallBaseCorner = playerPos.relative(forwardDir, 2);
            originWallPos = wallBaseCorner.above(heightTiles - 1);
        }

        int screenId = getNextAvailableId(server);
        if (cdpEngine != null && server != null) {
            cdpEngine.setProfilesRootDir(server.getWorldPath(LevelResource.ROOT).resolve("serverbrowser_profiles"));
            cdpEngine.deleteScreenProfile(screenId);
        }
        int baseMapId = allocateBaseMapId();
        ScreenInstance screen = new ScreenInstance(screenId, level, originWallPos, screenFacing, rightDir, downDir, widthTiles, heightTiles, baseMapId);
        screen.buildScreen();
        screen.sendInitialBlankScreen(server);
        screens.put(screenId, screen);
        syncScreenAudio(screen);

        giveRemoteWand(player, screen);
        saveScreens(server);

        return screen;
    }

    public ScreenInstance getHeldScreen(ServerPlayer player) {
        if (player == null) return null;
        return getScreenFromWand(player.getMainHandItem());
    }

    public ScreenInstance getScreenFromWand(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.is(Items.STICK)) return null;

        CustomData customData = stack.get(DataComponents.CUSTOM_DATA);
        if (customData != null) {
            CompoundTag tag = customData.copyTag();
            Optional<Integer> optId = tag.getInt("browser_screen_id");
            if (optId.isPresent()) {
                return screens.get(optId.get());
            }
        }

        Component name = stack.get(DataComponents.CUSTOM_NAME);
        if (name != null) {
            Matcher m = Pattern.compile("(?:画面|Display)\\s*#(\\d+)").matcher(name.getString());
            if (m.find()) {
                int id = Integer.parseInt(m.group(1));
                return screens.get(id);
            }
        }

        return null;
    }

    public boolean isWand(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.is(Items.STICK)) return false;
        CustomData customData = stack.get(DataComponents.CUSTOM_DATA);
        if (customData != null && customData.copyTag().getInt("browser_screen_id").isPresent()) {
            return true;
        }
        Component name = stack.get(DataComponents.CUSTOM_NAME);
        if (name != null) {
            String str = name.getString();
            return str.contains("ブラウザリモコン") || str.contains("Browser Remote Wand") ||
                   str.contains("画面 #") || str.contains("Display #");
        }
        return false;
    }

    public boolean isHoldingRemoteWand(ServerPlayer player) {
        if (player == null) return false;
        return isWand(player.getMainHandItem());
    }

    /**
     * ディスプレイ専用のリモコン棒を付与 (バニラクライアント多言語フォールバック完全対応 & アイテム消失防止)
     */
    public void giveRemoteWand(ServerPlayer player, ScreenInstance screen) {
        ItemStack wand = new ItemStack(Items.STICK);
        wand.set(DataComponents.CUSTOM_NAME, ServerBrowserI18n.tr(player, "serverbrowser.wand.name", screen.getId()));
        wand.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);

        CompoundTag tag = new CompoundTag();
        tag.putInt("browser_screen_id", screen.getId());
        wand.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));

        List<Component> loreLines = List.of(
            ServerBrowserI18n.tr(player, "serverbrowser.wand.lore.screen", screen.getId(), screen.getWidthTiles(), screen.getHeightTiles()),
            ServerBrowserI18n.tr(player, "serverbrowser.wand.lore.click"),
            ServerBrowserI18n.tr(player, "serverbrowser.wand.lore.drag"),
            ServerBrowserI18n.tr(player, "serverbrowser.wand.lore.scroll_up"),
            ServerBrowserI18n.tr(player, "serverbrowser.wand.lore.scroll_down"),
            ServerBrowserI18n.tr(player, "serverbrowser.wand.lore.gui"),
            ServerBrowserI18n.tr(player, "serverbrowser.wand.lore.destroy"),
            ServerBrowserI18n.tr(player, "serverbrowser.wand.lore.note")
        );
        wand.set(DataComponents.LORE, new ItemLore(loreLines));

        // プレイヤーのメインハンドに装備し、元のアイテムはインベントリへ（満杯なら足元へ安全ドロップ）
        ItemStack currentHeld = player.getMainHandItem().copy();
        player.setItemInHand(InteractionHand.MAIN_HAND, wand);
        if (!currentHeld.isEmpty()) {
            player.getInventory().placeItemBackInInventory(currentHeld, Prediction.SERVER_ONLY);
        }

        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.wand_given"));
        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.wand_required"));
    }

    public boolean reacquireWand(ServerPlayer player, int screenId) {
        ScreenInstance screen = screens.get(screenId);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.screen_not_found", screenId));
            return false;
        }
        giveRemoteWand(player, screen);
        return true;
    }

    public boolean reacquireWandNearest(ServerPlayer player) {
        ScreenInstance screen = findLookingOrNearestScreen(player, 10.0);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.no_screen_within_range", 10));
            return false;
        }
        giveRemoteWand(player, screen);
        return true;
    }

    public boolean destroyScreenWithWand(ServerPlayer player) {
        ItemStack wandStack = null;
        if (isWand(player.getMainHandItem())) {
            wandStack = player.getMainHandItem();
        } else if (isWand(player.getOffhandItem())) {
            wandStack = player.getOffhandItem();
        }

        if (wandStack == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_to_destroy"));
            return false;
        }

        ScreenInstance screen = getScreenFromWand(wandStack);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.wand_screen_not_found"));
            return false;
        }

        int targetScreenId = screen.getId();
        screens.remove(targetScreenId);
        screen.destroyScreen();
        cleanupScreenResources(targetScreenId);

        wandStack.shrink(1);

        ServerLevel level = player.level();
        level.playSound(null, player.getX(), player.getY(), player.getZ(),
            SoundEvents.ITEM_FRAME_BREAK, SoundSource.PLAYERS, 1.0f, 1.0f);

        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.destroyed", targetScreenId));
        saveScreens(level.getServer());
        return true;
    }

    public boolean removeNearestScreen(ServerPlayer player, MinecraftServer server) {
        ScreenInstance screen = findLookingOrNearestScreen(player, 16.0);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.no_screen_within_range", 16));
            return false;
        }

        int targetScreenId = screen.getId();
        screens.remove(targetScreenId);
        screen.destroyScreen();
        cleanupScreenResources(targetScreenId);

        removeWandFromInventory(player, targetScreenId);

        ServerLevel level = player.level();
        level.playSound(null, player.getX(), player.getY(), player.getZ(),
            SoundEvents.ITEM_FRAME_BREAK, SoundSource.PLAYERS, 1.0f, 1.0f);

        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.destroyed_near", targetScreenId));
        saveScreens(server);
        return true;
    }

    public boolean destroyScreenById(int targetScreenId, ServerPlayer player, CommandSourceStack source, MinecraftServer server) {
        ScreenInstance screen = screens.remove(targetScreenId);
        if (screen == null) {
            Component msg = ServerBrowserI18n.tr(source, "serverbrowser.msg.screen_not_found", targetScreenId);
            if (source != null) source.sendFailure(msg);
            else if (player != null) player.sendSystemMessage(msg);
            return false;
        }

        screen.destroyScreen();
        cleanupScreenResources(targetScreenId);
        if (player != null) {
            removeWandFromInventory(player, targetScreenId);
            ServerLevel level = player.level();
            level.playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.ITEM_FRAME_BREAK, SoundSource.PLAYERS, 1.0f, 1.0f);
        }

        Component okMsg = ServerBrowserI18n.tr(source, "serverbrowser.msg.destroyed", targetScreenId);
        if (source != null) source.sendSuccess(() -> okMsg, false);
        else if (player != null) player.sendSystemMessage(okMsg);
        saveScreens(server);
        return true;
    }

    public boolean resetAllScreens(ServerPlayer player, CommandSourceStack source, MinecraftServer server) {
        if (screens.isEmpty()) {
            Component msg = ServerBrowserI18n.tr(source, "serverbrowser.msg.reset_empty");
            if (source != null) source.sendSuccess(() -> msg, false);
            else if (player != null) player.sendSystemMessage(msg);
            return false;
        }

        for (ScreenInstance s : screens.values()) {
            s.destroyScreen();
            cleanupScreenResources(s.getId());
        }
        screens.clear();

        if (player != null) {
            for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
                ItemStack stack = player.getInventory().getItem(i);
                if (isWand(stack)) {
                    player.getInventory().setItem(i, ItemStack.EMPTY);
                }
            }
        }

        saveScreens(server);
        Component msg = ServerBrowserI18n.tr(source, "serverbrowser.msg.reset_done");
        if (source != null) source.sendSuccess(() -> msg, false);
        else if (player != null) player.sendSystemMessage(msg);
        return true;
    }

    private void removeWandFromInventory(ServerPlayer player, int screenId) {
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            ItemStack stack = player.getInventory().getItem(i);
            if (isWand(stack)) {
                ScreenInstance s = getScreenFromWand(stack);
                if (s == null || s.getId() == screenId) {
                    player.getInventory().setItem(i, ItemStack.EMPTY);
                }
            }
        }
    }

    public boolean isScreenWithinRange(ServerPlayer player, ScreenInstance screen, double maxDist) {
        if (player == null || screen == null || !screen.getLevel().equals(player.level())) {
            return false;
        }
        return getDistanceSqToScreen(player, screen) <= maxDist * maxDist;
    }

    private ScreenInstance findLookingOrNearestScreen(ServerPlayer player, double maxDist) {
        ScreenInstance closest = null;
        double closestDistSq = maxDist * maxDist;
        for (ScreenInstance s : screens.values()) {
            if (!s.getLevel().equals(player.level())) continue;
            double distSq = getDistanceSqToScreen(player, s);
            if (distSq <= closestDistSq) {
                closestDistSq = distSq;
                closest = s;
            }
        }
        return closest;
    }

    private double getDistanceSqToScreen(ServerPlayer player, ScreenInstance screen) {
        Direction rightDir = screen.getRightDir();
        Direction downDir = screen.getDownDir();
        double minDistSq = Double.MAX_VALUE;
        for (int y = 0; y < screen.getHeightTiles(); y++) {
            for (int x = 0; x < screen.getWidthTiles(); x++) {
                BlockPos framePos = screen.getOriginWallPos().relative(rightDir, x).relative(downDir, y).relative(screen.getFacing());
                double distSq = player.distanceToSqr(framePos.getX() + 0.5, framePos.getY() + 0.5, framePos.getZ() + 0.5);
                if (distSq < minDistSq) {
                    minDistSq = distSq;
                }
            }
        }
        return minDistSq;
    }

    public void onServerStopping(MinecraftServer server) {
        LOGGER.info("Saving screens and stopping browser engine...");
        saveScreens(server);
        screens.clear();
        screensLoadedForServer = false;
        currentServer = null;
        tickCounter = 0;
        nextMapIdCounter.set(100);

        followUpTasks.values().forEach(f -> f.cancel(false));
        followUpTasks.clear();
        activeUpdatingScreens.clear();
        lastClickTimestamps.clear();
        lastClickCounts.clear();
        lastScrollTimestamps.clear();
        lastRightClickTimestamps.clear();
        lastWandActionTicks.clear();
        lastWandActionTimestamps.clear();
        lastDragToggleTimestamps.clear();
        pendingSwingTicks.clear();

        synchronized (executorLock) {
            if (renderExecutor != null && !renderExecutor.isShutdown()) {
                renderExecutor.shutdownNow();
                try {
                    renderExecutor.awaitTermination(1, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                renderExecutor = null;
            }
            if (scheduledExecutor != null && !scheduledExecutor.isShutdown()) {
                scheduledExecutor.shutdownNow();
                try {
                    scheduledExecutor.awaitTermination(1, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                scheduledExecutor = null;
            }
        }

        AudioBridge.stopAll();
        if (cdpEngine != null) {
            cdpEngine.stop();
        }
    }

    public static class ScreenSaveData {
        public int id;
        public String dimension;
        public int originX;
        public int originY;
        public int originZ;
        public String facing;
        public String rightDir;
        public String downDir;
        public int widthTiles;
        public int heightTiles;
        public int baseMapId;
        public int fps;
        public int quality;
        public double scale;
        public double cursorScale;
        public String url;
        public int scrollY;
        public Integer volume;
        public Boolean audioMuted;
        public Float audioDistance;
    }

    public synchronized void saveScreens(MinecraftServer server) {
        if (server == null) return;
        try {
            Path saveDir = server.getWorldPath(LevelResource.ROOT);
            Path saveFile = saveDir.resolve("serverbrowser_screens.json");

            if (screens.isEmpty()) {
                Files.deleteIfExists(saveFile);
                LOGGER.info("No active screens. Removed save file {}", saveFile);
                return;
            }

            List<ScreenSaveData> list = new ArrayList<>();
            for (ScreenInstance s : screens.values()) {
                if (cdpEngine != null && cdpEngine.isAvailable()) {
                    try {
                        String liveUrl = cdpEngine.getActiveUrl(s.getId());
                        if (liveUrl != null && !liveUrl.isEmpty() && !"about:blank".equalsIgnoreCase(liveUrl)) {
                            s.setCurrentTarget(liveUrl);
                        }
                    } catch (Exception ignored) {}
                }

                ScreenSaveData data = new ScreenSaveData();
                data.id = s.getId();
                data.dimension = s.getLevel().dimension().identifier().toString();
                data.originX = s.getOriginWallPos().getX();
                data.originY = s.getOriginWallPos().getY();
                data.originZ = s.getOriginWallPos().getZ();
                data.facing = s.getFacing().getName();
                data.rightDir = s.getRightDir().getName();
                data.downDir = s.getDownDir().getName();
                data.widthTiles = s.getWidthTiles();
                data.heightTiles = s.getHeightTiles();
                data.baseMapId = s.getBaseMapId();
                data.fps = s.getFps();
                data.quality = s.getQuality();
                data.scale = s.getScale();
                data.cursorScale = s.getCursorScale();
                data.url = s.getCurrentTarget();
                data.scrollY = s.getScrollY();
                data.volume = s.getVolume();
                data.audioMuted = s.isAudioMuted();
                data.audioDistance = s.getAudioDistance();
                list.add(data);
            }

            Gson gson = new GsonBuilder().setPrettyPrinting().create();
            String jsonStr = gson.toJson(list);
            Files.writeString(saveFile, jsonStr, StandardCharsets.UTF_8);
            LOGGER.info("Saved {} screens to {}", screens.size(), saveFile);
        } catch (Exception e) {
            LOGGER.error("Failed to save screens: {}", e.getMessage(), e);
        }
    }

    public synchronized void loadScreens(MinecraftServer server) {
        if (server == null) return;
        this.currentServer = server;
        this.screensLoadedForServer = true;
        screens.clear();
        try {
            Path saveDir = server.getWorldPath(LevelResource.ROOT);
            if (cdpEngine != null) {
                cdpEngine.setProfilesRootDir(saveDir.resolve("serverbrowser_profiles"));
            }
            Path saveFile = saveDir.resolve("serverbrowser_screens.json");
            if (!Files.exists(saveFile)) {
                LOGGER.info("No saved screens found at {}", saveFile);
                return;
            }

            String content = Files.readString(saveFile, StandardCharsets.UTF_8);
            Gson gson = new Gson();
            Type listType = new TypeToken<List<ScreenSaveData>>(){}.getType();
            List<ScreenSaveData> list = gson.fromJson(content, listType);

            if (list == null || list.isEmpty()) {
                LOGGER.info("Saved screens file was empty at {}", saveFile);
                return;
            }

            // まずロード済み画面の baseMapId を予約し、以降の allocateBaseMapId() 衝突を 100% 防止
            for (ScreenSaveData data : list) {
                if (data.baseMapId > 0) {
                    reserveBaseMapId(data.baseMapId);
                }
            }

            for (ScreenSaveData data : list) {
                if (data.id <= 0 || data.widthTiles <= 0 || data.heightTiles <= 0) continue;

                ServerLevel level = resolveLevel(server, data.dimension);

                Direction facing = Direction.byName(data.facing);
                if (facing == null) facing = Direction.SOUTH;

                Direction rightDir = Direction.byName(data.rightDir);
                Direction downDir = Direction.byName(data.downDir);
                if (rightDir == null) rightDir = ScreenInstance.getDefaultRightDir(facing);
                if (downDir == null) downDir = ScreenInstance.getDefaultDownDir(facing);

                BlockPos origin = new BlockPos(data.originX, data.originY, data.originZ);
                int baseMapId = data.baseMapId > 0 ? data.baseMapId : allocateBaseMapId();
                ScreenInstance screen = new ScreenInstance(data.id, level, origin, facing, rightDir, downDir, data.widthTiles, data.heightTiles, baseMapId);
                screen.setCurrentTarget(data.url != null && !data.url.isEmpty() ? data.url : "https://www.google.com");
                screen.setScrollY(data.scrollY);
                if (data.fps > 0) screen.setFps(data.fps);
                if (data.quality > 0) screen.setQuality(data.quality);
                if (data.scale > 0.0) screen.setScale(data.scale);
                if (data.cursorScale > 0.0) screen.setCursorScale(data.cursorScale);
                if (data.volume != null) screen.setVolume(data.volume);
                if (data.audioMuted != null) screen.setAudioMuted(data.audioMuted);
                if (data.audioDistance != null && data.audioDistance >= 1.0f) {
                    screen.setAudioDistance(Math.min(ServerBrowserConfig.get().maxAudioDistance, data.audioDistance));
                }

                screen.rebindOrRebuildScreen();
                screens.put(data.id, screen);
                syncScreenAudio(screen);

                final ScreenInstance finalScreen = screen;
                getRenderExecutor().submit(() -> {
                    try {
                        BufferedImage img;
                        if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                            img = cdpEngine.renderPageForScreen(finalScreen.getId(), finalScreen.getCurrentTarget(),
                                finalScreen.getPixelWidth(), finalScreen.getPixelHeight(),
                                finalScreen.getQuality(), finalScreen.getFps(), finalScreen.getScale(),
                                finalScreen.getScrollY());
                            syncScreenAudio(finalScreen);
                        } else {
                            img = builtinEngine.renderPage(finalScreen.getCurrentTarget(), finalScreen.getPixelWidth(), finalScreen.getPixelHeight(), finalScreen.getScrollY());
                        }
                        if (img != null) {
                            finalScreen.updateDisplayFromAsync(img, server);
                        }
                    } catch (Exception ex) {
                        LOGGER.warn("Failed to load initial page for restored screen #{}: {}", finalScreen.getId(), ex.getMessage());
                    }
                });
            }

            LOGGER.info("Successfully restored {} screens from disk!", screens.size());
        } catch (Exception e) {
            LOGGER.error("Failed to load screens: {}", e.getMessage(), e);
        }
    }

    private static ServerLevel resolveLevel(MinecraftServer server, String savedDim) {
        if (savedDim != null && !savedDim.isEmpty()) {
            for (ServerLevel sl : server.getAllLevels()) {
                String idStr = sl.dimension().identifier().toString();
                String keyStr = sl.dimension().toString();
                if (idStr.equals(savedDim) || keyStr.equals(savedDim) || keyStr.contains(savedDim)) {
                    return sl;
                }
            }
        }
        return server.overworld();
    }

    public boolean updateScreenProperties(ScreenInstance screen, Integer fps, Integer quality, Double scale, MinecraftServer server) {
        if (screen == null) return false;
        ServerBrowserConfig config = ServerBrowserConfig.get();

        if (fps != null) {
            int targetFps = Math.max(1, Math.min(config.maxFps, fps));
            screen.setFps(targetFps);
        }
        if (quality != null) {
            int targetQual = Math.max(1, Math.min(config.maxQuality, quality));
            screen.setQuality(targetQual);
        }
        if (scale != null) {
            double targetScale = Math.max(0.001, Math.min(config.maxScale, scale));
            screen.setScale(targetScale);
            screen.clearTileCache();
            screen.refreshPointerTile(server);

            getRenderExecutor().submit(() -> {
                try {
                    BufferedImage img;
                    if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                        img = cdpEngine.renderPageForScreen(screen.getId(), screen.getCurrentTarget(),
                            screen.getPixelWidth(), screen.getPixelHeight(),
                            screen.getQuality(), screen.getFps(), screen.getScale(),
                            screen.getScrollY());
                    } else {
                        img = builtinEngine.renderPage(screen.getCurrentTarget(), screen.getPixelWidth(), screen.getPixelHeight(), screen.getScrollY());
                    }
                    if (img != null) {
                        screen.updateDisplayFromAsync(img, server, true);
                    }
                } catch (Exception ex) {
                    LOGGER.warn("Failed to refresh frame after scale change on screen #{}: {}", screen.getId(), ex.getMessage());
                }
            });
        }

        if (cdpEngine != null && cdpEngine.isAvailable()) {
            cdpEngine.updateScreenSettings(screen.getId(), screen.getPixelWidth(), screen.getPixelHeight(), screen.getQuality(), screen.getFps(), screen.getScale());
        }

        saveScreens(server);
        return true;
    }

    public boolean updateScreenCursor(ScreenInstance screen, double cursorScale, MinecraftServer server) {
        if (screen == null) return false;
        double targetScale = Math.max(0.01, Math.min(100.0, cursorScale));
        screen.setCursorScale(targetScale);
        screen.refreshPointerTile(server);
        saveScreens(server);
        return true;
    }

    public boolean updateScreenAudio(ScreenInstance screen, Integer volume, Boolean muted, Float distance, MinecraftServer server) {
        return updateScreenAudio(screen, volume, muted, distance, server, true);
    }

    public boolean updateScreenAudio(
            ScreenInstance screen,
            Integer volume,
            Boolean muted,
            Float distance,
            MinecraftServer server,
            boolean persistToDisk) {
        if (screen == null) return false;
        ServerBrowserConfig config = ServerBrowserConfig.get();

        if (volume != null) {
            screen.setVolume(Math.max(0, Math.min(200, volume)));
        }
        if (muted != null) {
            screen.setAudioMuted(muted);
        }
        if (distance != null) {
            screen.setAudioDistance(Math.max(1.0f, Math.min(config.maxAudioDistance, distance)));
        }

        AudioBridge.registerOrUpdateScreen(
            screen.getId(),
            screen.getLevel(),
            screen.getCenterPosition(),
            screen.getAudioDistance(),
            screen.getVolume(),
            screen.isAudioMuted()
        );
        AudioBridge.updateAudioSettings(
            screen.getId(),
            screen.getAudioDistance(),
            screen.getVolume(),
            screen.isAudioMuted()
        );
        boolean tabCapture = AudioBridge.isAvailable()
            && config.enableAudio
            && !screen.isAudioMuted()
            && screen.getVolume() > 0;
        if (cdpEngine != null) {
            cdpEngine.setScreenAudioEnabled(screen.getId(), tabCapture);
        }

        if (persistToDisk) {
            saveScreens(server);
        }
        return true;
    }

    public void navigate(ServerPlayer player, String target, MinecraftServer server) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }
        navigateScreen(screen, target, player, server);
    }

    public void navigateScreen(ScreenInstance screen, String target, ServerPlayer player, MinecraftServer server) {
        if (screen == null || target == null) return;

        String trimmed = target.trim();
        boolean isSearch = !CdpBrowserEngine.isUrl(trimmed);
        String resolvedUrl = CdpBrowserEngine.formatUrl(trimmed);

        if (ServerBrowserConfig.get().isDomainBlocked(resolvedUrl)) {
            if (player != null) player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.blocked_domain"));
            return;
        }

        screen.setCurrentTarget(resolvedUrl);
        screen.setScrollY(0);
        screen.setSearchBarSelected(false);
        saveScreens(server);

        if (player != null) {
            if (isSearch) {
                player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.searching", screen.getId(), trimmed));
            } else {
                player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.navigating", screen.getId(), resolvedUrl));
            }
        }

        int screenId = screen.getId();
        getRenderExecutor().submit(() -> {
            BufferedImage image = null;
            try {
                if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                    image = cdpEngine.renderPageForScreen(screenId, resolvedUrl,
                        screen.getPixelWidth(), screen.getPixelHeight(),
                        screen.getQuality(), screen.getFps(), screen.getScale(),
                        screen.getScrollY());
                    syncScreenAudio(screen);
                } else {
                    image = builtinEngine.renderPage(resolvedUrl, screen.getPixelWidth(), screen.getPixelHeight(), screen.getScrollY());
                }
            } catch (Exception e) {
                LOGGER.warn("Render failed on screen #{}, falling back to builtin: {}", screenId, e.getMessage());
                try {
                    image = builtinEngine.renderPage(resolvedUrl, screen.getPixelWidth(), screen.getPixelHeight(), screen.getScrollY());
                } catch (Exception ex) {
                    LOGGER.error("Both engines failed: {}", ex.getMessage(), ex);
                }
            }

            final BufferedImage finalImage = image;
            if (finalImage != null) {
                screen.updateDisplayFromAsync(finalImage, server, true);
                if (player != null && server != null) {
                    server.execute(() -> {
                        if (!player.hasDisconnected()) {
                            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.loaded", screen.getId()));
                        }
                    });
                }
            } else if (player != null && server != null) {
                server.execute(() -> {
                    if (!player.hasDisconnected()) {
                        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.load_failed"));
                    }
                });
            }

            scheduleFollowUpRefresh(screen, server, 450);
        });
    }

    public void scheduleFollowUpRefresh(ScreenInstance screen, MinecraftServer server, long delayMs) {
        if (screen == null || server == null || cdpEngine == null || !cdpEngine.isAvailable() || "builtin".equalsIgnoreCase(preferredEngine)) {
            return;
        }
        int screenId = screen.getId();
        if (!screens.containsKey(screenId)) {
            return;
        }

        ScheduledFuture<?> existing = followUpTasks.remove(screenId);
        if (existing != null && !existing.isDone()) {
            existing.cancel(false);
        }

        try {
            ScheduledFuture<?> future = getScheduledExecutor().schedule(() -> {
                followUpTasks.remove(screenId);
                if (!screens.containsKey(screenId)) return;
                try {
                    int w = screen.getPixelWidth();
                    int h = screen.getPixelHeight();
                    BufferedImage latest = cdpEngine.captureScreenshotForScreen(screenId, w, h);
                    if (latest != null && screen.isImageDifferent(latest)) {
                        screen.updateDisplayFromAsync(latest, server, false);
                        scheduleFollowUpRefresh(screen, server, 800);
                    }
                } catch (Exception ignored) {}
            }, delayMs, TimeUnit.MILLISECONDS);

            followUpTasks.put(screenId, future);
        } catch (RejectedExecutionException ignored) {}
    }

    public void scroll(ServerPlayer player, int delta, MinecraftServer server) {
        long now = System.currentTimeMillis();
        Long lastTime = lastScrollTimestamps.get(player.getUUID());
        if (lastTime != null && (now - lastTime) < 250) {
            return;
        }
        lastScrollTimestamps.put(player.getUUID(), now);

        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) return;

        screen.scroll(delta);
        int screenId = screen.getId();

        screen.updatePointerFromPlayer(player, server);
        final int px = screen.getPointerX();
        final int py = screen.getPointerY();

        getRenderExecutor().submit(() -> {
            BufferedImage image = null;
            try {
                if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                    image = cdpEngine.performScrollForScreen(screenId, px, py, delta,
                        screen.getPixelWidth(), screen.getPixelHeight(),
                        screen.getQuality(), screen.getFps(), screen.getScale(), screen.getCurrentTarget());
                } else {
                    image = builtinEngine.renderPage(screen.getCurrentTarget(), screen.getPixelWidth(), screen.getPixelHeight(), screen.getScrollY());
                }
            } catch (Exception e) {
                LOGGER.warn("Scroll failed for screen #{}, fallback to builtin: {}", screenId, e.getMessage());
                try {
                    image = builtinEngine.renderPage(screen.getCurrentTarget(), screen.getPixelWidth(), screen.getPixelHeight(), screen.getScrollY());
                } catch (Exception ignored) {}
            }

            final BufferedImage finalImage = image;
            if (finalImage != null) {
                screen.updateDisplayFromAsync(finalImage, server);
            }
            scheduleFollowUpRefresh(screen, server, 300);
        });
    }

    public void handleClick(ServerPlayer player, MinecraftServer server) {
        long now = System.currentTimeMillis();
        UUID uuid = player.getUUID();
        Long lastTime = lastClickTimestamps.get(uuid);
        int lastCount = lastClickCounts.getOrDefault(uuid, 0);

        if (lastTime != null && (now - lastTime) < 80) {
            return;
        }

        int clickCount;
        if (lastTime != null && (now - lastTime) <= 450 && lastCount == 1) {
            clickCount = 2;
        } else {
            clickCount = 1;
        }

        lastClickTimestamps.put(uuid, now);
        lastClickCounts.put(uuid, clickCount);

        dispatchClick(player, clickCount, server);
    }

    public void handleDoubleClick(ServerPlayer player, MinecraftServer server) {
        dispatchClick(player, 2, server);
    }

    public void handleDoubleClick(ServerPlayer player, ScreenInstance screen, MinecraftServer server) {
        dispatchClick(player, screen, 2, server);
    }

    public void handleClick(ServerPlayer player, ScreenInstance screen, MinecraftServer server) {
        dispatchClick(player, screen, 1, server);
    }

    public void handleRightClick(ServerPlayer player, MinecraftServer server) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }
        handleRightClick(player, screen, server);
    }

    public void handleRightClick(ServerPlayer player, ScreenInstance screen, MinecraftServer server) {
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }

        screen.wakePointer();
        screen.updatePointerFromPlayer(player, server);
        int px = screen.getPointerX();
        int py = screen.getPointerY();

        if (px < 0 || py < 0) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.aim_at_screen"));
            return;
        }

        ServerLevel level = player.level();
        level.playSound(null, player.getX(), player.getY(), player.getZ(),
            SoundEvents.UI_BUTTON_CLICK.value(), SoundSource.PLAYERS, 0.8f, 1.0f);

        int screenId = screen.getId();
        getRenderExecutor().submit(() -> {
            BufferedImage image = null;
            try {
                if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                    image = cdpEngine.performRightClickForScreen(screenId, px, py,
                        screen.getPixelWidth(), screen.getPixelHeight(),
                        screen.getQuality(), screen.getFps(), screen.getScale(), screen.getCurrentTarget());
                }
            } catch (Exception e) {
                LOGGER.warn("Right click failed for screen #{}: {}", screenId, e.getMessage());
            }

            final BufferedImage finalImage = image;
            if (finalImage != null) {
                screen.updateDisplayFromAsync(finalImage, server);
                if (player != null) {
                    server.execute(() -> {
                        if (!player.hasDisconnected()) {
                            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.right_clicked"));
                        }
                    });
                }
            }
            scheduleFollowUpRefresh(screen, server, 350);
        });
    }

    public void scrollByCommand(ServerPlayer player, int delta, MinecraftServer server) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }
        scrollByCommand(player, screen, delta, server);
    }

    public void scrollByCommand(ServerPlayer player, ScreenInstance screen, int delta, MinecraftServer server) {
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }

        int actualDelta = delta;
        if (actualDelta == 0 || actualDelta == 1) {
            actualDelta = screen.getAdaptiveScrollAmount();
        } else if (actualDelta == -1) {
            actualDelta = -screen.getAdaptiveScrollAmount();
        }

        final int scrollAmount = actualDelta;
        screen.scroll(scrollAmount);
        int screenId = screen.getId();

        screen.updatePointerFromPlayer(player, server);
        final int px = screen.getPointerX();
        final int py = screen.getPointerY();

        getRenderExecutor().submit(() -> {
            BufferedImage image = null;
            try {
                if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                    image = cdpEngine.performScrollForScreen(screenId, px, py, scrollAmount,
                        screen.getPixelWidth(), screen.getPixelHeight(),
                        screen.getQuality(), screen.getFps(), screen.getScale(), screen.getCurrentTarget());
                } else {
                    image = builtinEngine.renderPage(screen.getCurrentTarget(), screen.getPixelWidth(), screen.getPixelHeight(), screen.getScrollY());
                }
            } catch (Exception e) {
                LOGGER.warn("Scroll failed for screen #{}: {}", screenId, e.getMessage());
            }

            final BufferedImage finalImage = image;
            if (finalImage != null) {
                screen.updateDisplayFromAsync(finalImage, server);
                if (player != null) {
                    server.execute(() -> {
                        if (!player.hasDisconnected()) {
                            String key = scrollAmount > 0 ? "serverbrowser.msg.scrolled_down" : "serverbrowser.msg.scrolled_up";
                            player.sendSystemMessage(ServerBrowserI18n.tr(player, key, Math.abs(scrollAmount)));
                        }
                    });
                }
            }
            scheduleFollowUpRefresh(screen, server, 300);
        });
    }

    public void handleBack(ServerPlayer player, MinecraftServer server) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }
        handleBack(player, screen, server);
    }

    public void handleBack(ServerPlayer player, ScreenInstance screen, MinecraftServer server) {
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }

        int screenId = screen.getId();
        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.going_back"));

        getRenderExecutor().submit(() -> {
            BufferedImage image = null;
            try {
                if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                    image = cdpEngine.performBackForScreen(screenId, screen.getPixelWidth(), screen.getPixelHeight());
                    String latestUrl = cdpEngine.getActiveUrl(screenId);
                    if (latestUrl != null && !latestUrl.isEmpty() && !"about:blank".equalsIgnoreCase(latestUrl)) {
                        screen.setCurrentTarget(latestUrl);
                    }
                }
            } catch (Exception e) {
                LOGGER.warn("Back failed for screen #{}: {}", screenId, e.getMessage());
            }

            final BufferedImage finalImage = image;
            if (finalImage != null) {
                screen.updateDisplayFromAsync(finalImage, server, true);
                if (player != null) {
                    server.execute(() -> {
                        if (!player.hasDisconnected()) {
                            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.went_back", screen.getCurrentTarget()));
                        }
                    });
                }
            }
            scheduleFollowUpRefresh(screen, server, 450);
        });
    }

    public void handleForward(ServerPlayer player, MinecraftServer server) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }
        handleForward(player, screen, server);
    }

    public void handleForward(ServerPlayer player, ScreenInstance screen, MinecraftServer server) {
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }

        int screenId = screen.getId();
        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.going_forward"));

        getRenderExecutor().submit(() -> {
            BufferedImage image = null;
            try {
                if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                    image = cdpEngine.performForwardForScreen(screenId, screen.getPixelWidth(), screen.getPixelHeight());
                    String latestUrl = cdpEngine.getActiveUrl(screenId);
                    if (latestUrl != null && !latestUrl.isEmpty() && !"about:blank".equalsIgnoreCase(latestUrl)) {
                        screen.setCurrentTarget(latestUrl);
                    }
                }
            } catch (Exception e) {
                LOGGER.warn("Forward failed for screen #{}: {}", screenId, e.getMessage());
            }

            final BufferedImage finalImage = image;
            if (finalImage != null) {
                screen.updateDisplayFromAsync(finalImage, server, true);
                if (player != null) {
                    server.execute(() -> {
                        if (!player.hasDisconnected()) {
                            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.went_forward", screen.getCurrentTarget()));
                        }
                    });
                }
            }
            scheduleFollowUpRefresh(screen, server, 450);
        });
    }

    public void handleReload(ServerPlayer player, MinecraftServer server) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }
        handleReload(player, screen, server);
    }

    public void handleReload(ServerPlayer player, ScreenInstance screen, MinecraftServer server) {
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }

        int screenId = screen.getId();
        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.reloading"));

        getRenderExecutor().submit(() -> {
            BufferedImage image = null;
            try {
                if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                    image = cdpEngine.performReloadForScreen(screenId, screen.getPixelWidth(), screen.getPixelHeight());
                    String latestUrl = cdpEngine.getActiveUrl(screenId);
                    if (latestUrl != null && !latestUrl.isEmpty() && !"about:blank".equalsIgnoreCase(latestUrl)) {
                        screen.setCurrentTarget(latestUrl);
                    }
                } else {
                    image = builtinEngine.renderPage(screen.getCurrentTarget(), screen.getPixelWidth(), screen.getPixelHeight(), screen.getScrollY());
                }
            } catch (Exception e) {
                LOGGER.warn("Reload failed for screen #{}: {}", screenId, e.getMessage());
            }

            final BufferedImage finalImage = image;
            if (finalImage != null) {
                screen.updateDisplayFromAsync(finalImage, server, true);
                if (player != null) {
                    server.execute(() -> {
                        if (!player.hasDisconnected()) {
                            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.reloaded"));
                        }
                    });
                }
            }
            scheduleFollowUpRefresh(screen, server, 450);
        });
    }

    private void dispatchClick(ServerPlayer player, int clickCount, MinecraftServer server) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }
        dispatchClick(player, screen, clickCount, server);
    }

    private void dispatchClick(ServerPlayer player, ScreenInstance screen, int clickCount, MinecraftServer server) {
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }

        screen.wakePointer();
        screen.updatePointerFromPlayer(player, server);
        int px = screen.getPointerX();
        int py = screen.getPointerY();

        if (px < 0 || py < 0) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.aim_at_screen"));
            return;
        }

        final boolean isDouble = (clickCount >= 2);

        ServerLevel level = player.level();
        float pitch = isDouble ? 1.6f : 1.2f;
        level.playSound(null, player.getX(), player.getY(), player.getZ(),
            SoundEvents.UI_BUTTON_CLICK.value(), SoundSource.PLAYERS, 0.8f, pitch);

        int screenId = screen.getId();
        getRenderExecutor().submit(() -> {
            BufferedImage image = null;
            try {
                if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                    image = cdpEngine.performClickForScreen(screenId, px, py, clickCount,
                        screen.getPixelWidth(), screen.getPixelHeight(),
                        screen.getQuality(), screen.getFps(), screen.getScale(), screen.getCurrentTarget());
                } else {
                    image = fallbackHandleClick(player, screen, px, py, server);
                }
            } catch (Exception e) {
                LOGGER.warn("Click failed for screen #{}, fallback to builtin: {}", screenId, e.getMessage());
                try {
                    image = fallbackHandleClick(player, screen, px, py, server);
                } catch (Exception ignored) {}
            }

            final BufferedImage finalImage = image;
            if (finalImage != null) {
                screen.updateDisplayFromAsync(finalImage, server);
                if (player != null) {
                    server.execute(() -> {
                        if (!player.hasDisconnected()) {
                            String key = isDouble ? "serverbrowser.msg.double_clicked" : "serverbrowser.msg.clicked";
                            player.sendSystemMessage(ServerBrowserI18n.tr(player, key));
                        }
                    });
                }
            }
            scheduleFollowUpRefresh(screen, server, 350);
        });
    }

    private BufferedImage fallbackHandleClick(ServerPlayer player, ScreenInstance screen, int px, int py, MinecraftServer server) throws Exception {
        if (py >= 10 && py <= 55 && px >= 120) {
            screen.setSearchBarSelected(true);
            server.execute(() -> {
                screen.clearTileCache();
                screen.flushDirtyTiles(server);
                if (!player.hasDisconnected()) {
                    player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.search_bar_selected"));
                }
            });
            return null;
        }

        if (px < 100 && py < 50) {
            server.execute(() -> navigateScreen(screen, "https://www.google.com", player, server));
            return null;
        }

        if (py >= 80) {
            int resultIndex = (py - 80) / 75;
            List<BuiltinSearchEngine.SearchResult> results = builtinEngine.getCachedResults(screen.getCurrentTarget());
            if (resultIndex >= 0 && resultIndex < results.size()) {
                BuiltinSearchEngine.SearchResult item = results.get(resultIndex);
                server.execute(() -> navigateScreen(screen, item.url(), player, server));
                return null;
            }
        }

        return builtinEngine.renderPage(screen.getCurrentTarget(), screen.getPixelWidth(), screen.getPixelHeight(), screen.getScrollY());
    }

    public void handleTextInput(ServerPlayer player, String text, MinecraftServer server) {
        handleTextInput(player, text, false, server);
    }

    public void handleTextInput(ServerPlayer player, String text, boolean pressEnter, MinecraftServer server) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }
        handleTextInput(player, screen, text, pressEnter, server);
    }

    public void handleTextInput(ServerPlayer player, ScreenInstance screen, String text, boolean pressEnter, MinecraftServer server) {
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }

        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.typing", screen.getId(), text));

        int screenId = screen.getId();
        getRenderExecutor().submit(() -> {
            BufferedImage image = null;
            try {
                if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                    image = cdpEngine.performTextInputForScreen(screenId, text, pressEnter,
                        screen.getPixelWidth(), screen.getPixelHeight(),
                        screen.getQuality(), screen.getFps(), screen.getScale(), screen.getCurrentTarget());
                } else {
                    server.execute(() -> navigateScreen(screen, text, player, server));
                    return;
                }
            } catch (Exception e) {
                LOGGER.warn("TextInput failed with CDP on screen #{}: {}", screenId, e.getMessage());
                return;
            }

            final BufferedImage finalImage = image;
            if (finalImage != null) {
                screen.updateDisplayFromAsync(finalImage, server);
                if (player != null) {
                    server.execute(() -> {
                        if (!player.hasDisconnected()) {
                            String key = pressEnter ? "serverbrowser.msg.enter_sent" : "serverbrowser.msg.typed";
                            player.sendSystemMessage(ServerBrowserI18n.tr(player, key));
                        }
                    });
                }
            }
            scheduleFollowUpRefresh(screen, server, 350);
        });
    }

    public void handleEnterKey(ServerPlayer player, MinecraftServer server) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }
        handleEnterKey(player, screen, server);
    }

    public void handleEnterKey(ServerPlayer player, ScreenInstance screen, MinecraftServer server) {
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }

        int screenId = screen.getId();
        getRenderExecutor().submit(() -> {
            BufferedImage image = null;
            try {
                if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                    image = cdpEngine.performKeyPressForScreen(screenId, "Enter", 13,
                        screen.getPixelWidth(), screen.getPixelHeight(),
                        screen.getQuality(), screen.getFps(), screen.getScale(), screen.getCurrentTarget());
                }
            } catch (Exception e) {
                LOGGER.warn("EnterKey failed on screen #{}: {}", screenId, e.getMessage());
            }

            final BufferedImage finalImage = image;
            if (finalImage != null) {
                screen.updateDisplayFromAsync(finalImage, server);
                if (player != null) {
                    server.execute(() -> {
                        if (!player.hasDisconnected()) {
                            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.enter_sent"));
                        }
                    });
                }
            }
            scheduleFollowUpRefresh(screen, server, 450);
        });
    }

    public void handleBackspace(ServerPlayer player, int count, MinecraftServer server) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }
        handleBackspace(player, screen, count, server);
    }

    public void handleBackspace(ServerPlayer player, ScreenInstance screen, int count, MinecraftServer server) {
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return;
        }

        int screenId = screen.getId();
        int actualCount = Math.max(1, Math.min(100, count));

        getRenderExecutor().submit(() -> {
            BufferedImage image = null;
            try {
                if (cdpEngine != null && cdpEngine.isAvailable() && !"builtin".equalsIgnoreCase(preferredEngine)) {
                    image = cdpEngine.performBackspaceForScreen(screenId, actualCount,
                        screen.getPixelWidth(), screen.getPixelHeight(),
                        screen.getQuality(), screen.getFps(), screen.getScale(), screen.getCurrentTarget());
                }
            } catch (Exception e) {
                LOGGER.warn("Backspace failed on screen #{}: {}", screenId, e.getMessage());
            }

            final BufferedImage finalImage = image;
            if (finalImage != null) {
                screen.updateDisplayFromAsync(finalImage, server);
                if (player != null) {
                    server.execute(() -> {
                        if (!player.hasDisconnected()) {
                            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.backspace_sent", actualCount));
                        }
                    });
                }
            }
            scheduleFollowUpRefresh(screen, server, 300);
        });
    }

    public void queueSwing(ServerPlayer player) {
        if (player == null) return;
        UUID uuid = player.getUUID();
        if (isRecentRightClick(uuid)) {
            return;
        }
        MinecraftServer server = player.level().getServer();
        if (server != null) {
            pendingSwingTicks.put(uuid, server.getTickCount());
        }
    }

    public void recordRightClick(UUID playerUuid) {
        lastRightClickTimestamps.put(playerUuid, System.currentTimeMillis());
        pendingSwingTicks.remove(playerUuid);
    }

    public boolean isRecentRightClick(UUID playerUuid) {
        Long time = lastRightClickTimestamps.get(playerUuid);
        if (time == null) return false;
        return (System.currentTimeMillis() - time) < 300;
    }

    public boolean handleWandRightClick(ServerPlayer player, ScreenInstance screen) {
        if (player == null || screen == null) return false;

        MinecraftServer server = player.level().getServer();
        UUID uuid = player.getUUID();
        long now = System.currentTimeMillis();
        int currentTick = server != null ? server.getTickCount() : -1;

        // UseEntityCallback と UseItemCallback の同一入力二重発火のみを正確に排除
        // (250ms にすると自然なダブルクリック 150-220ms が潰れるため、同一Tickまたは60ms未満のみ弾く)
        Integer lastTick = lastWandActionTicks.get(uuid);
        Long lastAction = lastWandActionTimestamps.get(uuid);
        if ((currentTick >= 0 && lastTick != null && lastTick == currentTick) ||
            (lastAction != null && (now - lastAction < 60))) {
            return true;
        }
        if (currentTick >= 0) {
            lastWandActionTicks.put(uuid, currentTick);
        }
        lastWandActionTimestamps.put(uuid, now);
        recordRightClick(uuid);

        if (screen.isDragging()) {
            toggleDrag(player, server);
            return true;
        }

        if (player.isShiftKeyDown()) {
            toggleDrag(player, server);
        } else {
            handleClick(player, server);
        }

        return true;
    }

    public boolean handleWandUse(ServerPlayer player, InteractionHand hand) {
        if (hand != InteractionHand.MAIN_HAND) return false;
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) return false;
        return handleWandRightClick(player, screen);
    }

    public boolean handleWandAttack(ServerPlayer player) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) return false;

        MinecraftServer server = player.level().getServer();

        if (screen.isDragging()) {
            toggleDrag(player, server);
            return true;
        }

        int scrollDelta = screen.getAdaptiveScrollAmount();
        if (player.isShiftKeyDown()) {
            scroll(player, scrollDelta, server);
        } else {
            scroll(player, -scrollDelta, server);
        }
        return true;
    }

    public boolean handleFrameInteraction(ServerPlayer player, ItemFrame frame) {
        ScreenInstance screen = getHeldScreen(player);
        if (screen == null) return false;

        if (screen.isFrameOfScreen(frame)) {
            return handleWandRightClick(player, screen);
        }
        return false;
    }

    public void onServerTick(MinecraftServer server) {
        this.currentServer = server;
        tickCounter++;

        // 1. 保留された空振りスイングの安全な遅延実行
        if (!pendingSwingTicks.isEmpty()) {
            int currentTick = server.getTickCount();
            for (Map.Entry<UUID, Integer> entry : pendingSwingTicks.entrySet()) {
                UUID uuid = entry.getKey();
                int queuedTick = entry.getValue();

                if (currentTick > queuedTick) {
                    pendingSwingTicks.remove(uuid);
                    if (!isRecentRightClick(uuid)) {
                        ServerPlayer p = server.getPlayerList().getPlayer(uuid);
                        if (p != null && isHoldingRemoteWand(p)) {
                            handleWandAttack(p);
                        }
                    }
                }
            }
        }

        // 2. 2 tick に1回: リモコン所持プレイヤーのポインター追従
        if (tickCounter % 2 == 0) {
            Set<Integer> activeScreenIds = new HashSet<>();
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                ScreenInstance heldScreen = getHeldScreen(player);
                if (heldScreen != null && heldScreen.getLevel() == player.level()) {
                    heldScreen.updatePointerFromPlayer(player, server);
                    activeScreenIds.add(heldScreen.getId());
                }
            }
            for (ScreenInstance screen : screens.values()) {
                if (!activeScreenIds.contains(screen.getId())) {
                    screen.clearPointer(server);
                }
            }
        }

        // 3. ライブ画面更新チェック
        int refreshIntervalMs = ServerBrowserConfig.get().liveRefreshIntervalMs;
        int refreshTicks = Math.max(1, refreshIntervalMs / 50);
        if (tickCounter % refreshTicks == 0) {
            checkLiveScreenUpdates(server);
        }
    }

    private void checkLiveScreenUpdates(MinecraftServer server) {
        if (cdpEngine == null || !cdpEngine.isAvailable() || "builtin".equalsIgnoreCase(preferredEngine)) {
            return;
        }

        if (screens.isEmpty() || server.getPlayerList().getPlayerCount() == 0) {
            return;
        }

        long now = System.currentTimeMillis();

        for (ScreenInstance screen : screens.values()) {
            int screenId = screen.getId();

            if (cdpEngine.isScreencastActive(screenId)) {
                if (cdpEngine.isReceivingScreencast(screenId) || (now - screen.getLastUpdateTime() < 3000)) {
                    continue;
                }
            }

            if (activeUpdatingScreens.contains(screenId)) {
                continue;
            }

            int checkDist = Math.max(96, Math.max(screen.getWidthTiles(), screen.getHeightTiles()) + 48);
            boolean hasNearbyPlayer = false;
            BlockPos screenPos = screen.getOriginWallPos();
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player.level() == screen.getLevel() && player.blockPosition().closerThan(screenPos, checkDist)) {
                    hasNearbyPlayer = true;
                    break;
                }
            }

            if (!hasNearbyPlayer) continue;

            activeUpdatingScreens.add(screenId);
            getRenderExecutor().submit(() -> {
                try {
                    int w = screen.getPixelWidth();
                    int h = screen.getPixelHeight();
                    BufferedImage latest = cdpEngine.captureScreenshotForScreen(screenId, w, h);

                    if (latest != null && screen.isImageDifferent(latest)) {
                        screen.updateDisplayFromAsync(latest, server);
                    }
                } catch (Exception ignored) {
                } finally {
                    activeUpdatingScreens.remove(screenId);
                }
            });
        }
    }

    public void onPlayerJoin(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();

        if (!screensLoadedForServer && screens.isEmpty() && server != null) {
            loadScreens(server);
        }

        for (ScreenInstance screen : screens.values()) {
            screen.bindExistingFrames(server);
            screen.resendToPlayer(player);
        }

        if (server != null) {
            try {
                getScheduledExecutor().schedule(() -> {
                    server.execute(() -> {
                        if (player.hasDisconnected()) return;
                        for (ScreenInstance screen : screens.values()) {
                            screen.bindExistingFrames(server);
                            screen.resendToPlayer(player);
                        }
                    });
                }, 1000, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {}
        }
    }
}
