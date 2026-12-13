package com.serverbrowser.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.serverbrowser.audio.AudioBridge;
import com.serverbrowser.config.ServerBrowserConfig;
import com.serverbrowser.display.DisplayManager;
import com.serverbrowser.display.ScreenInstance;
import com.serverbrowser.gui.BrowserDialogGui;
import com.serverbrowser.i18n.ServerBrowserI18n;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.players.NameAndId;

import java.util.Locale;
import java.util.Map;

/**
 * ブラウザ操作コマンド (/browser)
 * バニラクライアント対応の多言語 i18n、設定ファイル、権限管理に対応。
 */
public class BrowserCommand {

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
            Commands.literal("browser")
                .executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayer();
                    if (player != null) {
                        BrowserDialogGui.openForPlayer(player);
                        return 1;
                    }
                    return showHelp(ctx.getSource(), false);
                })
                .then(Commands.literal("gui")
                    .executes(ctx -> openGui(ctx.getSource()))
                )
                .then(Commands.literal("menu")
                    .executes(ctx -> openGui(ctx.getSource()))
                )
                .then(Commands.literal("help")
                    .executes(ctx -> showHelp(ctx.getSource(), false))
                    .then(Commands.literal("op")
                        .executes(ctx -> showHelp(ctx.getSource(), true))
                    )
                )
                // 1. 設置: /browser create [横] [縦]
                .then(Commands.literal("create")
                    .executes(ctx -> createScreen(ctx.getSource(), 3, 2))
                    .then(Commands.argument("width", IntegerArgumentType.integer(1, 100))
                        .then(Commands.argument("height", IntegerArgumentType.integer(1, 100))
                            .executes(ctx -> createScreen(
                                ctx.getSource(),
                                IntegerArgumentType.getInteger(ctx, "width"),
                                IntegerArgumentType.getInteger(ctx, "height")
                            ))
                        )
                    )
                )
                // 2. 撤去: /browser destroy
                .then(Commands.literal("destroy")
                    .executes(ctx -> destroyScreen(ctx.getSource()))
                )
                // 3. ホーム: /browser home
                .then(Commands.literal("home")
                    .executes(ctx -> goHome(ctx.getSource()))
                )
                // 4. ページ移動・検索: /browser open <URLまたは検索ワード>
                .then(Commands.literal("open")
                    .then(Commands.argument("url_or_search", StringArgumentType.greedyString())
                        .executes(ctx -> openUrl(
                            ctx.getSource(),
                            StringArgumentType.getString(ctx, "url_or_search")
                        ))
                    )
                )
                // 5. ページ再読み込み: /browser reload
                .then(Commands.literal("reload")
                    .executes(ctx -> doReload(ctx.getSource()))
                )
                // 6. 戻る / 進む
                .then(Commands.literal("back")
                    .executes(ctx -> doBack(ctx.getSource()))
                )
                .then(Commands.literal("forward")
                    .executes(ctx -> doForward(ctx.getSource()))
                )
                // 7. 文字入力: /browser type <テキスト>
                .then(Commands.literal("type")
                    .then(Commands.argument("text", StringArgumentType.greedyString())
                        .executes(ctx -> inputType(
                            ctx.getSource(),
                            StringArgumentType.getString(ctx, "text")
                        ))
                    )
                )
                // 8. 決定: /browser enter
                .then(Commands.literal("enter")
                    .executes(ctx -> pressEnter(ctx.getSource()))
                )
                // 9. 削除: /browser backspace [回数]
                .then(Commands.literal("backspace")
                    .executes(ctx -> pressBackspace(ctx.getSource(), 1))
                    .then(Commands.argument("count", IntegerArgumentType.integer(1, 100))
                        .executes(ctx -> pressBackspace(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "count")))
                    )
                )
                // 10. マウス操作: /browser click, rclick, dclick
                .then(Commands.literal("click")
                    .executes(ctx -> doClick(ctx.getSource()))
                )
                .then(Commands.literal("rclick")
                    .executes(ctx -> doRightClick(ctx.getSource()))
                )
                .then(Commands.literal("dclick")
                    .executes(ctx -> doubleClick(ctx.getSource()))
                )
                // 11. ドラッグ操作: /browser drag
                .then(Commands.literal("drag")
                    .executes(ctx -> doToggleDrag(ctx.getSource()))
                )
                // 12. スクロール操作: /browser scroll [up|down|<delta>] [amount]
                .then(Commands.literal("scroll")
                    .executes(ctx -> doScroll(ctx.getSource(), 0))
                    .then(Commands.literal("up")
                        .executes(ctx -> doScroll(ctx.getSource(), -1))
                        .then(Commands.argument("amount", IntegerArgumentType.integer(1, 10000))
                            .executes(ctx -> doScroll(ctx.getSource(), -IntegerArgumentType.getInteger(ctx, "amount")))
                        )
                    )
                    .then(Commands.literal("down")
                        .executes(ctx -> doScroll(ctx.getSource(), 1))
                        .then(Commands.argument("amount", IntegerArgumentType.integer(1, 10000))
                            .executes(ctx -> doScroll(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "amount")))
                        )
                    )
                    .then(Commands.argument("delta", IntegerArgumentType.integer(-10000, 10000))
                        .executes(ctx -> doScroll(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "delta")))
                    )
                )
                // 13. リモコン棒再取得: /browser wand
                .then(Commands.literal("wand")
                    .executes(ctx -> getWand(ctx.getSource()))
                )
                // 14. 一覧 (OP専用): /browser list
                .then(Commands.literal("list")
                    .requires(source -> source == null || checkOp(source))
                    .executes(ctx -> listScreens(ctx.getSource()))
                )
                // 15. 詳細表示: /browser info
                .then(Commands.literal("info")
                    .executes(ctx -> showScreenInfo(ctx.getSource()))
                )
                // 16. FPS 設定: /browser fps <値>
                .then(Commands.literal("fps")
                    .then(Commands.argument("fps", IntegerArgumentType.integer(1, 120))
                        .executes(ctx -> setScreenFps(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "fps")))
                    )
                )
                // 17. 解像度スケール設定: /browser res <倍率>
                .then(Commands.literal("res")
                    .then(Commands.argument("scale", DoubleArgumentType.doubleArg(0.001))
                        .executes(ctx -> setScreenScale(ctx.getSource(), DoubleArgumentType.getDouble(ctx, "scale")))
                    )
                )
                // 18. JPEG 画質設定: /browser quality <値>
                .then(Commands.literal("quality")
                    .then(Commands.argument("quality", IntegerArgumentType.integer(1, 100))
                        .executes(ctx -> setScreenQuality(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "quality")))
                    )
                )
                // 19. カーソル倍率設定: /browser cursor <倍率>
                .then(Commands.literal("cursor")
                    .then(Commands.argument("scale", DoubleArgumentType.doubleArg(0.01, 100.0))
                        .executes(ctx -> setScreenCursor(ctx.getSource(), DoubleArgumentType.getDouble(ctx, "scale")))
                    )
                )
                // 20. 音声関連 (Simple Voice Chat 導入時): /browser volume, mute, audio, audio_dist
                .then(Commands.literal("volume")
                    .then(Commands.argument("volume", IntegerArgumentType.integer(0, 200))
                        .executes(ctx -> setScreenVolume(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "volume")))
                    )
                )
                .then(Commands.literal("mute")
                    .executes(ctx -> toggleScreenMute(ctx.getSource()))
                )
                .then(Commands.literal("audio")
                    .executes(ctx -> showScreenAudioStatus(ctx.getSource()))
                    .then(Commands.literal("on")
                        .executes(ctx -> setScreenAudioMuted(ctx.getSource(), false))
                    )
                    .then(Commands.literal("off")
                        .executes(ctx -> setScreenAudioMuted(ctx.getSource(), true))
                    )
                )
                .then(Commands.literal("audio_dist")
                    .then(Commands.argument("distance", FloatArgumentType.floatArg(1.0f, 512.0f))
                        .executes(ctx -> setScreenAudioDistance(ctx.getSource(), FloatArgumentType.getFloat(ctx, "distance")))
                    )
                )

                // ==== OP専用コマンド ====
                .then(Commands.literal("destroy_near")
                    .executes(ctx -> destroyNearScreen(ctx.getSource()))
                )
                .then(Commands.literal("destroy_id")
                    .then(Commands.argument("id", IntegerArgumentType.integer(1))
                        .executes(ctx -> destroyScreenById(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id")))
                    )
                )
                .then(Commands.literal("reset")
                    .executes(ctx -> resetScreens(ctx.getSource()))
                )
                .then(Commands.literal("wand_id")
                    .then(Commands.argument("id", IntegerArgumentType.integer(1))
                        .executes(ctx -> getWandById(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id")))
                    )
                )
                .then(Commands.literal("info_id")
                    .then(Commands.argument("id", IntegerArgumentType.integer(1))
                        .executes(ctx -> showScreenInfoById(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id")))
                    )
                )
                .then(Commands.literal("fps_id")
                    .then(Commands.argument("id", IntegerArgumentType.integer(1))
                        .then(Commands.argument("fps", IntegerArgumentType.integer(1, 120))
                            .executes(ctx -> setScreenFpsById(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id"), IntegerArgumentType.getInteger(ctx, "fps")))
                        )
                    )
                )
                .then(Commands.literal("res_id")
                    .then(Commands.argument("id", IntegerArgumentType.integer(1))
                        .then(Commands.argument("scale", DoubleArgumentType.doubleArg(0.001))
                            .executes(ctx -> setScreenScaleById(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id"), DoubleArgumentType.getDouble(ctx, "scale")))
                        )
                    )
                )
                .then(Commands.literal("quality_id")
                    .then(Commands.argument("id", IntegerArgumentType.integer(1))
                        .then(Commands.argument("quality", IntegerArgumentType.integer(1, 100))
                            .executes(ctx -> setScreenQualityById(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id"), IntegerArgumentType.getInteger(ctx, "quality")))
                        )
                    )
                )
                .then(Commands.literal("cursor_id")
                    .then(Commands.argument("id", IntegerArgumentType.integer(1))
                        .then(Commands.argument("scale", DoubleArgumentType.doubleArg(0.01, 100.0))
                            .executes(ctx -> setScreenCursorById(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id"), DoubleArgumentType.getDouble(ctx, "scale")))
                        )
                    )
                )
                .then(Commands.literal("max_fps")
                    .then(Commands.argument("fps", IntegerArgumentType.integer(1, 120))
                        .executes(ctx -> setServerMaxFps(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "fps")))
                    )
                )
                .then(Commands.literal("max_res")
                    .then(Commands.argument("scale", DoubleArgumentType.doubleArg(0.001))
                        .executes(ctx -> setServerMaxScale(ctx.getSource(), DoubleArgumentType.getDouble(ctx, "scale")))
                    )
                )
                .then(Commands.literal("max_quality")
                    .then(Commands.argument("quality", IntegerArgumentType.integer(1, 100))
                        .executes(ctx -> setServerMaxQuality(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "quality")))
                    )
                )
                .then(Commands.literal("volume_id")
                    .then(Commands.argument("id", IntegerArgumentType.integer(1))
                        .then(Commands.argument("volume", IntegerArgumentType.integer(0, 200))
                            .executes(ctx -> setScreenVolumeById(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id"), IntegerArgumentType.getInteger(ctx, "volume")))
                        )
                    )
                )
                .then(Commands.literal("audio_id")
                    .then(Commands.argument("id", IntegerArgumentType.integer(1))
                        .then(Commands.literal("on")
                            .executes(ctx -> setScreenAudioMutedById(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id"), false))
                        )
                        .then(Commands.literal("off")
                            .executes(ctx -> setScreenAudioMutedById(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id"), true))
                        )
                    )
                )
                .then(Commands.literal("audio_dist_id")
                    .then(Commands.argument("id", IntegerArgumentType.integer(1))
                        .then(Commands.argument("distance", FloatArgumentType.floatArg(1.0f, 512.0f))
                            .executes(ctx -> setScreenAudioDistanceById(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id"), FloatArgumentType.getFloat(ctx, "distance")))
                        )
                    )
                )
                .then(Commands.literal("max_audio_dist")
                    .then(Commands.argument("distance", FloatArgumentType.floatArg(1.0f, 512.0f))
                        .executes(ctx -> setServerMaxAudioDistance(ctx.getSource(), FloatArgumentType.getFloat(ctx, "distance")))
                    )
                )
        );
    }

    private static int openGui(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            BrowserDialogGui.openForPlayer(player);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    public static int showHelp(CommandSourceStack source, boolean showOp) {
        ServerPlayer player = source.getPlayer();
        boolean isOp = isOperator(source, player);

        if (showOp) {
            if (!isOp) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.op_title"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.op_list"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.destroy_near"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.destroy_id"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.reset"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.wand_id"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.info_id"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.fps_id"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.res_id"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.quality_id"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.cursor_id"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.audio_id"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.max_fps"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.max_res"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.max_quality"), false);
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.max_audio_dist"), false);
            return 1;
        }

        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.title"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.gui"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.create"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.destroy"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.open"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.navigation"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.input"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.mouse"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.wand"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.settings"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.cursor"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.audio"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.list"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.controls_title"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.controls_right"), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.controls_left"), false);
        if (isOp) {
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.help.op_hint"), false);
        }
        return 1;
    }

    public static boolean isOperator(ServerPlayer player) {
        if (player == null) {
            return false;
        }
        return isOperator(player.createCommandSourceStack(), player);
    }

    private static boolean isOperator(CommandSourceStack source, ServerPlayer player) {
        if (player == null) {
            return true;
        }
        if (source.getServer().getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        if (source.permissions() instanceof LevelBasedPermissionSet levelSet) {
            return levelSet.level().isEqualOrHigherThan(PermissionLevel.GAMEMASTERS);
        }
        return false;
    }

    private static boolean checkOp(CommandSourceStack source) {
        if (source.getEntity() instanceof ServerPlayer player) {
            return isOperator(source, player);
        }
        return true;
    }

    private static String fmt2(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static int createScreen(CommandSourceStack source, int width, int height) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            ServerBrowserConfig config = ServerBrowserConfig.get();

            if (config.requireOpToCreate && !isOperator(source, player)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }

            if (width > config.maxDisplayWidth || height > config.maxDisplayHeight) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.max_size", config.maxDisplayWidth, config.maxDisplayHeight));
                return 0;
            }

            if (DisplayManager.getInstance().getAllScreens().size() >= config.maxTotalScreens) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.max_screens", config.maxTotalScreens));
                return 0;
            }

            ScreenInstance screen = DisplayManager.getInstance().createScreen(player, width, height);

            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.created", screen.getId(), width, height), false);

            String initialUrl = config.defaultUrl != null && !config.defaultUrl.isEmpty() ? config.defaultUrl : "https://www.google.com";
            DisplayManager.getInstance().navigateScreen(screen, initialUrl, player, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int destroyScreen(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            boolean success = DisplayManager.getInstance().destroyScreenWithWand(player);
            return success ? 1 : 0;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int destroyNearScreen(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            if (!isOperator(source, player)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }
            boolean success = DisplayManager.getInstance().removeNearestScreen(player, source.getServer());
            return success ? 1 : 0;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int destroyScreenById(CommandSourceStack source, int id) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }
            ServerPlayer player = source.getPlayer();
            boolean success = DisplayManager.getInstance().destroyScreenById(id, player, source, source.getServer());
            return success ? 1 : 0;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int resetScreens(CommandSourceStack source) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }
            ServerPlayer player = source.getPlayer();
            boolean success = DisplayManager.getInstance().resetAllScreens(player, source, source.getServer());
            return success ? 1 : 0;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int goHome(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            String homeUrl = ServerBrowserConfig.get().defaultUrl;
            if (homeUrl == null || homeUrl.isEmpty()) {
                homeUrl = "https://www.google.com";
            }
            DisplayManager.getInstance().navigate(player, homeUrl, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int openUrl(CommandSourceStack source, String url) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            DisplayManager.getInstance().navigate(player, url, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int inputType(CommandSourceStack source, String text) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            DisplayManager.getInstance().handleTextInput(player, text, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int pressEnter(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            DisplayManager.getInstance().handleEnterKey(player, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int pressBackspace(CommandSourceStack source, int count) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            DisplayManager.getInstance().handleBackspace(player, count, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int doClick(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            DisplayManager.getInstance().handleClick(player, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int doRightClick(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            DisplayManager.getInstance().handleRightClick(player, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int doubleClick(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            DisplayManager.getInstance().handleDoubleClick(player, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int doToggleDrag(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            DisplayManager.getInstance().toggleDrag(player, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int doScroll(CommandSourceStack source, int delta) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            DisplayManager.getInstance().scrollByCommand(player, delta, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int doBack(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            DisplayManager.getInstance().handleBack(player, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int doForward(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            DisplayManager.getInstance().handleForward(player, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int doReload(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            DisplayManager.getInstance().handleReload(player, source.getServer());
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int listScreens(CommandSourceStack source) {
        if (!checkOp(source)) {
            source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
            return 0;
        }
        Map<Integer, ScreenInstance> screens = DisplayManager.getInstance().getAllScreens();
        ServerBrowserConfig config = ServerBrowserConfig.get();
        if (screens.isEmpty()) {
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.no_screens"), false);
            return 1;
        }

        source.sendSuccess(() -> ServerBrowserI18n.tr(
            source,
            "serverbrowser.msg.list_header", screens.size(),
            fmt2(config.maxScale), config.maxFps, config.maxQuality
        ), false);

        for (ScreenInstance s : screens.values()) {
            source.sendSuccess(() -> ServerBrowserI18n.tr(
                source,
                "serverbrowser.msg.list_item",
                s.getId(),
                s.getWidthTiles(),
                s.getHeightTiles(),
                s.getRenderWidth(),
                s.getRenderHeight(),
                fmt2(s.getScale()),
                s.getFps(),
                s.getQuality(),
                s.getCurrentTarget()
            ), false);
        }
        return 1;
    }

    private static int showScreenInfo(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            ScreenInstance screen = DisplayManager.getInstance().getHeldScreen(player);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.hold_wand_required"));
                return 0;
            }
            displayScreenInfo(source, screen);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int showScreenInfoById(CommandSourceStack source, int id) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }
            ScreenInstance screen = DisplayManager.getInstance().getScreen(id);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.screen_not_found", id));
                return 0;
            }
            displayScreenInfo(source, screen);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static void displayScreenInfo(CommandSourceStack source, ScreenInstance screen) {
        ServerBrowserConfig config = ServerBrowserConfig.get();
        int totalTiles = screen.getWidthTiles() * screen.getHeightTiles();
        String dimension = screen.getLevel().dimension().identifier().toString();
        BlockPos pos = screen.getOriginWallPos();

        source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.info_header", screen.getId()), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(
            source,
            "serverbrowser.msg.info_size",
            screen.getWidthTiles(), screen.getHeightTiles(), totalTiles, screen.getFacing().getName()
        ), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(
            source,
            "serverbrowser.msg.info_resolution",
            fmt2(screen.getScale()),
            screen.getRenderWidth(), screen.getRenderHeight(),
            screen.getPixelWidth(), screen.getPixelHeight()
        ), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(
            source,
            "serverbrowser.msg.info_cursor",
            fmt2(screen.getCursorScale()),
            fmt2(screen.getEffectiveCursorScale())
        ), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(
            source,
            "serverbrowser.msg.info_fps",
            screen.getFps(), config.maxFps
        ), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(
            source,
            "serverbrowser.msg.info_quality",
            screen.getQuality(), config.maxQuality
        ), false);
        String svcBackend = AudioBridge.isAvailable() ? "Simple Voice Chat" : "OFF (Video Only)";
        String muteState = screen.isAudioMuted() ? "MUTED" : "ON";
        source.sendSuccess(() -> ServerBrowserI18n.tr(
            source,
            "serverbrowser.msg.info_audio",
            svcBackend, muteState, screen.getVolume(), Math.round(screen.getAudioDistance())
        ), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(
            source,
            "serverbrowser.msg.info_url",
            screen.getCurrentTarget() != null ? screen.getCurrentTarget() : "about:blank"
        ), false);
        source.sendSuccess(() -> ServerBrowserI18n.tr(
            source,
            "serverbrowser.msg.info_pos",
            dimension, pos.getX(), pos.getY(), pos.getZ()
        ), false);
    }

    private static int getWand(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            boolean success = DisplayManager.getInstance().reacquireWandNearest(player);
            return success ? 1 : 0;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int getWandById(CommandSourceStack source, int id) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            if (!isOperator(source, player)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }
            boolean success = DisplayManager.getInstance().reacquireWand(player, id);
            return success ? 1 : 0;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenFps(CommandSourceStack source, int fps) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            ScreenInstance screen = DisplayManager.getInstance().getHeldScreen(player);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.hold_wand_required"));
                return 0;
            }

            ServerBrowserConfig config = ServerBrowserConfig.get();
            if (fps > config.maxFps) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.fps_limit_exceeded", fps, config.maxFps));
                return 0;
            }

            DisplayManager.getInstance().updateScreenProperties(screen, fps, null, null, source.getServer());
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.fps_changed", screen.getId(), fps), false);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenFpsById(CommandSourceStack source, int id, int fps) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }

            ScreenInstance screen = DisplayManager.getInstance().getScreen(id);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.screen_not_found", id));
                return 0;
            }

            ServerBrowserConfig config = ServerBrowserConfig.get();
            if (fps > config.maxFps) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.fps_limit_exceeded", fps, config.maxFps));
                return 0;
            }

            DisplayManager.getInstance().updateScreenProperties(screen, fps, null, null, source.getServer());
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.fps_changed", screen.getId(), fps), false);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenQuality(CommandSourceStack source, int quality) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            ScreenInstance screen = DisplayManager.getInstance().getHeldScreen(player);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.hold_wand_required"));
                return 0;
            }

            ServerBrowserConfig config = ServerBrowserConfig.get();
            if (quality > config.maxQuality) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.quality_limit_exceeded", quality, config.maxQuality));
                return 0;
            }

            DisplayManager.getInstance().updateScreenProperties(screen, null, quality, null, source.getServer());
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.quality_changed", screen.getId(), quality), false);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenQualityById(CommandSourceStack source, int id, int quality) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }

            ScreenInstance screen = DisplayManager.getInstance().getScreen(id);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.screen_not_found", id));
                return 0;
            }

            ServerBrowserConfig config = ServerBrowserConfig.get();
            if (quality > config.maxQuality) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.quality_limit_exceeded", quality, config.maxQuality));
                return 0;
            }

            DisplayManager.getInstance().updateScreenProperties(screen, null, quality, null, source.getServer());
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.quality_changed", screen.getId(), quality), false);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenScale(CommandSourceStack source, double rawScale) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            ScreenInstance screen = DisplayManager.getInstance().getHeldScreen(player);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.hold_wand_required"));
                return 0;
            }

            double scale = Math.max(0.001, Math.round(rawScale * 1000.0) / 1000.0);
            ServerBrowserConfig config = ServerBrowserConfig.get();
            if (scale > config.maxScale + 0.0005) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.scale_limit_exceeded", fmt2(scale), fmt2(config.maxScale)));
                return 0;
            }

            DisplayManager.getInstance().updateScreenProperties(screen, null, null, scale, source.getServer());
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.scale_changed", screen.getId(), fmt2(scale), screen.getRenderWidth(), screen.getRenderHeight()), false);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenScaleById(CommandSourceStack source, int id, double rawScale) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }

            ScreenInstance screen = DisplayManager.getInstance().getScreen(id);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.screen_not_found", id));
                return 0;
            }

            double scale = Math.max(0.001, Math.round(rawScale * 1000.0) / 1000.0);
            ServerBrowserConfig config = ServerBrowserConfig.get();
            if (scale > config.maxScale + 0.0005) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.scale_limit_exceeded", fmt2(scale), fmt2(config.maxScale)));
                return 0;
            }

            DisplayManager.getInstance().updateScreenProperties(screen, null, null, scale, source.getServer());
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.scale_changed", screen.getId(), fmt2(scale), screen.getRenderWidth(), screen.getRenderHeight()), false);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenCursor(CommandSourceStack source, double rawScale) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            ScreenInstance screen = DisplayManager.getInstance().getHeldScreen(player);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.hold_wand_required"));
                return 0;
            }

            double scale = Math.round(rawScale * 100.0) / 100.0;
            if (scale < 0.01 || scale > 100.0) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.cursor_limit_exceeded", fmt2(scale)));
                return 0;
            }

            DisplayManager.getInstance().updateScreenCursor(screen, scale, source.getServer());
            source.sendSuccess(() -> ServerBrowserI18n.tr(
                source,
                "serverbrowser.msg.cursor_changed",
                screen.getId(),
                fmt2(scale),
                fmt2(screen.getEffectiveCursorScale())
            ), false);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenCursorById(CommandSourceStack source, int id, double rawScale) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }

            ScreenInstance screen = DisplayManager.getInstance().getScreen(id);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.screen_not_found", id));
                return 0;
            }

            double scale = Math.round(rawScale * 100.0) / 100.0;
            if (scale < 0.01 || scale > 100.0) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.cursor_limit_exceeded", fmt2(scale)));
                return 0;
            }

            DisplayManager.getInstance().updateScreenCursor(screen, scale, source.getServer());
            source.sendSuccess(() -> ServerBrowserI18n.tr(
                source,
                "serverbrowser.msg.cursor_changed",
                screen.getId(),
                fmt2(scale),
                fmt2(screen.getEffectiveCursorScale())
            ), false);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setServerMaxFps(CommandSourceStack source, int fps) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }

            ServerBrowserConfig config = ServerBrowserConfig.get();
            config.maxFps = Math.max(1, Math.min(120, fps));
            ServerBrowserConfig.save();

            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.max_fps_set", config.maxFps), true);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setServerMaxQuality(CommandSourceStack source, int quality) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }

            ServerBrowserConfig config = ServerBrowserConfig.get();
            config.maxQuality = Math.max(1, Math.min(100, quality));
            ServerBrowserConfig.save();

            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.max_quality_set", config.maxQuality), true);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setServerMaxScale(CommandSourceStack source, double rawScale) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }

            double scale = Math.max(0.001, Math.round(rawScale * 1000.0) / 1000.0);
            ServerBrowserConfig config = ServerBrowserConfig.get();
            config.maxScale = scale;
            ServerBrowserConfig.save();

            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.max_scale_set", fmt2(config.maxScale)), true);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    // --- 音声コマンド (Simple Voice Chat 任意連携) ---
    private static void warnIfVoicechatUnavailable(CommandSourceStack source) {
        if (!AudioBridge.isAvailable()) {
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.voicechat_not_installed"), false);
        }
    }

    private static int showScreenAudioStatus(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            ScreenInstance screen = DisplayManager.getInstance().getHeldScreen(player);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.hold_wand_required"));
                return 0;
            }
            String svcBackend = AudioBridge.isAvailable() ? "Simple Voice Chat" : "OFF (Video Only)";
            String muteState = screen.isAudioMuted() ? "MUTED" : "ON";
            source.sendSuccess(() -> ServerBrowserI18n.tr(
                source,
                "serverbrowser.msg.audio_status",
                screen.getId(), svcBackend, muteState, screen.getVolume(), Math.round(screen.getAudioDistance())
            ), false);
            warnIfVoicechatUnavailable(source);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenVolume(CommandSourceStack source, int volume) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            ScreenInstance screen = DisplayManager.getInstance().getHeldScreen(player);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.hold_wand_required"));
                return 0;
            }
            DisplayManager.getInstance().updateScreenAudio(screen, volume, null, null, source.getServer());
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.volume_changed", screen.getId(), screen.getVolume()), false);
            warnIfVoicechatUnavailable(source);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenVolumeById(CommandSourceStack source, int id, int volume) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }
            ScreenInstance screen = DisplayManager.getInstance().getScreen(id);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.screen_not_found", id));
                return 0;
            }
            DisplayManager.getInstance().updateScreenAudio(screen, volume, null, null, source.getServer());
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.volume_changed", screen.getId(), screen.getVolume()), false);
            warnIfVoicechatUnavailable(source);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int toggleScreenMute(CommandSourceStack source) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            ScreenInstance screen = DisplayManager.getInstance().getHeldScreen(player);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.hold_wand_required"));
                return 0;
            }
            boolean nextMuted = !screen.isAudioMuted();
            DisplayManager.getInstance().updateScreenAudio(screen, null, nextMuted, null, source.getServer());
            String key = nextMuted ? "serverbrowser.msg.audio_muted" : "serverbrowser.msg.audio_unmuted";
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, key, screen.getId()), false);
            warnIfVoicechatUnavailable(source);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenAudioMuted(CommandSourceStack source, boolean muted) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            ScreenInstance screen = DisplayManager.getInstance().getHeldScreen(player);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.hold_wand_required"));
                return 0;
            }
            DisplayManager.getInstance().updateScreenAudio(screen, null, muted, null, source.getServer());
            String key = muted ? "serverbrowser.msg.audio_muted" : "serverbrowser.msg.audio_unmuted";
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, key, screen.getId()), false);
            warnIfVoicechatUnavailable(source);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenAudioMutedById(CommandSourceStack source, int id, boolean muted) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }
            ScreenInstance screen = DisplayManager.getInstance().getScreen(id);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.screen_not_found", id));
                return 0;
            }
            DisplayManager.getInstance().updateScreenAudio(screen, null, muted, null, source.getServer());
            String key = muted ? "serverbrowser.msg.audio_muted" : "serverbrowser.msg.audio_unmuted";
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, key, screen.getId()), false);
            warnIfVoicechatUnavailable(source);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenAudioDistance(CommandSourceStack source, float distance) {
        try {
            ServerPlayer player = source.getPlayerOrException();
            ScreenInstance screen = DisplayManager.getInstance().getHeldScreen(player);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.hold_wand_required"));
                return 0;
            }
            ServerBrowserConfig config = ServerBrowserConfig.get();
            if (distance > config.maxAudioDistance) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.audio_dist_limit_exceeded", Math.round(distance), Math.round(config.maxAudioDistance)));
                return 0;
            }
            DisplayManager.getInstance().updateScreenAudio(screen, null, null, distance, source.getServer());
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.audio_dist_changed", screen.getId(), Math.round(screen.getAudioDistance())), false);
            warnIfVoicechatUnavailable(source);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setScreenAudioDistanceById(CommandSourceStack source, int id, float distance) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }
            ScreenInstance screen = DisplayManager.getInstance().getScreen(id);
            if (screen == null) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.screen_not_found", id));
                return 0;
            }
            ServerBrowserConfig config = ServerBrowserConfig.get();
            if (distance > config.maxAudioDistance) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.audio_dist_limit_exceeded", Math.round(distance), Math.round(config.maxAudioDistance)));
                return 0;
            }
            DisplayManager.getInstance().updateScreenAudio(screen, null, null, distance, source.getServer());
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.audio_dist_changed", screen.getId(), Math.round(screen.getAudioDistance())), false);
            warnIfVoicechatUnavailable(source);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }

    private static int setServerMaxAudioDistance(CommandSourceStack source, float distance) {
        try {
            if (!checkOp(source)) {
                source.sendFailure(ServerBrowserI18n.tr(source, "serverbrowser.msg.op_required"));
                return 0;
            }
            ServerBrowserConfig config = ServerBrowserConfig.get();
            config.maxAudioDistance = Math.max(1.0f, Math.min(512.0f, distance));
            ServerBrowserConfig.save();
            source.sendSuccess(() -> ServerBrowserI18n.tr(source, "serverbrowser.msg.max_audio_dist_set", Math.round(config.maxAudioDistance)), true);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error: " + e.getMessage()));
            return 0;
        }
    }
}
