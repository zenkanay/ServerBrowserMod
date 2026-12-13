package com.serverbrowser.mixin;

import net.minecraft.world.entity.decoration.ItemFrame;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ItemFrame.class)
public interface ItemFrameAccessor {

    @Accessor("fixed")
    void serverbrowser$setFixed(boolean fixed);

    @Accessor("dropChance")
    void serverbrowser$setDropChance(float dropChance);
}
