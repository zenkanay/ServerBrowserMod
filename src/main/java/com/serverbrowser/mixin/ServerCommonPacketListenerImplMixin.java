package com.serverbrowser.mixin;

import com.serverbrowser.ServerBrowserMod;
import com.serverbrowser.gui.BrowserDialogGui;
import net.minecraft.network.protocol.common.ServerboundCustomClickActionPacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerCommonPacketListenerImpl.class)
public class ServerCommonPacketListenerImplMixin {

    /**
     * バニラ 26.3 の Dialog GUI ボタン押下（ServerboundCustomClickActionPacket）を捕捉する。
     * TAIL に注入することで PacketUtils.ensureRunningOnSameThread 後のメインスレッド上で安全に処理する。
     */
    @Inject(method = "handleCustomClickAction", at = @At("TAIL"))
    private void onHandleCustomClickAction(ServerboundCustomClickActionPacket packet, CallbackInfo ci) {
        if ((Object) this instanceof ServerGamePacketListenerImpl gameListener
                && packet.id().getNamespace().equals(ServerBrowserMod.MOD_ID)) {
            BrowserDialogGui.handleCustomAction(gameListener.player, packet.id(), packet.payload());
        }
    }
}
