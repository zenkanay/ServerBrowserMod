package com.serverbrowser.client;

import com.serverbrowser.ServerBrowserMod;
import com.serverbrowser.gui.DialogEnterSubmitHost;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.dialog.action.Action;
import net.minecraft.server.dialog.input.NumberRangeInput;

/**
 * Custom client slider for the control panel volume seek bar that sends
 * throttled live volume updates while dragging and persists on release.
 */
public final class LiveVolumeSlider extends AbstractSliderButton implements Action.ValueGetter {

    private static final long DRAG_SEND_INTERVAL_MS = 60L;
    private static final Identifier LIVE_VOLUME_ACTION_ID =
        Identifier.fromNamespaceAndPath(ServerBrowserMod.MOD_ID, "gui/live_volume");

    private final NumberRangeInput input;
    private final int screenId;
    private final DialogEnterSubmitHost host;
    private int lastSentVolume;
    private long lastSendTimeMs;
    private boolean dirtySincePersist;
    private boolean handlingKeyPress;

    public LiveVolumeSlider(NumberRangeInput input, int screenId, DialogEnterSubmitHost host) {
        super(0, 0, input.width(), 20, Component.empty(), input.rangeInfo().initialSliderValue());
        this.input = input;
        this.screenId = screenId;
        this.host = host;
        this.lastSentVolume = currentVolume();
        this.updateMessage();
    }

    @Override
    protected void updateMessage() {
        this.setMessage(this.input.computeLabel(Integer.toString(currentVolume())));
    }

    @Override
    protected void applyValue() {
        int vol = currentVolume();
        if (vol == this.lastSentVolume) {
            return;
        }
        this.dirtySincePersist = true;
        if (this.handlingKeyPress) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - this.lastSendTimeMs >= DRAG_SEND_INTERVAL_MS) {
            sendVolumeUpdate(vol, false);
        }
    }

    @Override
    public void onRelease(MouseButtonEvent event) {
        super.onRelease(event);
        int vol = currentVolume();
        if (this.dirtySincePersist || vol != this.lastSentVolume) {
            sendVolumeUpdate(vol, true);
        }
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        boolean handled;
        this.handlingKeyPress = true;
        try {
            handled = super.keyPressed(event);
        } finally {
            this.handlingKeyPress = false;
        }
        int vol = currentVolume();
        if (handled && (this.dirtySincePersist || vol != this.lastSentVolume)) {
            sendVolumeUpdate(vol, true);
        }
        return handled;
    }

    @Override
    public String asTemplateSubstitution() {
        return Integer.toString(currentVolume());
    }

    @Override
    public Tag asTag() {
        return FloatTag.valueOf((float) currentVolume());
    }

    private int currentVolume() {
        return Math.round(this.input.rangeInfo().computeScaledValue((float) this.value));
    }

    private void sendVolumeUpdate(int volume, boolean persist) {
        if (this.host == null) {
            return;
        }
        CompoundTag payload = new CompoundTag();
        payload.putInt("screen_id", this.screenId);
        payload.putInt("volume", volume);
        payload.putBoolean("persist", persist);
        this.host.serverbrowser$sendBackgroundCustomAction(LIVE_VOLUME_ACTION_ID, payload);
        this.lastSentVolume = volume;
        this.lastSendTimeMs = System.currentTimeMillis();
        if (persist) {
            this.dirtySincePersist = false;
        }
    }
}
