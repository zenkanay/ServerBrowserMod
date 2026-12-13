package com.serverbrowser.mixin.client;

import com.serverbrowser.ServerBrowserMod;
import com.serverbrowser.client.LiveVolumeSlider;
import com.serverbrowser.client.ResolutionScaleSlider;
import com.serverbrowser.gui.DialogEnterSubmitHost;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.CommonLayouts;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.dialog.DialogControlSet;
import net.minecraft.client.gui.screens.dialog.DialogScreen;
import net.minecraft.client.gui.screens.dialog.input.InputControlHandlers;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.dialog.ActionButton;
import net.minecraft.server.dialog.Input;
import net.minecraft.server.dialog.MultiActionDialog;
import net.minecraft.server.dialog.action.Action;
import net.minecraft.server.dialog.action.CustomAll;
import net.minecraft.server.dialog.input.NumberRangeInput;
import net.minecraft.server.dialog.input.TextInput;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

@Mixin(DialogControlSet.class)
public abstract class DialogControlSetMixin {

    @Shadow
    @Final
    private DialogScreen<?> screen;

    @Shadow
    @Final
    private Map<String, Action.ValueGetter> valueGetters;

    @Shadow
    public abstract Supplier<Optional<ClickEvent>> bindAction(Optional<Action> action);

    @Inject(method = "addInput", at = @At("HEAD"), cancellable = true)
    private void onAddInput(Input input, Consumer<LayoutElement> output, CallbackInfo ci) {
        if (!((Object) this.screen instanceof DialogEnterSubmitHost host)) {
            return;
        }
        if (!(host.serverbrowser$getDialog() instanceof MultiActionDialog multiDialog)) {
            return;
        }

        String key = input.key();
        if ("text".equals(key) && input.control() instanceof TextInput ti) {
            if (serverbrowser$tryAttachInlineArrowButton(host, multiDialog, key, ti, "gui/type_text", output)) {
                ci.cancel();
            }
        } else if ("url".equals(key) && input.control() instanceof TextInput ti) {
            if (serverbrowser$tryAttachInlineArrowButton(host, multiDialog, key, ti, "gui/open_url", output)) {
                ci.cancel();
            }
        } else if ("bs_count".equals(key) && input.control() instanceof NumberRangeInput nri) {
            ActionButton bsBtnData = serverbrowser$findCustomActionButton(multiDialog, "gui/send_backspace");
            if (bsBtnData != null) {
                host.serverbrowser$markInlineAction("gui/send_backspace");
                int btnWidth = 68;
                int spacing = 4;
                int sliderWidth = Math.max(120, nri.width() - btnWidth - spacing);
                NumberRangeInput inlineNri = new NumberRangeInput(
                    sliderWidth, nri.label(), nri.labelFormat(), nri.rangeInfo()
                );
                Supplier<Optional<ClickEvent>> supplier = this.bindAction(bsBtnData.action());
                Button bsBtn = Button.builder(bsBtnData.button().label(), btn -> this.screen.runAction(supplier.get()))
                    .width(btnWidth)
                    .build();

                InputControlHandlers.createHandler(inlineNri, this.screen, (element, valueGetter) -> {
                    this.valueGetters.put(key, valueGetter);
                    LinearLayout row = LinearLayout.horizontal().spacing(spacing);
                    row.defaultCellSetting().alignVerticallyMiddle();
                    row.addChild(element);
                    row.addChild(bsBtn);
                    output.accept(row);
                });
                ci.cancel();
            }
        } else if ("volume".equals(key) && input.control() instanceof NumberRangeInput nri) {
            if (multiDialog.exitAction().isPresent()
                    && multiDialog.exitAction().get().action().isPresent()
                    && multiDialog.exitAction().get().action().get() instanceof CustomAll custom
                    && ServerBrowserMod.MOD_ID.equals(custom.id().getNamespace())
                    && "gui/close_panel".equals(custom.id().getPath())
                    && custom.additions().isPresent()) {
                int screenId = custom.additions().get().getInt("screen_id").orElse(0);
                if (screenId > 0) {
                    LiveVolumeSlider slider = new LiveVolumeSlider(nri, screenId, host);
                    this.valueGetters.put(key, slider);
                    output.accept(slider);
                    ci.cancel();
                }
            }
        } else if ("scale".equals(key) && input.control() instanceof NumberRangeInput nri) {
            ActionButton applyBtn = serverbrowser$findCustomActionButton(multiDialog, "gui/apply_settings");
            if (applyBtn != null
                    && applyBtn.action().isPresent()
                    && applyBtn.action().get() instanceof CustomAll custom
                    && custom.additions().isPresent()) {
                int baseW = custom.additions().get().getInt("base_pixel_w").orElse(0);
                int baseH = custom.additions().get().getInt("base_pixel_h").orElse(0);
                if (baseW > 0 && baseH > 0) {
                    ResolutionScaleSlider slider = new ResolutionScaleSlider(nri, baseW, baseH);
                    this.valueGetters.put(key, slider);
                    output.accept(slider);
                    ci.cancel();
                }
            }
        }
    }

