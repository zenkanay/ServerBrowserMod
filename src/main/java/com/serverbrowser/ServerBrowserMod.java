package com.serverbrowser;

import com.serverbrowser.command.BrowserCommand;
import com.serverbrowser.display.DisplayManager;
import com.serverbrowser.display.ScreenInstance;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.decoration.ItemFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ServerBrowserMod implements ModInitializer {
    public static final String MOD_ID = "serverbrowser";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        LOGGER.info("Starting ServerBrowser Mod (Fabric 26.3 - Multi-Screen Real Browser with 1:1 Remote Wands)");

        // コマンド登録 (/browser)
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            BrowserCommand.register(dispatcher);
        });

        // 毎tickの視線ポインタ追従処理（リモコン所持時のみ）
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            DisplayManager.getInstance().onServerTick(server);
        });

        // リモコン棒の右クリック（クリック / 素早く2回でダブルクリック / Shift+右クリックでドラッグ開始/終了）
        UseItemCallback.EVENT.register((player, level, hand) -> {
            if (hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
            if (!level.isClientSide() && player instanceof ServerPlayer serverPlayer) {
                if (DisplayManager.getInstance().handleWandUse(serverPlayer, hand)) {
                    return InteractionResult.SUCCESS;
                }
            }
            return InteractionResult.PASS;
        });

        // リモコン棒の左クリック（ブロック攻撃でのスクロール、ディスプレイ壁ブロック保護）
        AttackBlockCallback.EVENT.register((player, level, hand, pos, direction) -> {
            if (hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
            if (!level.isClientSide() && player instanceof ServerPlayer serverPlayer) {
                for (ScreenInstance s : DisplayManager.getInstance().getAllScreens().values()) {
                    if (s.getLevel() == level && s.isWallBlock(pos)) {
                        ScreenInstance held = DisplayManager.getInstance().getHeldScreen(serverPlayer);
                        if (held != null && held.getId() == s.getId()) {
                            DisplayManager.getInstance().handleWandAttack(serverPlayer);
                        }
                        return InteractionResult.SUCCESS;
                    }
                }
            }
            return InteractionResult.PASS;
        });

        // クリエイティブモード等によるディスプレイ壁ブロック破壊も 100% 防止
        PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, blockEntity) -> {
            if (!level.isClientSide()) {
                for (ScreenInstance s : DisplayManager.getInstance().getAllScreens().values()) {
                    if (s.getLevel() == level && s.isWallBlock(pos)) {
                        return false;
                    }
                }
            }
            return true;
        });

        // 額縁の右クリック操作（額縁の回転・変更を誰であっても 100% 完全防止）
        UseEntityCallback.EVENT.register((player, level, hand, entity, hitResult) -> {
            if (hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
            if (!level.isClientSide() && entity instanceof ItemFrame frame && player instanceof ServerPlayer serverPlayer) {
                for (ScreenInstance s : DisplayManager.getInstance().getAllScreens().values()) {
                    if (s.isFrameOfScreen(frame)) {
                        ScreenInstance held = DisplayManager.getInstance().getHeldScreen(serverPlayer);
                        if (held != null && held.getId() == s.getId()) {
                            DisplayManager.getInstance().handleFrameInteraction(serverPlayer, frame);
                            return InteractionResult.SUCCESS;
                        }
                        return InteractionResult.FAIL;
                    }
                }
                if (DisplayManager.getInstance().isHoldingRemoteWand(serverPlayer)) {
                    return InteractionResult.FAIL;
                }
            }
            return InteractionResult.PASS;
        });

        // 額縁の左クリック操作（額縁の攻撃・アイテムドロップ・破壊を誰であっても 100% 完全防止）
        AttackEntityCallback.EVENT.register((player, level, hand, entity, hitResult) -> {
            if (hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
            if (!level.isClientSide() && entity instanceof ItemFrame frame && player instanceof ServerPlayer serverPlayer) {
                for (ScreenInstance s : DisplayManager.getInstance().getAllScreens().values()) {
                    if (s.isFrameOfScreen(frame)) {
                        ScreenInstance held = DisplayManager.getInstance().getHeldScreen(serverPlayer);
                        if (held != null && held.getId() == s.getId()) {
                            DisplayManager.getInstance().handleWandAttack(serverPlayer);
                        }
                        return InteractionResult.SUCCESS;
                    }
                }
                if (DisplayManager.getInstance().isHoldingRemoteWand(serverPlayer)) {
                    return InteractionResult.SUCCESS;
                }
            }
            return InteractionResult.PASS;
        });

        // プレイヤー参加時のパケット再送
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            DisplayManager.getInstance().onPlayerJoin(handler.getPlayer());
        });

        // サーバー起動時のディスプレイ復元（永続化ロード）
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            LOGGER.info("Server started - restoring saved browser displays...");
            DisplayManager.getInstance().loadScreens(server);
        });

        // サーバー停止時の画面セーブ & CDP プロセス終了
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            LOGGER.info("Server stopping - saving browser displays to disk...");
            DisplayManager.getInstance().onServerStopping(server);
        });

        LOGGER.info("ServerBrowser Mod initialized successfully! Active engine: {}",
            DisplayManager.getInstance().getActiveEngine().getEngineName());
    }
}
