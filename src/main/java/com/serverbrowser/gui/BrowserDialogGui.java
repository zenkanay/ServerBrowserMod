package com.serverbrowser.gui;

import com.serverbrowser.ServerBrowserMod;
import com.serverbrowser.audio.AudioBridge;
import com.serverbrowser.command.BrowserCommand;
import com.serverbrowser.config.ServerBrowserConfig;
import com.serverbrowser.display.DisplayManager;
import com.serverbrowser.display.ScreenInstance;
import com.serverbrowser.i18n.ServerBrowserI18n;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dialog.ActionButton;
import net.minecraft.server.dialog.CommonButtonData;
import net.minecraft.server.dialog.CommonDialogData;
import net.minecraft.server.dialog.ConfirmationDialog;
import net.minecraft.server.dialog.Dialog;
import net.minecraft.server.dialog.DialogAction;
import net.minecraft.server.dialog.Input;
import net.minecraft.server.dialog.MultiActionDialog;
import net.minecraft.server.dialog.action.Action;
import net.minecraft.server.dialog.action.CustomAll;
import net.minecraft.server.dialog.body.DialogBody;
import net.minecraft.server.dialog.body.PlainMessage;
import net.minecraft.server.dialog.input.NumberRangeInput;
import net.minecraft.server.dialog.input.TextInput;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Minecraft 26.3 公式 Dialog API を用いたバニラクライアント完全互換 GUI。
 * リモコン所持時の F キー（オフハンド切替）または /browser (/browser gui) から開く。
 */
public final class BrowserDialogGui {

    private static final int BODY_WIDTH = 300;
    private static final int BTN_WIDTH = 145;
    private static final int EXIT_WIDTH = 200;
    private static final int SLIDER_WIDTH = 250;
    private static final int TEXT_WIDTH = 300;
    private static final int MAX_LAUNCHER_SCREENS = 12;
    private static final int MAX_OP_SCREENS = 16;

    private BrowserDialogGui() {}

    public static void openForPlayer(ServerPlayer player) {
        if (player == null) return;
        ScreenInstance held = DisplayManager.getInstance().getHeldScreen(player);
        if (held != null) {
            openControlPanel(player, held);
        } else {
            openLauncher(player);
        }
    }

    public static void openLauncher(ServerPlayer player) {
        if (player == null) return;
        showDialog(player, buildLauncherDialog(player, BrowserCommand.isOperator(player)));
    }

    public static void openControlPanel(ServerPlayer player, ScreenInstance screen) {
        if (player == null || screen == null) return;
        showDialog(player, buildControlPanelDialog(player, screen, BrowserCommand.isOperator(player)));
    }

    public static void openSearchDialog(ServerPlayer player, ScreenInstance screen) {
        if (player == null || screen == null) return;
        showDialog(player, buildSearchDialog(player, screen));
    }

    public static void openSettingsDialog(ServerPlayer player, ScreenInstance screen) {
        if (player == null || screen == null) return;
        showDialog(player, buildSettingsDialog(player, screen));
    }

    public static void openCreateDialog(ServerPlayer player) {
        openCreateDialog(player, null);
    }

    public static void openCreateDialog(ServerPlayer player, Integer returnScreenId) {
        if (player == null) return;
        showDialog(player, buildCreateDialog(player, returnScreenId));
    }

    public static void openDestroyConfirmDialog(ServerPlayer player, ScreenInstance screen) {
        if (player == null || screen == null) return;
        showDialog(player, buildDestroyConfirmDialog(player, screen));
    }

    public static void openOpMenuDialog(ServerPlayer player, Integer returnScreenId) {
        if (player == null) return;
        showDialog(player, buildOpMenuDialog(player, returnScreenId));
    }

    public static void openOpScreensDialog(ServerPlayer player, Integer returnScreenId) {
        if (player == null) return;
        showDialog(player, buildOpScreensDialog(player, returnScreenId));
    }

    public static void openResetConfirmDialog(ServerPlayer player, Integer returnScreenId) {
        if (player == null) return;
        showDialog(player, buildResetConfirmDialog(player, returnScreenId));
    }

    public static void openServerLimitsDialog(ServerPlayer player) {
        openServerLimitsDialog(player, null);
    }

    public static void openServerLimitsDialog(ServerPlayer player, Integer returnScreenId) {
        if (player == null) return;
        showDialog(player, buildServerLimitsDialog(player, returnScreenId));
    }

    private static void showDialog(ServerPlayer player, Dialog dialog) {
        if (player != null && dialog != null) {
            player.openDialog(Holder.direct(dialog));
        }
    }

    // ==== Dialog Builders (Codec 検証可能な純粋データ構築) ====

