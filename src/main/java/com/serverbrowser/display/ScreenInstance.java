package com.serverbrowser.display;

import com.serverbrowser.config.ServerBrowserConfig;
import com.serverbrowser.mixin.ItemFrameAccessor;
import com.serverbrowser.render.MapColorPalette;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ClientboundMapItemDataPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.awt.image.SinglePixelPackedSampleModel;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;

public class ScreenInstance {
    private static final Logger LOGGER = LoggerFactory.getLogger(ScreenInstance.class);

    private final int id;
    private final int widthTiles;
    private final int heightTiles;
    private final int baseMapId;
    private final ServerLevel level;
    private final BlockPos originWallPos;
    private final Direction facing;
    private final Direction rightDir;
    private final Direction downDir;
    private final Set<ItemFrame> frames = ConcurrentHashMap.newKeySet();
    private final Set<BlockPos> placedBlocks = ConcurrentHashMap.newKeySet();

    // タイルごとの前回送信色配列キャッシュ（差分送信によるパケット量削減）
    private final Map<Integer, byte[]> lastTileColors = new ConcurrentHashMap<>();

    // ダブルバッファリング保護ロック（ScreencastスレッドとRenderスレッドの同時書き込み競合を防止）
    private final Object imageLock = new Object();
    private BufferedImage doubleBufferA = null;
    private BufferedImage doubleBufferB = null;
    private boolean useBufferA = true;

