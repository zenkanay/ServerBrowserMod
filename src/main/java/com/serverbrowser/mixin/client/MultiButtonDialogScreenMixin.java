package com.serverbrowser.mixin.client;

import com.serverbrowser.ServerBrowserMod;
import com.serverbrowser.gui.DialogEnterSubmitHost;
import net.minecraft.client.gui.screens.dialog.DialogConnectionAccess;
import net.minecraft.client.gui.screens.dialog.MultiButtonDialogScreen;
import net.minecraft.server.dialog.ActionButton;
import net.minecraft.server.dialog.MultiActionDialog;
import net.minecraft.server.dialog.action.CustomAll;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.stream.Stream;

@Mixin(MultiButtonDialogScreen.class)
public class MultiButtonDialogScreenMixin {

    @Inject(
        method = "createListActions(Lnet/minecraft/server/dialog/MultiActionDialog;Lnet/minecraft/client/gui/screens/dialog/DialogConnectionAccess;)Ljava/util/stream/Stream;",
        at = @At("RETURN"),
        cancellable = true
    )
    private void onCreateListActions(
            MultiActionDialog dialog,
            DialogConnectionAccess connectionAccess,
            CallbackInfoReturnable<Stream<ActionButton>> cir) {
        if (!((Object) this instanceof DialogEnterSubmitHost host)) {
            return;
        }
        Stream<ActionButton> filtered = cir.getReturnValue().filter(btn -> {
            if (btn.action().isPresent()
                    && btn.action().get() instanceof CustomAll custom
                    && ServerBrowserMod.MOD_ID.equals(custom.id().getNamespace())) {
                return !host.serverbrowser$isInlineAction(custom.id().getPath());
            }
            return true;
        });
        cir.setReturnValue(filtered);
    }
}