    /**
     * リモコン未所持で /browser を開いた時のフォールバック用メニュー。
     */
    public static Dialog buildLauncherDialog(ServerPlayer player, boolean isOp) {
        List<ScreenInstance> allScreens = DisplayManager.getInstance().getAllScreens().values().stream()
            .sorted(Comparator.comparingInt(ScreenInstance::getId))
            .toList();

        String audioMode = AudioBridge.isAvailable() ? "Simple Voice Chat" : "OFF (Video Only)";
        List<DialogBody> body = List.of(
            new PlainMessage(ServerBrowserI18n.tr(player, "serverbrowser.gui.launcher.info", allScreens.size(), audioMode), BODY_WIDTH),
            new PlainMessage(ServerBrowserI18n.tr(player, "serverbrowser.gui.launcher.tip"), BODY_WIDTH)
        );

        List<ActionButton> buttons = new ArrayList<>();
        if (isOp || !ServerBrowserConfig.get().requireOpToCreate) {
            buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.create_new"), BTN_WIDTH, "gui/open_create", null));
        }
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.wand_nearest"), BTN_WIDTH, "gui/wand_nearest", null));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.help"), BTN_WIDTH, "gui/show_help", null));
        if (isOp) {
            buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.op_menu"), BTN_WIDTH, "gui/open_op_menu", null));
            int addedScreens = 0;
            for (ScreenInstance s : allScreens) {
                if (addedScreens >= MAX_LAUNCHER_SCREENS) break;
                String shortUrl = truncateText(s.getCurrentTarget(), 18);
                Component btnLabel = ServerBrowserI18n.tr(
                    player,
                    "serverbrowser.gui.btn.screen_entry",
                    s.getId(), s.getWidthTiles(), s.getHeightTiles(), shortUrl
                );
                buttons.add(actionBtn(btnLabel, BTN_WIDTH, "gui/select_screen", s.getId()));
                addedScreens++;
            }
        }

        CommonDialogData common = new CommonDialogData(
            ServerBrowserI18n.tr(player, "serverbrowser.gui.launcher.title"),
            Optional.empty(),
            true,
            false,
            DialogAction.CLOSE,
            body,
            List.of()
        );
        ActionButton exitBtn = new ActionButton(
            new CommonButtonData(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.close"), EXIT_WIDTH),
            Optional.empty()
        );
        return new MultiActionDialog(common, buttons, Optional.of(exitBtn), 2);
    }

    /**
     * 最初の操作画面:
     * テキスト入力欄 (+ 右矢印ボタン) + Backspace 文字数バー (+ 削除ボタン) + 音量バー + ナビゲーション + 詳細設定 + (OP時) OP管理
     */
    public static Dialog buildControlPanelDialog(ServerPlayer player, ScreenInstance screen, boolean isOp) {
        int sid = screen.getId();

        List<Input> inputs = new ArrayList<>();
        inputs.add(safeTextInput("text", ServerBrowserI18n.tr(player, "serverbrowser.gui.input.text"), "", 512, TEXT_WIDTH));
        Input bsSlider = safeRangeInput(
            "bs_count",
            ServerBrowserI18n.tr(player, "serverbrowser.gui.input.backspace_count"),
            1.0f, 50.0f, 1.0f, 1.0f, TEXT_WIDTH
        );
        if (bsSlider != null) {
            inputs.add(bsSlider);
        }
        Input volumeInput = safeRangeInput(
            "volume",
            ServerBrowserI18n.tr(player, "serverbrowser.gui.settings.volume"),
            0.0f, 200.0f, (float) screen.getVolume(), 1.0f, TEXT_WIDTH
        );
        if (volumeInput != null) {
            inputs.add(volumeInput);
        }

        List<ActionButton> buttons = new ArrayList<>();
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.send_text"), BTN_WIDTH, "gui/type_text", sid));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.send_enter"), BTN_WIDTH, "gui/send_enter", sid));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.send_backspace"), BTN_WIDTH, "gui/send_backspace", sid));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.open_url"), BTN_WIDTH, "gui/open_search", sid));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.home"), BTN_WIDTH, "gui/home", sid));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.back"), BTN_WIDTH, "gui/back", sid));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.forward"), BTN_WIDTH, "gui/forward", sid));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.reload"), BTN_WIDTH, "gui/reload", sid));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.settings"), BTN_WIDTH, "gui/open_settings", sid));
        if (isOp) {
            buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.op_menu"), BTN_WIDTH, "gui/open_op_menu", sid));
        }

        CommonDialogData common = new CommonDialogData(
            ServerBrowserI18n.tr(player, "serverbrowser.gui.control.title", sid, screen.getWidthTiles(), screen.getHeightTiles()),
            Optional.empty(),
            true,
            false,
            DialogAction.CLOSE,
            List.of(),
            inputs
        );
        ActionButton exitBtn = actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.close"), EXIT_WIDTH, "gui/close_panel", sid);
        return new MultiActionDialog(common, buttons, Optional.of(exitBtn), 2);
    }

    /**
     * URL 開く / Google 検索用の文字入力画面
     */
    public static Dialog buildSearchDialog(ServerPlayer player, ScreenInstance screen) {
        int sid = screen.getId();
        List<DialogBody> body = List.of(
            new PlainMessage(ServerBrowserI18n.tr(player, "serverbrowser.gui.search.desc"), BODY_WIDTH)
        );
        List<Input> inputs = List.of(
            safeTextInput("url", ServerBrowserI18n.tr(player, "serverbrowser.gui.input.url"), "", 512, TEXT_WIDTH)
        );
        CommonDialogData common = new CommonDialogData(
            ServerBrowserI18n.tr(player, "serverbrowser.gui.search.title", sid),
            Optional.empty(),
            true,
            false,
            DialogAction.CLOSE,
            body,
            inputs
        );
        List<ActionButton> buttons = List.of(
            actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.search_go"), BTN_WIDTH, "gui/open_url", sid),
            actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.back_to_panel"), BTN_WIDTH, "gui/open_control", sid)
        );
        ActionButton exitBtn = new ActionButton(
            new CommonButtonData(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.close"), EXIT_WIDTH),
            Optional.empty()
        );
        return new MultiActionDialog(common, buttons, Optional.of(exitBtn), 2);
    }

    /**
     * 詳細設定画面（現在の URL / FPS / 画質 / 倍率 / カーソル / 3D音声ステータスと詳細スライダー・マウス操作・撤去）
     */
    public static Dialog buildSettingsDialog(ServerPlayer player, ScreenInstance screen) {
        int sid = screen.getId();
        ServerBrowserConfig config = ServerBrowserConfig.get();

        String urlText = truncateText(screen.getCurrentTarget(), 64);
        String svcText = AudioBridge.isAvailable() ? "Simple Voice Chat" : "OFF";
        String muteText = screen.isAudioMuted() ? "MUTED" : "ON";

        List<DialogBody> body = List.of(
            new PlainMessage(ServerBrowserI18n.tr(player, "serverbrowser.gui.control.url_line", urlText), BODY_WIDTH),
            new PlainMessage(ServerBrowserI18n.tr(
                player,
                "serverbrowser.gui.settings.status_video",
                screen.getFps(), screen.getQuality(),
                screen.getRenderWidth(), screen.getRenderHeight(), fmt2(screen.getScale()),
                fmt2(screen.getCursorScale())
            ), BODY_WIDTH),
            new PlainMessage(ServerBrowserI18n.tr(
                player,
                "serverbrowser.gui.settings.status_audio",
                svcText, muteText, screen.getVolume(), Math.round(screen.getAudioDistance())
            ), BODY_WIDTH)
        );

        List<Input> inputs = new ArrayList<>();
        Input fpsInput = safeRangeInput("fps", ServerBrowserI18n.tr(player, "serverbrowser.gui.settings.fps"),
            1.0f, (float) Math.max(1, config.maxFps), (float) screen.getFps(), 1.0f, SLIDER_WIDTH);
        if (fpsInput != null) inputs.add(fpsInput);

        Input qualInput = safeRangeInput("quality", ServerBrowserI18n.tr(player, "serverbrowser.gui.settings.quality"),
            1.0f, (float) Math.max(1, config.maxQuality), (float) screen.getQuality(), 1.0f, SLIDER_WIDTH);
        if (qualInput != null) inputs.add(qualInput);

        float scaleEnd = (float) Math.min(50.0, Math.min(config.maxScale, Math.max(4.0, Math.ceil(screen.getScale()))));
        float scaleStart = config.maxScale < 0.5 ? 0.05f : 0.25f;
        float scaleStep = config.maxScale < 0.5 ? 0.05f : 0.25f;
        Input scaleInput = safeRangeInput("scale", ServerBrowserI18n.tr(player, "serverbrowser.gui.settings.scale"),
            scaleStart, scaleEnd, (float) screen.getScale(), scaleStep, SLIDER_WIDTH);
        if (scaleInput != null) inputs.add(scaleInput);

        float cursorEnd = (float) Math.max(5.0, Math.min(100.0, Math.ceil(screen.getCursorScale())));
        Input cursorInput = safeRangeInput("cursor", ServerBrowserI18n.tr(player, "serverbrowser.gui.settings.cursor"),
            0.25f, cursorEnd, (float) screen.getCursorScale(), 0.25f, SLIDER_WIDTH);
        if (cursorInput != null) inputs.add(cursorInput);

        Input distInput = safeRangeInput("audio_dist", ServerBrowserI18n.tr(player, "serverbrowser.gui.settings.audio_dist"),
            1.0f, Math.max(1.0f, Math.min(512.0f, config.maxAudioDistance)), screen.getAudioDistance(), 1.0f, SLIDER_WIDTH);
        if (distInput != null) inputs.add(distInput);

        CompoundTag applyAdditions = new CompoundTag();
        applyAdditions.putInt("screen_id", sid);
        applyAdditions.putInt("base_pixel_w", screen.getPixelWidth());
        applyAdditions.putInt("base_pixel_h", screen.getPixelHeight());
        ActionButton saveApplyBtn = new ActionButton(
            new CommonButtonData(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.save_apply"), BTN_WIDTH),
            Optional.of(new CustomAll(Identifier.fromNamespaceAndPath(ServerBrowserMod.MOD_ID, "gui/apply_settings"), Optional.of(applyAdditions)))
        );

        List<ActionButton> buttons = List.of(
            saveApplyBtn,
            actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.destroy"), BTN_WIDTH, "gui/open_destroy_confirm", sid),
            actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.back_to_panel"), BTN_WIDTH, "gui/open_control", sid)
        );

        CommonDialogData common = new CommonDialogData(
            ServerBrowserI18n.tr(player, "serverbrowser.gui.settings.title", sid),
            Optional.empty(),
            true,
            false,
            DialogAction.CLOSE,
            body,
            inputs
        );
        ActionButton exitBtn = new ActionButton(
            new CommonButtonData(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.close"), EXIT_WIDTH),
            Optional.empty()
        );
        return new MultiActionDialog(common, buttons, Optional.of(exitBtn), 2);
    }

    /**
     * OP 管理ハブメニュー（OP 権限保持者のみ実行できる操作を集約）
     */
    public static Dialog buildOpMenuDialog(ServerPlayer player, Integer returnScreenId) {
        ServerBrowserConfig config = ServerBrowserConfig.get();
        int screenCount = DisplayManager.getInstance().getAllScreens().size();

        List<DialogBody> body = List.of(
            new PlainMessage(ServerBrowserI18n.tr(
                player,
                "serverbrowser.gui.op.summary",
                screenCount, config.maxFps, config.maxQuality, fmt2(config.maxScale), Math.round(config.maxAudioDistance)
            ), BODY_WIDTH)
        );

        List<ActionButton> buttons = new ArrayList<>();
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.server_limits"), BTN_WIDTH, "gui/open_server_limits", returnScreenId));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.op_screens", screenCount), BTN_WIDTH, "gui/op_open_screens", returnScreenId));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.create_new"), BTN_WIDTH, "gui/open_create", returnScreenId));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.op_destroy_near"), BTN_WIDTH, "gui/op_destroy_near", returnScreenId));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.op_reset_all"), BTN_WIDTH, "gui/op_open_reset_confirm", returnScreenId));
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.op_help"), BTN_WIDTH, "gui/op_help", returnScreenId));
        if (returnScreenId != null) {
            buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.back_to_panel"), BTN_WIDTH, "gui/open_control", returnScreenId));
        }

        CommonDialogData common = new CommonDialogData(
            ServerBrowserI18n.tr(player, "serverbrowser.gui.op.title"),
            Optional.empty(),
            true,
            false,
            DialogAction.CLOSE,
            body,
            List.of()
        );
        ActionButton exitBtn = new ActionButton(
            new CommonButtonData(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.close"), EXIT_WIDTH),
            Optional.empty()
        );
        return new MultiActionDialog(common, buttons, Optional.of(exitBtn), 2);
    }

    /**
     * OP 専用: 全ディスプレイ一覧・切替・リモコン取得
     */
    public static Dialog buildOpScreensDialog(ServerPlayer player, Integer returnScreenId) {
        List<ScreenInstance> allScreens = DisplayManager.getInstance().getAllScreens().values().stream()
            .sorted(Comparator.comparingInt(ScreenInstance::getId))
            .toList();

        List<DialogBody> body = List.of(
            new PlainMessage(ServerBrowserI18n.tr(player, "serverbrowser.gui.op.screens_desc", allScreens.size()), BODY_WIDTH)
        );

        List<ActionButton> buttons = new ArrayList<>();
        int count = 0;
        for (ScreenInstance s : allScreens) {
            if (count >= MAX_OP_SCREENS) break;
            String shortUrl = truncateText(s.getCurrentTarget(), 30);
            buttons.add(actionBtn(
                ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.screen_entry", s.getId(), s.getWidthTiles(), s.getHeightTiles(), shortUrl),
                260,
                "gui/select_screen",
                s.getId()
            ));
            count++;
        }
        buttons.add(actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.back_op"), BTN_WIDTH, "gui/open_op_menu", returnScreenId));

        CommonDialogData common = new CommonDialogData(
            ServerBrowserI18n.tr(player, "serverbrowser.gui.op.screens_title"),
            Optional.empty(),
            true,
            false,
            DialogAction.CLOSE,
            body,
            List.of()
        );
        ActionButton exitBtn = new ActionButton(
            new CommonButtonData(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.close"), EXIT_WIDTH),
            Optional.empty()
        );
        return new MultiActionDialog(common, buttons, Optional.of(exitBtn), 1);
    }

    /**
     * OP 専用: 全ディスプレイ一括リセット確認ダイアログ
     */
    public static Dialog buildResetConfirmDialog(ServerPlayer player, Integer returnScreenId) {
        int count = DisplayManager.getInstance().getAllScreens().size();
        List<DialogBody> body = List.of(
            new PlainMessage(ServerBrowserI18n.tr(player, "serverbrowser.gui.op.reset_body", count), BODY_WIDTH)
        );
        CommonDialogData common = new CommonDialogData(
            ServerBrowserI18n.tr(player, "serverbrowser.gui.op.reset_title"),
            Optional.empty(),
            true,
            false,
            DialogAction.CLOSE,
            body,
            List.of()
        );
        ActionButton yesBtn = actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.reset_yes"), BTN_WIDTH, "gui/op_confirm_reset", returnScreenId);
        ActionButton noBtn = actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.cancel"), BTN_WIDTH, "gui/open_op_menu", returnScreenId);
        return new ConfirmationDialog(common, yesBtn, noBtn);
    }

    public static Dialog buildCreateDialog(ServerPlayer player) {
        return buildCreateDialog(player, null);
    }

    public static Dialog buildCreateDialog(ServerPlayer player, Integer returnScreenId) {
        ServerBrowserConfig config = ServerBrowserConfig.get();
        int maxW = Math.max(1, Math.min(20, config.maxDisplayWidth));
        int maxH = Math.max(1, Math.min(12, config.maxDisplayHeight));
        String initialUrl = (config.defaultUrl != null && !config.defaultUrl.isEmpty()) ? config.defaultUrl : "https://www.google.com";

        List<DialogBody> body = List.of(
            new PlainMessage(ServerBrowserI18n.tr(player, "serverbrowser.gui.create.desc"), BODY_WIDTH)
        );

        List<Input> inputs = new ArrayList<>();
        Input wSlider = safeRangeInput("width", ServerBrowserI18n.tr(player, "serverbrowser.gui.create.width"),
            1.0f, (float) maxW, (float) Math.min(3, maxW), 1.0f, SLIDER_WIDTH);
        if (wSlider != null) inputs.add(wSlider);

        Input hSlider = safeRangeInput("height", ServerBrowserI18n.tr(player, "serverbrowser.gui.create.height"),
            1.0f, (float) maxH, (float) Math.min(2, maxH), 1.0f, SLIDER_WIDTH);
        if (hSlider != null) inputs.add(hSlider);

        inputs.add(safeTextInput("url", ServerBrowserI18n.tr(player, "serverbrowser.gui.create.url"), initialUrl, 512, TEXT_WIDTH));

        boolean backToOp = returnScreenId != null && BrowserCommand.isOperator(player);
        ActionButton backBtn = backToOp
            ? actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.back_op"), BTN_WIDTH, "gui/open_op_menu", returnScreenId)
            : actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.back_launcher"), BTN_WIDTH, "gui/open_launcher", null);

        List<ActionButton> buttons = List.of(
            actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.create_confirm"), BTN_WIDTH, "gui/create_screen", returnScreenId),
            backBtn
        );

        CommonDialogData common = new CommonDialogData(
            ServerBrowserI18n.tr(player, "serverbrowser.gui.create.title"),
            Optional.empty(),
            true,
            false,
            DialogAction.CLOSE,
            body,
            inputs
        );
        ActionButton exitBtn = new ActionButton(
            new CommonButtonData(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.close"), EXIT_WIDTH),
            Optional.empty()
        );
        return new MultiActionDialog(common, buttons, Optional.of(exitBtn), 2);
    }

    public static Dialog buildDestroyConfirmDialog(ServerPlayer player, ScreenInstance screen) {
        int sid = screen.getId();
        List<DialogBody> body = List.of(
            new PlainMessage(ServerBrowserI18n.tr(
                player,
                "serverbrowser.gui.destroy.body",
                sid, screen.getWidthTiles(), screen.getHeightTiles()
            ), BODY_WIDTH)
        );
        CommonDialogData common = new CommonDialogData(
            ServerBrowserI18n.tr(player, "serverbrowser.gui.destroy.title", sid),
            Optional.empty(),
            true,
            false,
            DialogAction.CLOSE,
            body,
            List.of()
        );
        ActionButton yesBtn = actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.destroy_yes"), BTN_WIDTH, "gui/confirm_destroy", sid);
        ActionButton noBtn = actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.cancel"), BTN_WIDTH, "gui/open_settings", sid);
        return new ConfirmationDialog(common, yesBtn, noBtn);
    }

    public static Dialog buildServerLimitsDialog(ServerPlayer player) {
        return buildServerLimitsDialog(player, null);
    }

    public static Dialog buildServerLimitsDialog(ServerPlayer player, Integer returnScreenId) {
        ServerBrowserConfig config = ServerBrowserConfig.get();
        List<DialogBody> body = List.of(
            new PlainMessage(ServerBrowserI18n.tr(player, "serverbrowser.gui.limits.desc"), BODY_WIDTH)
        );

        List<Input> inputs = new ArrayList<>();
        Input maxFps = safeRangeInput("max_fps", ServerBrowserI18n.tr(player, "serverbrowser.gui.limits.max_fps"),
            1.0f, 120.0f, (float) config.maxFps, 1.0f, SLIDER_WIDTH);
        if (maxFps != null) inputs.add(maxFps);

        Input maxQual = safeRangeInput("max_quality", ServerBrowserI18n.tr(player, "serverbrowser.gui.limits.max_quality"),
            1.0f, 100.0f, (float) config.maxQuality, 1.0f, SLIDER_WIDTH);
        if (maxQual != null) inputs.add(maxQual);

        Input maxScale = safeRangeInput("max_scale", ServerBrowserI18n.tr(player, "serverbrowser.gui.limits.max_scale"),
            0.5f, 50.0f, (float) Math.max(0.5, Math.min(50.0, config.maxScale)), 0.5f, SLIDER_WIDTH);
        if (maxScale != null) inputs.add(maxScale);

        Input maxDist = safeRangeInput("max_audio_dist", ServerBrowserI18n.tr(player, "serverbrowser.gui.limits.max_audio_dist"),
            1.0f, 512.0f, config.maxAudioDistance, 1.0f, SLIDER_WIDTH);
        if (maxDist != null) inputs.add(maxDist);

        List<ActionButton> buttons = List.of(
            actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.save_apply"), BTN_WIDTH, "gui/apply_server_limits", returnScreenId),
            actionBtn(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.back_op"), BTN_WIDTH, "gui/open_op_menu", returnScreenId)
        );

        CommonDialogData common = new CommonDialogData(
            ServerBrowserI18n.tr(player, "serverbrowser.gui.limits.title"),
            Optional.empty(),
            true,
            false,
            DialogAction.CLOSE,
            body,
            inputs
        );
        ActionButton exitBtn = new ActionButton(
            new CommonButtonData(ServerBrowserI18n.tr(player, "serverbrowser.gui.btn.close"), EXIT_WIDTH),
            Optional.empty()
        );
        return new MultiActionDialog(common, buttons, Optional.of(exitBtn), 2);
    }

    // ==== Server-side Action Dispatcher ====

    public static void handleCustomAction(ServerPlayer player, Identifier id, Optional<Tag> payload) {
        if (player == null || id == null || !ServerBrowserMod.MOD_ID.equals(id.getNamespace())) {
            return;
        }
        CompoundTag tag = payload.filter(t -> t instanceof CompoundTag)
            .map(t -> (CompoundTag) t)
            .orElseGet(CompoundTag::new);

        MinecraftServer server = player.level().getServer();
        String path = id.getPath();

        switch (path) {
            case "gui/close_panel" -> {
                Optional<Integer> reqId = tag.getInt("screen_id");
                if (reqId.isPresent()) {
                    ScreenInstance screen = DisplayManager.getInstance().getScreen(reqId.get());
                    ScreenInstance held = DisplayManager.getInstance().getHeldScreen(player);
                    if (screen != null && ((held != null && held.getId() == screen.getId()) || BrowserCommand.isOperator(player))) {
                        applyVolumeIfChanged(player, screen, tag, server);
                    }
                }
            }
            case "gui/open_launcher" -> openLauncher(player);
            case "gui/open_create" -> {
                if (ServerBrowserConfig.get().requireOpToCreate && !BrowserCommand.isOperator(player)) {
                    player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.op_required"));
                    return;
                }
                openCreateDialog(player, tag.getInt("screen_id").orElse(null));
            }
            case "gui/open_op_menu" -> {
                if (!BrowserCommand.isOperator(player)) {
                    player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.op_required"));
                    return;
                }
                Integer returnScreenId = tag.getInt("screen_id").orElse(null);
                if (returnScreenId != null) {
                    ScreenInstance screen = DisplayManager.getInstance().getScreen(returnScreenId);
                    if (screen != null) {
                        applyVolumeIfChanged(player, screen, tag, server);
                    }
                }
                openOpMenuDialog(player, returnScreenId);
            }
            case "gui/op_open_screens" -> {
                if (!BrowserCommand.isOperator(player)) {
                    player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.op_required"));
                    return;
                }
                openOpScreensDialog(player, tag.getInt("screen_id").orElse(null));
            }
            case "gui/op_destroy_near" -> {
                if (!BrowserCommand.isOperator(player)) {
                    player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.op_required"));
                    return;
                }
                DisplayManager.getInstance().removeNearestScreen(player, server);
            }
            case "gui/op_open_reset_confirm" -> {
                if (!BrowserCommand.isOperator(player)) {
                    player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.op_required"));
                    return;
                }
                openResetConfirmDialog(player, tag.getInt("screen_id").orElse(null));
            }
            case "gui/op_confirm_reset" -> {
                if (!BrowserCommand.isOperator(player)) {
                    player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.op_required"));
                    return;
                }
                DisplayManager.getInstance().resetAllScreens(player, player.createCommandSourceStack(), server);
            }
            case "gui/op_help" -> {
                if (!BrowserCommand.isOperator(player)) {
                    player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.op_required"));
                    return;
                }
                BrowserCommand.showHelp(player.createCommandSourceStack(), true);
            }
            case "gui/open_server_limits" -> {
                if (!BrowserCommand.isOperator(player)) {
                    player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.op_required"));
                    return;
                }
                openServerLimitsDialog(player, tag.getInt("screen_id").orElse(null));
            }
            case "gui/show_help" -> BrowserCommand.showHelp(player.createCommandSourceStack(), false);
            case "gui/wand_nearest" -> {
                if (DisplayManager.getInstance().reacquireWandNearest(player)) {
                    ScreenInstance held = DisplayManager.getInstance().getHeldScreen(player);
                    if (held != null) {
                        openControlPanel(player, held);
                    }
                }
            }
            case "gui/select_screen" -> handleSelectScreen(player, tag);
            case "gui/create_screen" -> handleCreateScreen(player, tag, server);
            case "gui/apply_server_limits" -> handleApplyServerLimits(player, tag);
            case "gui/open_control" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen != null) openControlPanel(player, screen);
            }
            case "gui/open_search" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen == null) return;
                applyVolumeIfChanged(player, screen, tag, server);
                openSearchDialog(player, screen);
            }
            case "gui/open_settings" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen == null) return;
                applyVolumeIfChanged(player, screen, tag, server);
                openSettingsDialog(player, screen);
            }
            case "gui/open_destroy_confirm" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen != null) openDestroyConfirmDialog(player, screen);
            }
            case "gui/open_url" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen == null) return;
                String target = tag.getString("url").orElse("").trim();
                if (target.isEmpty()) {
                    return;
                }
                DisplayManager.getInstance().navigateScreen(screen, target, player, server);
            }
            case "gui/back" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen == null) return;
                applyVolumeIfChanged(player, screen, tag, server);
                DisplayManager.getInstance().handleBack(player, screen, server);
            }
            case "gui/forward" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen == null) return;
                applyVolumeIfChanged(player, screen, tag, server);
                DisplayManager.getInstance().handleForward(player, screen, server);
            }
            case "gui/reload" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen == null) return;
                applyVolumeIfChanged(player, screen, tag, server);
                DisplayManager.getInstance().handleReload(player, screen, server);
            }
            case "gui/home" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen == null) return;
                applyVolumeIfChanged(player, screen, tag, server);
                String homeUrl = ServerBrowserConfig.get().defaultUrl;
                if (homeUrl == null || homeUrl.isEmpty()) homeUrl = "https://www.google.com";
                DisplayManager.getInstance().navigateScreen(screen, homeUrl, player, server);
            }
            case "gui/type_text" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen == null) return;
                applyVolumeIfChanged(player, screen, tag, server);
                String text = tag.getString("text").orElse("");
                if (!text.isEmpty()) {
                    DisplayManager.getInstance().handleTextInput(player, screen, text, false, server);
                }
            }
            case "gui/send_enter" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen == null) return;
                applyVolumeIfChanged(player, screen, tag, server);
                String text = tag.getString("text").orElse("");
                if (text.isEmpty()) {
                    DisplayManager.getInstance().handleEnterKey(player, screen, server);
                } else {
                    DisplayManager.getInstance().handleTextInput(player, screen, text, true, server);
                }
            }
            case "gui/send_backspace" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen == null) return;
                applyVolumeIfChanged(player, screen, tag, server);
                int count = Math.max(1, Math.min(50, readIntFromTag(tag, "bs_count", 1)));
                DisplayManager.getInstance().handleBackspace(player, screen, count, server);
            }
            case "gui/live_volume" -> {
                ScreenInstance screen = resolveAuthorizedScreen(player, tag);
                if (screen == null) return;
                tag.getInt("volume").ifPresent(rawVol -> {
                    int newVol = Math.max(0, Math.min(200, rawVol));
                    boolean persist = tag.getBoolean("persist").orElse(false);
                    if (newVol == screen.getVolume() && !persist) {
                        return;
                    }
                    Boolean nextMuted = (newVol > 0 && screen.isAudioMuted()) ? Boolean.FALSE : null;
                    DisplayManager.getInstance().updateScreenAudio(screen, newVol, nextMuted, null, server, persist);
                });
            }
            case "gui/apply_settings" -> handleApplySettings(player, tag, server);
            case "gui/confirm_destroy" -> handleConfirmDestroy(player, tag, server);
            default -> ServerBrowserMod.LOGGER.debug("Unknown BrowserDialogGui action: {}", id);
        }
    }

    private static void applyVolumeIfChanged(ServerPlayer player, ScreenInstance screen, CompoundTag tag, MinecraftServer server) {
        if (player == null || screen == null || tag == null) {
            return;
        }
        if (tag.getFloat("volume").isEmpty() && tag.getInt("volume").isEmpty()) {
            return;
        }
        int newVol = Math.max(0, Math.min(200, readIntFromTag(tag, "volume", screen.getVolume())));
        if (newVol == screen.getVolume()) {
            return;
        }
        Boolean nextMuted = (newVol > 0 && screen.isAudioMuted()) ? Boolean.FALSE : null;
        DisplayManager.getInstance().updateScreenAudio(screen, newVol, nextMuted, null, server);
        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.volume_changed", screen.getId(), newVol));
    }

    private static void handleSelectScreen(ServerPlayer player, CompoundTag tag) {
        if (!BrowserCommand.isOperator(player)) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.op_required"));
            return;
        }
        int screenId = tag.getInt("screen_id").orElse(-1);
        ScreenInstance screen = DisplayManager.getInstance().getScreen(screenId);
        if (screen == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.screen_not_found", screenId));
            return;
        }
        ScreenInstance held = DisplayManager.getInstance().getHeldScreen(player);
        boolean isHeld = held != null && held.getId() == screenId;
        if (!isHeld) {
            DisplayManager.getInstance().giveRemoteWand(player, screen);
        }
        openControlPanel(player, screen);
    }

    private static void handleCreateScreen(ServerPlayer player, CompoundTag tag, MinecraftServer server) {
        ServerBrowserConfig config = ServerBrowserConfig.get();
        if (config.requireOpToCreate && !BrowserCommand.isOperator(player)) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.op_required"));
            return;
        }

        int width = Math.max(1, Math.min(config.maxDisplayWidth, readIntFromTag(tag, "width", 3)));
        int height = Math.max(1, Math.min(config.maxDisplayHeight, readIntFromTag(tag, "height", 2)));
        if (width > config.maxDisplayWidth || height > config.maxDisplayHeight) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.max_size", config.maxDisplayWidth, config.maxDisplayHeight));
            return;
        }

        if (DisplayManager.getInstance().getAllScreens().size() >= config.maxTotalScreens) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.max_screens", config.maxTotalScreens));
            return;
        }

        ScreenInstance screen = DisplayManager.getInstance().createScreen(player, width, height);
        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.created", screen.getId(), width, height));

        String url = tag.getString("url").orElse("").trim();
        if (url.isEmpty()) {
            url = (config.defaultUrl != null && !config.defaultUrl.isEmpty()) ? config.defaultUrl : "https://www.google.com";
        }
        DisplayManager.getInstance().navigateScreen(screen, url, player, server);
    }

    private static void handleApplySettings(ServerPlayer player, CompoundTag tag, MinecraftServer server) {
        ScreenInstance screen = resolveAuthorizedScreen(player, tag);
        if (screen == null) return;

        ServerBrowserConfig config = ServerBrowserConfig.get();
        Integer fps = tag.getFloat("fps").isPresent() || tag.getInt("fps").isPresent()
            ? Math.max(1, Math.min(config.maxFps, readIntFromTag(tag, "fps", screen.getFps())))
            : null;
        Integer quality = tag.getFloat("quality").isPresent() || tag.getInt("quality").isPresent()
            ? Math.max(1, Math.min(config.maxQuality, readIntFromTag(tag, "quality", screen.getQuality())))
            : null;

        Double scale = null;
        if (tag.getFloat("scale").isPresent() || tag.getDouble("scale").isPresent()) {
            double rawScale = tag.getFloat("scale").map(Float::doubleValue).orElseGet(() -> tag.getDouble("scale").orElse(screen.getScale()));
            double rounded = Math.max(0.001, Math.min(config.maxScale, Math.round(rawScale * 100.0) / 100.0));
            if (Math.abs(rounded - screen.getScale()) > 0.001) {
                scale = rounded;
            }
        }

        DisplayManager.getInstance().updateScreenProperties(screen, fps, quality, scale, server);

        if (tag.getFloat("cursor").isPresent() || tag.getDouble("cursor").isPresent()) {
            double rawCursor = tag.getFloat("cursor").map(Float::doubleValue).orElseGet(() -> tag.getDouble("cursor").orElse(screen.getCursorScale()));
            double roundedCursor = Math.max(0.01, Math.min(100.0, Math.round(rawCursor * 100.0) / 100.0));
            if (Math.abs(roundedCursor - screen.getCursorScale()) > 0.001) {
                DisplayManager.getInstance().updateScreenCursor(screen, roundedCursor, server);
            }
        }

        Float audioDist = tag.getFloat("audio_dist").isPresent()
            ? Math.max(1.0f, Math.min(config.maxAudioDistance, tag.getFloat("audio_dist").orElse(screen.getAudioDistance())))
            : null;
        if (audioDist != null) {
            DisplayManager.getInstance().updateScreenAudio(screen, null, null, audioDist, server);
        }

        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.gui_settings_saved", screen.getId()));
        openControlPanel(player, screen);
    }

    private static void handleApplyServerLimits(ServerPlayer player, CompoundTag tag) {
        if (!BrowserCommand.isOperator(player)) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.op_required"));
            return;
        }
        ServerBrowserConfig config = ServerBrowserConfig.get();
        if (tag.getFloat("max_fps").isPresent() || tag.getInt("max_fps").isPresent()) {
            config.maxFps = Math.max(1, Math.min(120, readIntFromTag(tag, "max_fps", config.maxFps)));
        }
        if (tag.getFloat("max_quality").isPresent() || tag.getInt("max_quality").isPresent()) {
            config.maxQuality = Math.max(1, Math.min(100, readIntFromTag(tag, "max_quality", config.maxQuality)));
        }
        if (tag.getFloat("max_scale").isPresent() || tag.getDouble("max_scale").isPresent()) {
            double rawScale = tag.getFloat("max_scale").map(Float::doubleValue).orElseGet(() -> tag.getDouble("max_scale").orElse(config.maxScale));
            config.maxScale = Math.max(0.001, Math.round(rawScale * 1000.0) / 1000.0);
        }
        if (tag.getFloat("max_audio_dist").isPresent()) {
            config.maxAudioDistance = Math.max(1.0f, Math.min(512.0f, tag.getFloat("max_audio_dist").orElse(config.maxAudioDistance)));
        }
        ServerBrowserConfig.save();
        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.gui_limits_saved"));
        openOpMenuDialog(player, tag.getInt("screen_id").orElse(null));
    }

    private static void handleConfirmDestroy(ServerPlayer player, CompoundTag tag, MinecraftServer server) {
        ScreenInstance held = DisplayManager.getInstance().getHeldScreen(player);
        Optional<Integer> reqId = tag.getInt("screen_id");

        if (held != null && (reqId.isEmpty() || held.getId() == reqId.get())) {
            DisplayManager.getInstance().destroyScreenWithWand(player);
            return;
        }
        if (reqId.isPresent() && BrowserCommand.isOperator(player)) {
            DisplayManager.getInstance().destroyScreenById(reqId.get(), player, player.createCommandSourceStack(), server);
            return;
        }
        player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
    }

    private static ScreenInstance resolveAuthorizedScreen(ServerPlayer player, CompoundTag tag) {
        ScreenInstance held = DisplayManager.getInstance().getHeldScreen(player);
        Optional<Integer> reqId = tag.getInt("screen_id");
        if (reqId.isPresent()) {
            int id = reqId.get();
            if (held != null && held.getId() == id) {
                return held;
            }
            if (BrowserCommand.isOperator(player)) {
                ScreenInstance target = DisplayManager.getInstance().getScreen(id);
                if (target == null) {
                    player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.screen_not_found", id));
                }
                return target;
            }
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
            return null;
        }
        if (held == null) {
            player.sendSystemMessage(ServerBrowserI18n.tr(player, "serverbrowser.msg.hold_wand_required"));
        }
        return held;
    }

    // ==== Safe Dialog Input / Button Helpers ====

    private static ActionButton actionBtn(Component label, int width, String actionPath, Integer screenId) {
        return new ActionButton(new CommonButtonData(label, width), customAction(actionPath, screenId));
    }

    private static Optional<Action> customAction(String path, Integer screenId) {
        Optional<CompoundTag> additions = Optional.empty();
        if (screenId != null) {
            CompoundTag tag = new CompoundTag();
            tag.putInt("screen_id", screenId);
            additions = Optional.of(tag);
        }
        return Optional.of(new CustomAll(Identifier.fromNamespaceAndPath(ServerBrowserMod.MOD_ID, path), additions));
    }

    private static Input safeTextInput(String key, Component label, String initial, int maxLength, int width) {
        int safeWidth = Math.max(1, Math.min(1024, width));
        int safeMaxLen = Math.max(1, maxLength);
        String safeInitial = initial != null ? initial : "";
        if (safeInitial.length() > safeMaxLen) {
            safeInitial = safeInitial.substring(0, safeMaxLen);
        }
        return new Input(key, new TextInput(safeWidth, label, true, safeInitial, safeMaxLen, Optional.empty()));
    }

    private static Input safeRangeInput(String key, Component label, float start, float end, float initial, float step, int width) {
        if (!Float.isFinite(start) || !Float.isFinite(end) || end <= start) {
            return null;
        }
        int safeWidth = Math.max(1, Math.min(1024, width));
        float safeStep = (!Float.isFinite(step) || step <= 0.0f) ? 1.0f : Math.min(step, end - start);
        float clamped = Math.max(start, Math.min(end, Float.isFinite(initial) ? initial : start));
        // step 単位に丸めつつ範囲 [start, end] を厳守
        float snapped = start + Math.round((clamped - start) / safeStep) * safeStep;
        snapped = Math.max(start, Math.min(end, snapped));

        return new Input(key, new NumberRangeInput(
            safeWidth,
            label,
            "options.generic_value",
            new NumberRangeInput.RangeInfo(start, end, Optional.of(snapped), Optional.of(safeStep))
        ));
    }

    private static int readIntFromTag(CompoundTag tag, String key, int fallback) {
        Optional<Float> f = tag.getFloat(key);
        if (f.isPresent()) {
            return Math.round(f.get());
        }
        return tag.getInt(key).orElse(fallback);
    }

    private static String truncateText(String s, int maxLen) {
        if (s == null || s.isEmpty()) return "about:blank";
        return s.length() <= maxLen ? s : s.substring(0, Math.max(1, maxLen - 3)) + "...";
    }

    private static String fmt2(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }
}
