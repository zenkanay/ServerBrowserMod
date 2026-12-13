package com.serverbrowser.mixin.client;

import com.serverbrowser.gui.DialogEnterSubmitHost;
import net.minecraft.client.gui.screens.dialog.DialogConnectionAccess;
import net.minecraft.client.gui.screens.dialog.DialogScreen;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.dialog.Dialog;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

@Mixin(DialogScreen.class)
public abstract class DialogScreenMixin implements DialogEnterSubmitHost {

    @Shadow
    @Final
    private Dialog dialog;

    @Shadow
    @Final
    private DialogConnectionAccess connectionAccess;

    @Unique
    private Runnable serverbrowser$enterAction;

    @Unique
    private boolean serverbrowser$autoFocusEditBox;

    @Unique
    private final Set<String> serverbrowser$inlineActions = new HashSet<>();

    @Inject(method = "init", at = @At("HEAD"))
    private void onDialogInitHead(CallbackInfo ci) {
        this.serverbrowser$enterAction = null;
        this.serverbrowser$autoFocusEditBox = false;
        this.serverbrowser$inlineActions.clear();
    }

    @Override
    public void serverbrowser$setEnterAction(Runnable action, boolean autoFocusEditBox) {
        this.serverbrowser$enterAction = action;
        this.serverbrowser$autoFocusEditBox = autoFocusEditBox;
    }

    @Override
    public boolean serverbrowser$trySubmitOnEnter() {
        Runnable action = this.serverbrowser$enterAction;
        if (action == null) {
            return false;
        }
        action.run();
        return true;
    }

    @Override
    public boolean serverbrowser$shouldAutoFocusEditBox() {
        return this.serverbrowser$autoFocusEditBox;
    }

    @Override
    public Dialog serverbrowser$getDialog() {
        return this.dialog;
    }

    @Override
    public void serverbrowser$markInlineAction(String actionPath) {
        if (actionPath != null) {
            this.serverbrowser$inlineActions.add(actionPath);
        }
    }

    @Override
    public boolean serverbrowser$isInlineAction(String actionPath) {
        return actionPath != null && this.serverbrowser$inlineActions.contains(actionPath);
    }

    @Override
    public void serverbrowser$sendBackgroundCustomAction(Identifier id, CompoundTag payload) {
        if (this.connectionAccess != null && id != null) {
            this.connectionAccess.sendCustomAction(id, Optional.ofNullable(payload));
        }
    }
}
