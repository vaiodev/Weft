package dev.weft.impl.interaction;

import net.minecraft.world.level.block.entity.BlockEntity;

public interface BlockBreakSync {
    void weft$resendBlockEntityAfterAck(BlockEntity blockEntity);
}
