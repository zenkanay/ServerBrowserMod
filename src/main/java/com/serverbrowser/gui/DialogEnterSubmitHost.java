package com.serverbrowser.gui;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.dialog.Dialog;

/**
 * Mixin duck interface applied to DialogScreen on the client so ServerBrowser
 * dialogs can opt into Enter-key submission inside text inputs, optional auto-focus,
 * inline action buttons rendered next to inputs, and background custom actions.
 */
public interface DialogEnterSubmitHost {

    void serverbrowser$setEnterAction(Runnable action, boolean autoFocusEditBox);

    boolean serverbrowser$trySubmitOnEnter();

    boolean serverbrowser$shouldAutoFocusEditBox();

    Dialog serverbrowser$getDialog();

    void serverbrowser$markInlineAction(String actionPath);

    boolean serverbrowser$isInlineAction(String actionPath);

    void serverbrowser$sendBackgroundCustomAction(Identifier id, CompoundTag payload);
}
