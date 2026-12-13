package com.serverbrowser.mixin;

import com.serverbrowser.display.DisplayManager;
import com.serverbrowser.gui.BrowserDialogGui;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerGamePacketListenerImpl.class)
public class ServerGamePacketListenerImplMixin {

    @Shadow
    public ServerPlayer player;

    /**
     * 遠くから何もない空中を左クリックした時のパンチパケット（ServerboundPunchPacket）を捕捉。
     * TAIL に注入することで PacketUtils.ensureRunningOnSameThread 後のサーバーメインスレッド上で安全に実行する。
     */
    @Inject(method = "handlePunch", at = @At("TAIL"))
    private void onHandlePunch(net.minecraft.network.protocol.game.ServerboundPunchPacket packet, CallbackInfo ci) {
        if (player != null && DisplayManager.getInstance().isHoldingRemoteWand(player)) {
            DisplayManager.getInstance().queueSwing(player);
        }
    }

    /**
     * リモコン棒を持った状態でオフハンド切替キー（デフォルト F キー）を押した時、
     * アイテム持ち替えをキャンセルして公式 Dialog GUI メニューを開く。
     */
    @Inject(
        method = "handlePlayerAction",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V",
            shift = At.Shift.AFTER
        ),
        cancellable = true
    )
    private void onHandlePlayerAction(ServerboundPlayerActionPacket packet, CallbackInfo ci) {
        if (packet.getAction() == ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND
                && player != null
                && DisplayManager.getInstance().isHoldingRemoteWand(player)) {
            BrowserDialogGui.openForPlayer(player);
            player.inventoryMenu.sendAllDataToRemote();
            ci.cancel();
        }
    }
}
