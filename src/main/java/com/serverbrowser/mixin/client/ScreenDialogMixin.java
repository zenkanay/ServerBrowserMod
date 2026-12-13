package com.serverbrowser.mixin.client;

import com.serverbrowser.gui.DialogEnterSubmitHost;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Screen.class)
public abstract class ScreenDialogMixin {

    @Inject(method = "setInitialFocus()V", at = @At("TAIL"))
    private void onSetInitialFocus(CallbackInfo ci) {
        if ((Object) this instanceof DialogEnterSubmitHost host
                && host.serverbrowser$shouldAutoFocusEditBox()
                && (Object) this instanceof ContainerEventHandler root) {
            serverbrowser$focusFirstEditBox(root);
        }
    }

    @Inject(method = "keyPressed", at = @At("HEAD"), cancellable = true)
    private void onKeyPressed(KeyEvent event, CallbackInfoReturnable<Boolean> cir) {
        if (!((Object) this instanceof DialogEnterSubmitHost host)
                || !((Object) this instanceof ContainerEventHandler root)) {
            return;
        }
        if (event == null || !event.isConfirmation()
                || event.hasShiftDown() || event.hasControlDown() || event.hasAltDown()) {
            return;
        }
        if (serverbrowser$findDeepestFocused(root) instanceof EditBox && host.serverbrowser$trySubmitOnEnter()) {
            cir.setReturnValue(true);
        }
    }

    @Unique
    private static boolean serverbrowser$focusFirstEditBox(ContainerEventHandler container) {
        for (GuiEventListener child : container.children()) {
            if (child instanceof EditBox editBox) {
                container.setFocused(editBox);
                editBox.setFocused(true);
                return true;
            }
            if (child instanceof ContainerEventHandler nested && serverbrowser$focusFirstEditBox(nested)) {
                container.setFocused(nested);
                return true;
            }
        }
        return false;
    }

    @Unique
    private static GuiEventListener serverbrowser$findDeepestFocused(ContainerEventHandler root) {
        GuiEventListener focused = root.getFocused();
        while (focused instanceof ContainerEventHandler nested && nested.getFocused() != null) {
            focused = nested.getFocused();
        }
        return focused;
    }
}