    @Inject(method = "bindAction", at = @At("RETURN"))
    private void onBindAction(
            Optional<Action> actionOpt,
            CallbackInfoReturnable<Supplier<Optional<ClickEvent>>> cir) {
        Supplier<Optional<ClickEvent>> supplier = cir.getReturnValue();
        if (actionOpt == null || actionOpt.isEmpty() || supplier == null) {
            return;
        }
        if (!((Object) this.screen instanceof DialogEnterSubmitHost host)) {
            return;
        }
        if (!(actionOpt.get() instanceof CustomAll custom)) {
            return;
        }
        if (!ServerBrowserMod.MOD_ID.equals(custom.id().getNamespace())) {
            return;
        }

        String path = custom.id().getPath();
        DialogScreen<?> targetScreen = this.screen;
        if ("gui/open_url".equals(path) || "gui/type_text".equals(path)) {
            host.serverbrowser$setEnterAction(() -> targetScreen.runAction(supplier.get()), true);
        }
    }

    @Unique
    private boolean serverbrowser$tryAttachInlineArrowButton(
            DialogEnterSubmitHost host,
            MultiActionDialog multiDialog,
            String inputKey,
            TextInput ti,
            String actionPath,
            Consumer<LayoutElement> output) {
        ActionButton actionBtn = serverbrowser$findCustomActionButton(multiDialog, actionPath);
        if (actionBtn == null) {
            return false;
        }
        host.serverbrowser$markInlineAction(actionPath);
        int btnWidth = 24;
        int spacing = 4;
        ActionButton enterBtnData = "text".equals(inputKey)
            ? serverbrowser$findCustomActionButton(multiDialog, "gui/send_enter")
            : null;
        int enterBtnWidth = enterBtnData != null ? 42 : 0;
        int reserved = btnWidth + spacing + (enterBtnData != null ? (enterBtnWidth + spacing) : 0);
        int editWidth = Math.max(80, ti.width() - reserved);
        TextInput inlineTi = new TextInput(
            editWidth, ti.label(), false, ti.initial(), ti.maxLength(), ti.multiline()
        );
        Supplier<Optional<ClickEvent>> supplier = this.bindAction(actionBtn.action());
        Button arrowBtn = Button.builder(Component.literal("→"), btn -> this.screen.runAction(supplier.get()))
            .width(btnWidth)
            .tooltip(Tooltip.create(actionBtn.button().label()))
            .build();

        Button enterBtn = null;
        if (enterBtnData != null) {
            host.serverbrowser$markInlineAction("gui/send_enter");
            Supplier<Optional<ClickEvent>> enterSupplier = this.bindAction(enterBtnData.action());
            enterBtn = Button.builder(enterBtnData.button().label(), btn -> this.screen.runAction(enterSupplier.get()))
                .width(enterBtnWidth)
                .build();
        }
        final Button finalEnterBtn = enterBtn;

        InputControlHandlers.createHandler(inlineTi, this.screen, (element, valueGetter) -> {
            this.valueGetters.put(inputKey, valueGetter);
            LinearLayout row = LinearLayout.horizontal().spacing(spacing);
            row.defaultCellSetting().alignVerticallyMiddle();
            row.addChild(element);
            row.addChild(arrowBtn);
            if (finalEnterBtn != null) {
                row.addChild(finalEnterBtn);
            }
            LayoutElement wrapped = ti.labelVisible()
                ? CommonLayouts.labeledElement(this.screen.getFont(), row, ti.label())
                : row;
            output.accept(wrapped);
        });
        return true;
    }

    @Unique
    private static ActionButton serverbrowser$findCustomActionButton(MultiActionDialog dialog, String expectedPath) {
        for (ActionButton btn : dialog.actions()) {
            if (btn.action().isPresent()
                    && btn.action().get() instanceof CustomAll custom
                    && ServerBrowserMod.MOD_ID.equals(custom.id().getNamespace())
                    && expectedPath.equals(custom.id().getPath())) {
                return btn;
            }
        }
        return null;
    }
}