    // タイルレンダリング用再利用バッファ
    private static final ThreadLocal<BufferedImage> REUSABLE_TILE_IMAGE =
        ThreadLocal.withInitial(() -> new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB));

    private volatile String currentTarget = "https://www.google.com";
    private volatile int scrollY = 0;
    private volatile BufferedImage baseImage = null;

    // ポインター情報
    private volatile int pointerX = -1;
    private volatile int pointerY = -1;
    private volatile int lastPointerTileX = -1;
    private volatile int lastPointerTileY = -1;
    // 前回カーソルを描画したタイルインデックス集合（マルチタイルでの残像防止・完全消去）
    private final Set<Integer> lastCoveredTiles = ConcurrentHashMap.newKeySet();

    // ポインターのジッター吸収とスマートアイドル（動画オートハイド）管理
    private long lastPointerMoveTime = 0;
    private int lastSentMovePx = -1;
    private int lastSentMovePy = -1;
    private volatile boolean isPointerIdle = false;

    // 入力選択状態
    private volatile boolean isSearchBarSelected = false;
    private volatile String currentInputBuffer = "";

    // ドラッグ状態
    private volatile boolean isDragging = false;
    private volatile boolean forceRefreshNext = false;
    private volatile long lastUpdateTime = System.currentTimeMillis();

    // ディスプレイ個別の描画プロパティ（解像度スケール、FPS、JPEG品質）
    private volatile int fps = 60;
    private volatile int quality = 75;
    private volatile double scale = 1.0;
    private volatile double cursorScale = 1.0;

    // ディスプレイ個別の音声プロパティ（Simple Voice Chat 連携用）
    private volatile int volume = 100;
    private volatile boolean audioMuted = false;
    private volatile float audioDistance = 32.0f;

    // 未送信または画像差分のあるタイルインデックスのセット
    private final Set<Integer> dirtyTileIndices = new ConcurrentSkipListSet<>();

    public ScreenInstance(int id, ServerLevel level, BlockPos originWallPos, Direction facing, int widthTiles, int heightTiles) {
        this(id, level, originWallPos, facing, getDefaultRightDir(facing), getDefaultDownDir(facing), widthTiles, heightTiles, 1000000 + (id * 10000));
    }

    public ScreenInstance(int id, ServerLevel level, BlockPos originWallPos, Direction facing, int widthTiles, int heightTiles, int baseMapId) {
        this(id, level, originWallPos, facing, getDefaultRightDir(facing), getDefaultDownDir(facing), widthTiles, heightTiles, baseMapId);
    }

    public ScreenInstance(int id, ServerLevel level, BlockPos originWallPos, Direction facing, Direction rightDir, Direction downDir, int widthTiles, int heightTiles, int baseMapId) {
        this.id = id;
        this.level = level;
        this.originWallPos = originWallPos;
        this.facing = facing;
        this.rightDir = rightDir != null ? rightDir : getDefaultRightDir(facing);
        this.downDir = downDir != null ? downDir : getDefaultDownDir(facing);
        this.widthTiles = widthTiles;
        this.heightTiles = heightTiles;
        this.baseMapId = baseMapId;

        ServerBrowserConfig config = ServerBrowserConfig.get();
        if (config != null) {
            this.fps = config.defaultFps;
            this.quality = config.defaultQuality;
            this.scale = config.defaultScale;
            this.volume = config.defaultVolume;
            this.audioDistance = Math.min(config.maxAudioDistance,
                Math.max(config.defaultAudioDistance, Math.max(widthTiles, heightTiles) * 2.0f));
        }
    }

    public static Direction getDefaultRightDir(Direction facing) {
        if (facing.getAxis() != Direction.Axis.Y) {
            return facing.getCounterClockWise();
        }
        return Direction.EAST;
    }

    public static Direction getDefaultDownDir(Direction facing) {
        if (facing.getAxis() != Direction.Axis.Y) {
            return Direction.DOWN;
        }
        return Direction.SOUTH;
    }

    /**
     * 床（UP）または天井（DOWN）の場合、rightDir と downDir に合わせて額縁の回転角(0..3)を取得
     */
    public int getFrameRotation() {
        if (facing.getAxis() != Direction.Axis.Y) {
            return 0;
        }
        if (facing == Direction.DOWN) {
            return switch (downDir) {
                case NORTH -> 0;
                case EAST  -> 3;
                case SOUTH -> 2;
                case WEST  -> 1;
                default    -> 0;
            };
        } else {
            return switch (downDir) {
                case SOUTH -> 0;
                case WEST  -> 1;
                case NORTH -> 2;
                case EAST  -> 3;
                default    -> 0;
            };
        }
    }

    public int getViewDistance() {
        return Math.max(96, Math.max(widthTiles, heightTiles) + 32);
    }

    public int getId() { return id; }
    public int getWidthTiles() { return widthTiles; }
    public int getHeightTiles() { return heightTiles; }
    public int getPixelWidth() { return widthTiles * 128; }
    public int getPixelHeight() { return heightTiles * 128; }
    public int getBaseMapId() { return baseMapId; }
    public String getCurrentTarget() { return currentTarget; }
    public void setCurrentTarget(String target) { this.currentTarget = target; }
    public int getScrollY() { return scrollY; }
    public void setScrollY(int scrollY) { this.scrollY = Math.max(0, scrollY); }
    public void scroll(int delta) { this.scrollY = Math.max(0, this.scrollY + delta); }

    public int getPointerX() { return pointerX; }
    public int getPointerY() { return pointerY; }

    public Direction getFacing() { return facing; }
    public Direction getRightDir() { return rightDir; }
    public Direction getDownDir() { return downDir; }
    public ServerLevel getLevel() { return level; }
    public BlockPos getOriginWallPos() { return originWallPos; }
    public boolean isSearchBarSelected() { return isSearchBarSelected; }
    public void setSearchBarSelected(boolean selected) { this.isSearchBarSelected = selected; }
    public String getInputBuffer() { return currentInputBuffer; }
    public void setInputBuffer(String buffer) { this.currentInputBuffer = buffer; }
    public boolean isDragging() { return isDragging; }
    public void setDragging(boolean dragging) { this.isDragging = dragging; }
    public boolean isPointerIdle() { return isPointerIdle; }
    public void wakePointer() {
        this.isPointerIdle = false;
        this.lastPointerMoveTime = System.currentTimeMillis();
    }

    public int getFps() { return fps; }
    public void setFps(int fps) { this.fps = fps; }
    public int getQuality() { return quality; }
    public void setQuality(int quality) { this.quality = quality; }
    public double getScale() { return scale; }
    public void setScale(double scale) { this.scale = scale; }
    public double getCursorScale() { return cursorScale; }
    public void setCursorScale(double cursorScale) {
        this.cursorScale = Math.max(0.01, Math.min(100.0, cursorScale));
    }

    public int getVolume() { return volume; }
    public void setVolume(int volume) { this.volume = Math.max(0, Math.min(200, volume)); }
    public boolean isAudioMuted() { return audioMuted; }
    public void setAudioMuted(boolean audioMuted) { this.audioMuted = audioMuted; }
    public float getAudioDistance() { return audioDistance; }
    public void setAudioDistance(float audioDistance) { this.audioDistance = Math.max(1.0f, audioDistance); }

    /**
     * ディスプレイ前面中央のワールド座標を算出（3D 空間オーディオの発信源座標）。
     */
    public Vec3 getCenterPosition() {
        Vec3 originCenter = Vec3.atCenterOf(originWallPos);
        Vec3 rightVec = rightDir.getUnitVec3();
        Vec3 downVec = downDir.getUnitVec3();
        Vec3 normalVec = facing.getUnitVec3();
        return originCenter
            .add(rightVec.scale((widthTiles - 1) * 0.5))
            .add(downVec.scale((heightTiles - 1) * 0.5))
            .add(normalVec.scale(0.5));
    }

    public double getEffectiveCursorScale() {
        double safeScale = Math.max(0.001, this.scale);
        double effective = this.cursorScale / safeScale;
        return Math.max(0.05, Math.min(50.0, effective));
    }

    public Set<Integer> getTilesCoveredByCursor(int px, int py) {
        Set<Integer> tiles = new HashSet<>();
        if (px < 0 || py < 0) return tiles;

        double s = getEffectiveCursorScale();
        int curW = (int) Math.ceil(13.0 * s) + 6;
        int curH = (int) Math.ceil(20.0 * s) + 6;

        int minTx = Math.max(0, px / 128);
        int maxTx = Math.min(widthTiles - 1, (px + curW) / 128);
        int minTy = Math.max(0, py / 128);
        int maxTy = Math.min(heightTiles - 1, (py + curH) / 128);

        for (int ty = minTy; ty <= maxTy; ty++) {
            for (int tx = minTx; tx <= maxTx; tx++) {
                tiles.add(ty * widthTiles + tx);
            }
        }
        return tiles;
    }

    private boolean tileOverlapsCursor(int tx, int ty, int px, int py, double s) {
        if (px < 0 || py < 0) return false;
        int curW = (int) Math.ceil(13.0 * s) + 6;
        int curH = (int) Math.ceil(20.0 * s) + 6;

        int tileLeft = tx * 128;
        int tileTop = ty * 128;
        int tileRight = tileLeft + 128;
        int tileBottom = tileTop + 128;

        return (px < tileRight && (px + curW) > tileLeft &&
                py < tileBottom && (py + curH) > tileTop);
    }

    public int getRenderWidth() { return Math.max(16, Math.min(16384, (int) Math.round(getPixelWidth() * scale))); }
    public int getRenderHeight() { return Math.max(16, Math.min(16384, (int) Math.round(getPixelHeight() * scale))); }

    public int getAdaptiveScrollAmount() {
        int renderH = getRenderHeight();
        int amount = (int) Math.round(renderH * 0.12);
        return Math.max(16, Math.min(120, amount));
    }

    public void buildScreen() {
        int rotation = getFrameRotation();

        for (int y = 0; y < heightTiles; y++) {
            for (int x = 0; x < widthTiles; x++) {
                BlockPos wallPos = originWallPos.relative(rightDir, x).relative(downDir, y);

                // 壁ブロック（黒コンクリート）を設置 (26.3: Blocks.CONCRETE.black())
                level.setBlock(wallPos, Blocks.CONCRETE.black().defaultBlockState(), 3);
                placedBlocks.add(wallPos);

                BlockPos framePos = wallPos.relative(facing);
                if (!level.getBlockState(framePos).isAir()) {
                    level.setBlock(framePos, Blocks.AIR.defaultBlockState(), 3);
                }

                ItemFrame frame = new ItemFrame(level, framePos, facing);
                int mapIdNum = baseMapId + (y * widthTiles + x);
                MapId mapId = new MapId(mapIdNum);

                ItemStack mapStack = new ItemStack(Items.FILLED_MAP);
                mapStack.set(DataComponents.MAP_ID, mapId);

                frame.setItem(mapStack, false);
                frame.setRotation(rotation);
                frame.setInvisible(true);
                frame.setPermanentlyInvulnerable(true);

                // 剥がれ防止 (Fixed: 1b & dropChance: 0.0f) - Accessor Mixin 経由で安全かつゼロオーバーヘッド設定
                setFrameFixedAndUndroppable(frame);

                level.addFreshEntity(frame);
                frames.add(frame);
            }
        }
    }

    public void sendInitialBlankScreen(MinecraftServer server) {
        if (server == null) return;
        byte blackColor = MapColorPalette.getNearestColor(0, 0, 0);
        byte[] blankBytes = new byte[128 * 128];
        Arrays.fill(blankBytes, blackColor);

        lastTileColors.clear();
        dirtyTileIndices.clear();
        for (int i = 0; i < widthTiles * heightTiles; i++) {
            lastTileColors.put(i, blankBytes.clone());
        }

        int viewDist = getViewDistance();
        for (int y = 0; y < heightTiles; y++) {
            for (int x = 0; x < widthTiles; x++) {
                int tileIndex = y * widthTiles + x;
                int mapIdNum = baseMapId + tileIndex;
                MapId mapId = new MapId(mapIdNum);
                MapItemSavedData.MapPatch patch = new MapItemSavedData.MapPatch(0, 0, 128, 128, blankBytes);
                ClientboundMapItemDataPacket packet = new ClientboundMapItemDataPacket(
                    mapId,
                    (byte) 3,
                    false,
                    Optional.empty(),
                    Optional.of(patch)
                );

                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    if (player.level() == this.level && player.blockPosition().closerThan(this.originWallPos, viewDist)) {
                        player.connection.send(packet);
                    }
                }
            }
        }
    }

    public AABB getScreenBoundingBox() {
        BlockPos corner1 = originWallPos.relative(facing);
        BlockPos corner2 = originWallPos.relative(rightDir, widthTiles - 1).relative(downDir, heightTiles - 1).relative(facing);
        return new AABB(corner1).minmax(new AABB(corner2)).inflate(2.0);
    }

    /**
     * プレイヤー参加時に呼び出され、ワールドセーブデータからロードされた正規の額縁を安全に再バインド。
     * 未ロードチャンクのタイルには手を触れず、二重召喚や額縁ドロップを完全防止する。
     */
    public void bindExistingFrames(MinecraftServer server) {
        if (!level.isLoaded(originWallPos)) {
            return;
        }

        AABB box = getScreenBoundingBox();
        int rotation = getFrameRotation();

        List<ItemFrame> existingFrames = level.getEntitiesOfClass(ItemFrame.class, box);

        frames.clear();
        for (int y = 0; y < heightTiles; y++) {
            for (int x = 0; x < widthTiles; x++) {
                BlockPos wallPos = originWallPos.relative(rightDir, x).relative(downDir, y);
                BlockPos framePos = wallPos.relative(facing);

                if (!level.isLoaded(framePos)) {
                    continue;
                }

                int mapIdNum = baseMapId + (y * widthTiles + x);
                MapId mapId = new MapId(mapIdNum);
                ItemStack mapStack = new ItemStack(Items.FILLED_MAP);
                mapStack.set(DataComponents.MAP_ID, mapId);

                ItemFrame chosen = null;
                for (ItemFrame ef : existingFrames) {
                    if (ef.getDirection() == facing && ef.blockPosition().equals(framePos)) {
                        if (chosen == null) {
                            chosen = ef;
                        } else {
                            ef.setItem(ItemStack.EMPTY, false);
                            ef.discard();
                        }
                    }
                }

                if (chosen == null) {
                    chosen = new ItemFrame(level, framePos, facing);
                    chosen.setItem(mapStack, false);
                    chosen.setRotation(rotation);
                    chosen.setInvisible(true);
                    chosen.setPermanentlyInvulnerable(true);
                    setFrameFixedAndUndroppable(chosen);
                    level.addFreshEntity(chosen);
                } else {
                    chosen.setItem(mapStack, false);
                    chosen.setRotation(rotation);
                    chosen.setInvisible(true);
                    chosen.setPermanentlyInvulnerable(true);
                    setFrameFixedAndUndroppable(chosen);
                }

                frames.add(chosen);
            }
        }

        List<ItemEntity> items = level.getEntitiesOfClass(ItemEntity.class, box);
        for (ItemEntity item : items) {
            ItemStack stack = item.getItem();
            if (stack.is(Items.ITEM_FRAME) || stack.is(Items.GLOW_ITEM_FRAME) || stack.is(Items.FILLED_MAP) || stack.is(Items.MAP)) {
                item.discard();
            }
        }
    }

    /**
     * ワールド再開時の初期登録
     */
    public void rebindOrRebuildScreen() {
        placedBlocks.clear();
        lastTileColors.clear();

        for (int y = 0; y < heightTiles; y++) {
            for (int x = 0; x < widthTiles; x++) {
                BlockPos wallPos = originWallPos.relative(rightDir, x).relative(downDir, y);
                placedBlocks.add(wallPos);

                if (level.isLoaded(wallPos) && !level.getBlockState(wallPos).is(Blocks.CONCRETE.black())) {
                    level.setBlock(wallPos, Blocks.CONCRETE.black().defaultBlockState(), 2);
                }
            }
        }
    }

    private void setFrameFixedAndUndroppable(ItemFrame frame) {
        ItemFrameAccessor accessor = (ItemFrameAccessor) frame;
        accessor.serverbrowser$setFixed(true);
        accessor.serverbrowser$setDropChance(0.0f);
    }

    public void destroyScreen() {
        AABB box = getScreenBoundingBox();

        for (ItemFrame frame : frames) {
            if (frame != null && !frame.isRemoved()) {
                frame.setItem(ItemStack.EMPTY, false);
                frame.discard();
            }
        }
        frames.clear();

        List<ItemFrame> existingFrames = level.getEntitiesOfClass(ItemFrame.class, box);
        for (ItemFrame ef : existingFrames) {
            if (ef.getDirection() == facing) {
                ef.setItem(ItemStack.EMPTY, false);
                ef.discard();
            }
        }

        for (BlockPos pos : placedBlocks) {
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
        }
        placedBlocks.clear();

        List<ItemEntity> items = level.getEntitiesOfClass(ItemEntity.class, box);
        for (ItemEntity item : items) {
            ItemStack stack = item.getItem();
            if (stack.is(Items.ITEM_FRAME) || stack.is(Items.GLOW_ITEM_FRAME) || stack.is(Items.FILLED_MAP) || stack.is(Items.MAP)) {
                item.discard();
            }
        }

        lastTileColors.clear();
        dirtyTileIndices.clear();
        synchronized (imageLock) {
            baseImage = null;
            doubleBufferA = null;
            doubleBufferB = null;
        }
    }

    /**
     * 画像を画面全体のタイル解像度 (widthTiles*128 x heightTiles*128) にフィット・中央配置。
     * 呼び出し元で imageLock を保持している前提。
     */
    private BufferedImage normalizeImageLocked(BufferedImage src) {
        if (src == null) return null;
        int targetW = getPixelWidth();
        int targetH = getPixelHeight();
        if (src.getWidth() == targetW && src.getHeight() == targetH && src.getType() == BufferedImage.TYPE_INT_RGB) {
            return src;
        }

        BufferedImage targetBuffer = useBufferA ? doubleBufferA : doubleBufferB;
        if (targetBuffer == null || targetBuffer.getWidth() != targetW || targetBuffer.getHeight() != targetH) {
            targetBuffer = new BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB);
            if (useBufferA) doubleBufferA = targetBuffer; else doubleBufferB = targetBuffer;
        }
        useBufferA = !useBufferA;

        Graphics2D g2 = targetBuffer.createGraphics();
        if (scale < 1.0) {
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        } else {
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        }
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_SPEED);

        double srcAspect = (double) src.getWidth() / Math.max(1, src.getHeight());
        double targetAspect = (double) targetW / Math.max(1, targetH);

        int drawW = targetW;
        int drawH = targetH;
        int drawX = 0;
        int drawY = 0;

        if (Math.abs(srcAspect - targetAspect) > 0.01) {
            g2.setColor(Color.BLACK);
            g2.fillRect(0, 0, targetW, targetH);

            if (srcAspect > targetAspect) {
                drawH = Math.max(1, (int) Math.round(targetW / srcAspect));
                drawY = (targetH - drawH) / 2;
            } else {
                drawW = Math.max(1, (int) Math.round(targetH * srcAspect));
                drawX = (targetW - drawW) / 2;
            }
        }

        g2.drawImage(src, drawX, drawY, drawW, drawH, null);
        g2.dispose();
        return targetBuffer;
    }

    public void updateDisplay(BufferedImage fullImage, MinecraftServer server) {
        updateDisplayFromAsync(fullImage, server, false);
    }

    public void updateDisplay(BufferedImage fullImage, MinecraftServer server, boolean forceRefresh) {
        updateDisplayFromAsync(fullImage, server, forceRefresh);
    }

    public void updateDisplayFromAsync(BufferedImage fullImage, MinecraftServer server) {
        updateDisplayFromAsync(fullImage, server, false);
    }

    public void updateDisplayFromAsync(BufferedImage fullImage, MinecraftServer server, boolean forceRefresh) {
        if (fullImage == null || server == null) return;

        int checkDist = getViewDistance();
        boolean hasNearbyPlayer = false;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.level() == this.level && player.blockPosition().closerThan(this.originWallPos, checkDist)) {
                hasNearbyPlayer = true;
                break;
            }
        }
        if (!hasNearbyPlayer && this.baseImage != null) return;

        if (forceRefresh) {
            this.forceRefreshNext = true;
        }

        synchronized (imageLock) {
            BufferedImage normalizedImage = normalizeImageLocked(fullImage);
            BufferedImage oldImage = this.baseImage;
            this.baseImage = normalizedImage;
            this.lastUpdateTime = System.currentTimeMillis();

            final int totalTiles = widthTiles * heightTiles;
            for (int i = 0; i < totalTiles; i++) {
                int tx = i % widthTiles;
                int ty = i / widthTiles;
                if (forceRefresh || oldImage == null || oldImage == normalizedImage || !lastTileColors.containsKey(i) || isTileDirty(oldImage, normalizedImage, tx, ty)) {
                    dirtyTileIndices.add(i);
                }
            }
        }

        if (hasNearbyPlayer) {
            flushDirtyTiles(server);
        }
    }

    public void flushDirtyTiles(MinecraftServer server) {
        BufferedImage snapshot = this.baseImage;
        if (server == null || snapshot == null) return;

        int checkDist = getViewDistance();
        boolean hasNearbyPlayer = false;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.level() == this.level && player.blockPosition().closerThan(this.originWallPos, checkDist)) {
                hasNearbyPlayer = true;
                break;
            }
        }
        if (!hasNearbyPlayer) return;

        List<ClientboundMapItemDataPacket> packetsToSend = new ArrayList<>();

        int px = this.pointerX;
        int py = this.pointerY;
        Set<Integer> covered = (!isPointerIdle && px >= 0 && py >= 0)
            ? getTilesCoveredByCursor(px, py)
            : Collections.emptySet();

        for (int ptrIdx : covered) {
            int tx = ptrIdx % widthTiles;
            int ty = ptrIdx / widthTiles;
            ClientboundMapItemDataPacket ptrPacket = generateTilePacket(snapshot, tx, ty, true);
            if (ptrPacket != null) {
                packetsToSend.add(ptrPacket);
            }
            dirtyTileIndices.remove(ptrIdx);
        }

        Iterator<Integer> it = dirtyTileIndices.iterator();
        while (it.hasNext()) {
            int currentTile = it.next();
            it.remove();

            if (covered.contains(currentTile)) continue;

            int tx = currentTile % widthTiles;
            int ty = currentTile / widthTiles;

            ClientboundMapItemDataPacket packet = generateTilePacket(snapshot, tx, ty, false);
            if (packet != null) {
                packetsToSend.add(packet);
            }
        }

        if (!packetsToSend.isEmpty()) {
            server.execute(() -> {
                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    if (player.level() == this.level && player.blockPosition().closerThan(this.originWallPos, checkDist)) {
                        for (ClientboundMapItemDataPacket packet : packetsToSend) {
                            player.connection.send(packet);
                        }
                    }
                }
            });
        }

        this.forceRefreshNext = false;
    }

    public long getLastUpdateTime() {
        return lastUpdateTime;
    }

    private boolean isTileDirty(BufferedImage oldImg, BufferedImage newImg, int tx, int ty) {
        int sx = tx * 128;
        int sy = ty * 128;
        int w = Math.min(128, Math.min(oldImg.getWidth() - sx, newImg.getWidth() - sx));
        int h = Math.min(128, Math.min(oldImg.getHeight() - sy, newImg.getHeight() - sy));
        if (w <= 0 || h <= 0) return true;

        if (isDirectIntBuffer(oldImg) && isDirectIntBuffer(newImg)) {
            int[] oldData = ((DataBufferInt) oldImg.getRaster().getDataBuffer()).getData();
            int[] newData = ((DataBufferInt) newImg.getRaster().getDataBuffer()).getData();
            int oldScan = ((SinglePixelPackedSampleModel) oldImg.getRaster().getSampleModel()).getScanlineStride();
            int newScan = ((SinglePixelPackedSampleModel) newImg.getRaster().getSampleModel()).getScanlineStride();
            for (int y = 0; y < h; y += 2) {
                int oldRow = (sy + y) * oldScan + sx;
                int newRow = (sy + y) * newScan + sx;
                for (int x = 0; x < w; x += 2) {
                    if (oldData[oldRow + x] != newData[newRow + x]) {
                        return true;
                    }
                }
            }
            return false;
        }

        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                if (oldImg.getRGB(sx + x, sy + y) != newImg.getRGB(sx + x, sy + y)) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean isImageDifferent(BufferedImage newImg) {
        BufferedImage current = this.baseImage;
        if (current == null || newImg == null) return true;
        if (current.getWidth() != newImg.getWidth() || current.getHeight() != newImg.getHeight()) return true;

        int w = newImg.getWidth();
        int h = newImg.getHeight();

        if (isDirectIntBuffer(current) && isDirectIntBuffer(newImg)) {
            int[] baseData = ((DataBufferInt) current.getRaster().getDataBuffer()).getData();
            int[] newData = ((DataBufferInt) newImg.getRaster().getDataBuffer()).getData();
            int baseScan = ((SinglePixelPackedSampleModel) current.getRaster().getSampleModel()).getScanlineStride();
            int newScan = ((SinglePixelPackedSampleModel) newImg.getRaster().getSampleModel()).getScanlineStride();
            for (int y = 0; y < h; y += 4) {
                int baseRow = y * baseScan;
                int newRow = y * newScan;
                for (int x = 0; x < w; x += 4) {
                    if (baseData[baseRow + x] != newData[newRow + x]) {
                        return true;
                    }
                }
            }
            return false;
        }

        for (int y = 0; y < h; y += 4) {
            for (int x = 0; x < w; x += 4) {
                if (current.getRGB(x, y) != newImg.getRGB(x, y)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isDirectIntBuffer(BufferedImage img) {
        if (img.getType() != BufferedImage.TYPE_INT_RGB && img.getType() != BufferedImage.TYPE_INT_ARGB) {
            return false;
        }
        var raster = img.getRaster();
        return raster.getDataBuffer() instanceof DataBufferInt db
            && db.getOffset() == 0
            && raster.getSampleModel() instanceof SinglePixelPackedSampleModel
            && raster.getSampleModelTranslateX() == 0
            && raster.getSampleModelTranslateY() == 0;
    }

    /**
     * 視線 Raycast によるポインター位置の計算
     */
    public boolean updatePointerFromPlayer(ServerPlayer player, MinecraftServer server) {
        if (player == null || player.level() != this.level) {
            return false;
        }

        Vec3 eyePos = player.getEyePosition();
        Vec3 viewVec = player.getViewVector(1.0f);

        double surfaceOffset = 0.0625;
        Vec3 normal = facing.getUnitVec3();
        Vec3 originTopLeft = Vec3.atLowerCornerOf(originWallPos)
            .add(0.5, 0.5, 0.5)
            .add(normal.scale(0.5 + surfaceOffset));

        double denom = viewVec.dot(normal);
        if (Math.abs(denom) < 1e-5) {
            clearPointer(server);
            return false;
        }

        double t = originTopLeft.subtract(eyePos).dot(normal) / denom;
        double maxDist = ServerBrowserConfig.get().maxInteractionDistance;
        if (maxDist <= 0) maxDist = 48.0;
        if (t <= 0 || t > maxDist) {
            clearPointer(server);
            return false;
        }

        Vec3 hitPos = eyePos.add(viewVec.scale(t));

        Vec3 diff = hitPos.subtract(originTopLeft);
        Vec3 rightVec = rightDir.getUnitVec3();
        Vec3 downVec = downDir.getUnitVec3();

        double u = diff.dot(rightVec) + 0.5;
        double v = diff.dot(downVec) + 0.5;

        if (u >= 0 && u <= widthTiles && v >= 0 && v <= heightTiles) {
            int newPx = (int) (u * 128);
            int newPy = (int) (v * 128);

            newPx = Math.max(0, Math.min(getPixelWidth() - 1, newPx));
            newPy = Math.max(0, Math.min(getPixelHeight() - 1, newPy));

            long now = System.currentTimeMillis();

            if (isDragging) {
                isPointerIdle = false;
                lastPointerMoveTime = now;
                lastSentMovePx = newPx;
                lastSentMovePy = newPy;
                if (newPx != this.pointerX || newPy != this.pointerY) {
                    updatePointerPosition(newPx, newPy, server);
                }
                return true;
            }

            int dx = Math.abs(newPx - lastSentMovePx);
            int dy = Math.abs(newPy - lastSentMovePy);

            if (dx > 3 || dy > 3 || lastSentMovePx < 0 || lastSentMovePy < 0) {
                lastPointerMoveTime = now;
                lastSentMovePx = newPx;
                lastSentMovePy = newPy;

                boolean wasIdle = isPointerIdle;
                if (isPointerIdle) {
                    isPointerIdle = false;
                }

                if (wasIdle || newPx != this.pointerX || newPy != this.pointerY) {
                    updatePointerPosition(newPx, newPy, server);
                }
            } else {
                if (!isPointerIdle && lastPointerMoveTime > 0 && (now - lastPointerMoveTime >= 1500)) {
                    isPointerIdle = true;
                    DisplayManager.getInstance().dispatchMouseMove(this.id, -100, -100);
                    if (baseImage != null) {
                        for (int tileIdx : lastCoveredTiles) {
                            int tx = tileIdx % widthTiles;
                            int ty = tileIdx / widthTiles;
                            if (tx >= 0 && tx < widthTiles && ty >= 0 && ty < heightTiles) {
                                sendTile(tx, ty, server, false);
                            }
                        }
                    }
                }
            }

            return true;
        } else {
            clearPointer(server);
            return false;
        }
    }

    private void updatePointerPosition(int newPx, int newPy, MinecraftServer server) {
        this.pointerX = newPx;
        this.pointerY = newPy;
        this.lastPointerTileX = newPx / 128;
        this.lastPointerTileY = newPy / 128;

        if (isDragging) {
            DisplayManager.getInstance().dispatchMouseDrag(this.id, newPx, newPy);
        } else {
            DisplayManager.getInstance().dispatchMouseMove(this.id, newPx, newPy);
        }

        if (baseImage == null) return;

        Set<Integer> newCovered = getTilesCoveredByCursor(newPx, newPy);

        for (int oldIdx : lastCoveredTiles) {
            if (!newCovered.contains(oldIdx)) {
                int tx = oldIdx % widthTiles;
                int ty = oldIdx / widthTiles;
                if (tx >= 0 && tx < widthTiles && ty >= 0 && ty < heightTiles) {
                    sendTile(tx, ty, server, false);
                }
            }
        }

        for (int newIdx : newCovered) {
            int tx = newIdx % widthTiles;
            int ty = newIdx / widthTiles;
            if (tx >= 0 && tx < widthTiles && ty >= 0 && ty < heightTiles) {
                sendTile(tx, ty, server, !isPointerIdle);
            }
        }

        lastCoveredTiles.clear();
        lastCoveredTiles.addAll(newCovered);
    }

    public void refreshPointerTile(MinecraftServer server) {
        wakePointer();
        int px = this.pointerX;
        int py = this.pointerY;
        if (px >= 0 && py >= 0) {
            Set<Integer> covered = getTilesCoveredByCursor(px, py);
            Set<Integer> toRefresh = new HashSet<>(lastCoveredTiles);
            toRefresh.addAll(covered);
            for (int tileIdx : toRefresh) {
                lastTileColors.remove(tileIdx);
                int tx = tileIdx % widthTiles;
                int ty = tileIdx / widthTiles;
                if (tx >= 0 && tx < widthTiles && ty >= 0 && ty < heightTiles) {
                    sendTile(tx, ty, server, covered.contains(tileIdx));
                }
            }
            lastCoveredTiles.clear();
            lastCoveredTiles.addAll(covered);
        }
    }

    public void clearTileCache() {
        this.lastTileColors.clear();
        this.lastCoveredTiles.clear();
        this.dirtyTileIndices.clear();
        for (int i = 0; i < widthTiles * heightTiles; i++) {
            this.dirtyTileIndices.add(i);
        }
        this.forceRefreshNext = true;
    }

    public void forceRefresh() {
        this.forceRefreshNext = true;
    }

    public void clearPointer(MinecraftServer server) {
        if (pointerX != -1 || pointerY != -1 || isPointerIdle || !lastCoveredTiles.isEmpty()) {
            if (isDragging) {
                this.isDragging = false;
                DisplayManager.getInstance().dispatchMouseRelease(this.id, pointerX, pointerY);
            }

            this.pointerX = -1;
            this.pointerY = -1;
            this.lastPointerTileX = -1;
            this.lastPointerTileY = -1;
            this.lastSentMovePx = -1;
            this.lastSentMovePy = -1;
            this.lastPointerMoveTime = 0;
            this.isPointerIdle = false;

            DisplayManager.getInstance().dispatchMouseMove(this.id, -100, -100);

            if (baseImage != null) {
                for (int oldIdx : lastCoveredTiles) {
                    int tx = oldIdx % widthTiles;
                    int ty = oldIdx / widthTiles;
                    if (tx >= 0 && tx < widthTiles && ty >= 0 && ty < heightTiles) {
                        sendTile(tx, ty, server, false);
                    }
                }
            }
            lastCoveredTiles.clear();
        }
    }

    private void sendTile(int tx, int ty, MinecraftServer server, boolean drawPointer) {
        BufferedImage snapshot = this.baseImage;
        if (snapshot == null || server == null) return;
        ClientboundMapItemDataPacket packet = generateTilePacket(snapshot, tx, ty, drawPointer);
        if (packet != null) {
            int checkDist = getViewDistance();
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player.level() == this.level && player.blockPosition().closerThan(this.originWallPos, checkDist)) {
                    player.connection.send(packet);
                }
            }
        }
    }

    private ClientboundMapItemDataPacket generateTilePacket(BufferedImage img, int tx, int ty, boolean drawPointer) {
        if (img == null) return null;

        int sx = tx * 128;
        int sy = ty * 128;

        BufferedImage tileImage = REUSABLE_TILE_IMAGE.get();
        Graphics2D g = tileImage.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        int subW = Math.min(128, Math.max(0, img.getWidth() - sx));
        int subH = Math.min(128, Math.max(0, img.getHeight() - sy));

        if (subW < 128 || subH < 128) {
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, 128, 128);
        }

        if (subW > 0 && subH > 0) {
            g.drawImage(img, 0, 0, subW, subH, sx, sy, sx + subW, sy + subH, null);
        }

        if (isSearchBarSelected) {
            int searchBoxGlobalY = 16;
            int searchBoxGlobalH = 34;
            int boxTileTop = searchBoxGlobalY - sy;
            if (boxTileTop + searchBoxGlobalH > 0 && boxTileTop < 128) {
                g.setColor(new Color(66, 133, 244, 180));
                g.drawRoundRect(2, Math.max(2, boxTileTop), 124, Math.min(searchBoxGlobalH, 124), 8, 8);
            }
        }

        int px = this.pointerX;
        int py = this.pointerY;
        if (drawPointer && px >= 0 && py >= 0) {
            double effectiveScale = getEffectiveCursorScale();
            if (tileOverlapsCursor(tx, ty, px, py, effectiveScale)) {
                int localPx = px - sx;
                int localPy = py - sy;
                drawMouseCursor(g, localPx, localPy, effectiveScale);
            }
        }

        g.dispose();

        byte[] colors = MapColorPalette.convertImageToMapBytes(tileImage);
        int tileIndex = ty * widthTiles + tx;
        int mapIdNum = baseMapId + tileIndex;

        byte[] prevColors = lastTileColors.get(tileIndex);
        if (!forceRefreshNext && prevColors != null && Arrays.equals(prevColors, colors)) {
            return null;
        }
        lastTileColors.put(tileIndex, colors.clone());

        MapId mapId = new MapId(mapIdNum);
        MapItemSavedData.MapPatch patch = new MapItemSavedData.MapPatch(0, 0, 128, 128, colors);
        return new ClientboundMapItemDataPacket(
            mapId,
            (byte) 3,
            false,
            Optional.empty(),
            Optional.of(patch)
        );
    }

    private static final double[] ARROW_X = { 0.0, 0.0, 4.0, 7.0, 10.0, 7.0, 12.0 };
    private static final double[] ARROW_Y = { 0.0, 16.0, 12.0, 19.0, 18.0, 11.0, 11.0 };

    private void drawMouseCursor(Graphics2D g, int x, int y, double effectiveScale) {
        Object oldAntialias = g.getRenderingHint(RenderingHints.KEY_ANTIALIASING);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        double s = Math.max(0.1, effectiveScale);

        Path2D.Double path = new Path2D.Double();
        path.moveTo(x + ARROW_X[0] * s, y + ARROW_Y[0] * s);
        for (int i = 1; i < ARROW_X.length; i++) {
            path.lineTo(x + ARROW_X[i] * s, y + ARROW_Y[i] * s);
        }
        path.closePath();

        float strokeWidth = (float) Math.max(2.0, Math.min(8.0, 2.0 * Math.sqrt(s)));
        g.setColor(Color.BLACK);
        g.setStroke(new BasicStroke(strokeWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(path);

        g.setColor(isDragging ? new Color(255, 215, 0) : Color.WHITE);
        g.fill(path);

        if (oldAntialias != null) {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, oldAntialias);
        }
    }

    public void resendToPlayer(ServerPlayer player) {
        BufferedImage snapshot = this.baseImage;
        if (snapshot == null && lastTileColors.isEmpty()) return;

        for (int ty = 0; ty < heightTiles; ty++) {
            for (int tx = 0; tx < widthTiles; tx++) {
                int tileIndex = ty * widthTiles + tx;
                byte[] colors = lastTileColors.get(tileIndex);

                if (colors == null) {
                    if (snapshot == null) continue;
                    int sx = tx * 128;
                    int sy = ty * 128;
                    BufferedImage tileImage = REUSABLE_TILE_IMAGE.get();
                    Graphics2D g = tileImage.createGraphics();
                    int subW = Math.min(128, Math.max(0, snapshot.getWidth() - sx));
                    int subH = Math.min(128, Math.max(0, snapshot.getHeight() - sy));
                    if (subW < 128 || subH < 128) {
                        g.setColor(Color.BLACK);
                        g.fillRect(0, 0, 128, 128);
                    }
                    if (subW > 0 && subH > 0) {
                        g.drawImage(snapshot, 0, 0, subW, subH, sx, sy, sx + subW, sy + subH, null);
                    }
                    g.dispose();
                    colors = MapColorPalette.convertImageToMapBytes(tileImage);
                    lastTileColors.put(tileIndex, colors.clone());
                }

                int mapIdNum = baseMapId + tileIndex;
                MapId mapId = new MapId(mapIdNum);

                MapItemSavedData.MapPatch patch = new MapItemSavedData.MapPatch(0, 0, 128, 128, colors);
                ClientboundMapItemDataPacket packet = new ClientboundMapItemDataPacket(
                    mapId,
                    (byte) 3,
                    false,
                    Optional.empty(),
                    Optional.of(patch)
                );
                player.connection.send(packet);
            }
        }
    }

    public boolean isFrameOfScreen(ItemFrame frame) {
        if (frame == null) return false;
        if (frames.contains(frame)) return true;
        if (!frame.level().equals(level) || frame.getDirection() != facing) return false;

        for (int y = 0; y < heightTiles; y++) {
            for (int x = 0; x < widthTiles; x++) {
                BlockPos wallPos = originWallPos.relative(rightDir, x).relative(downDir, y);
                BlockPos framePos = wallPos.relative(facing);
                if (frame.blockPosition().equals(framePos)) {
                    frames.add(frame);
                    return true;
                }
            }
        }
        return false;
    }

    public boolean isWallBlock(BlockPos pos) {
        return placedBlocks.contains(pos);
    }
}
