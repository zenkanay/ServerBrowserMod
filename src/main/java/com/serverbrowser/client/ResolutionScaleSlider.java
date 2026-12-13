package com.serverbrowser.client;

import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.dialog.action.Action;
import net.minecraft.server.dialog.input.NumberRangeInput;

import java.util.Locale;

/**
 * Custom client slider for the Resolution Scale setting that shows both the
 * multiplier and the live pixel resolution (width x height px) as the user drags.
 */
public final class ResolutionScaleSlider extends AbstractSliderButton implements Action.ValueGetter {

    private final NumberRangeInput input;
    private final int basePixelWidth;
    private final int basePixelHeight;

    public ResolutionScaleSlider(NumberRangeInput input, int basePixelWidth, int basePixelHeight) {
        super(0, 0, input.width(), 20, Component.empty(), input.rangeInfo().initialSliderValue());
        this.input = input;
        this.basePixelWidth = basePixelWidth;
        this.basePixelHeight = basePixelHeight;
        this.updateMessage();
    }

    @Override
    protected void updateMessage() {
        float scale = currentScaledValue();
        int renderW = Math.max(16, Math.min(16384, (int) Math.round(this.basePixelWidth * (double) scale)));
        int renderH = Math.max(16, Math.min(16384, (int) Math.round(this.basePixelHeight * (double) scale)));
        this.setMessage(this.input.computeLabel(
            String.format(Locale.ROOT, "%.2fx (%dx%d px)", scale, renderW, renderH)
        ));
    }

    @Override
    protected void applyValue() {
    }

    @Override
    public String asTemplateSubstitution() {
        float v = currentScaledValue();
        int iv = (int) v;
        return ((float) iv == v) ? Integer.toString(iv) : Float.toString(v);
    }

    @Override
    public Tag asTag() {
        return FloatTag.valueOf(currentScaledValue());
    }

    private float currentScaledValue() {
        return this.input.rangeInfo().computeScaledValue((float) this.value);
    }
}
