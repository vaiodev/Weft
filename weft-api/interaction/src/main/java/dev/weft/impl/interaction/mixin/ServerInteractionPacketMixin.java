package dev.weft.impl.interaction.mixin;

import dev.weft.api.interaction.AttackEntityCallback;
import dev.weft.impl.interaction.BlockBreakSync;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.LinkedHashSet;
import java.util.Set;

// VERIFY: javap -classpath "$server" -p -c -s net.minecraft.server.network.ServerGamePacketListenerImpl
@Mixin(value = ServerGamePacketListenerImpl.class, remap = false)
abstract class ServerInteractionPacketMixin implements BlockBreakSync {
    @Shadow public ServerPlayer player;
    @Unique private Set<BlockEntity> weft$blockEntityCorrections;

    @Redirect(method = "handleAttack(Lnet/minecraft/network/protocol/game/ServerboundAttackPacket;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerPlayer;attack(Lnet/minecraft/world/entity/Entity;)V"), require = 1)
    private void weft$attackEntity(ServerPlayer player, Entity target) {
        if (AttackEntityCallback.EVENT.invoker().attack(player, player.level(), target) instanceof InteractionResult.Pass) {
            player.attack(target);
        }
    }

    @Override
    public void weft$resendBlockEntityAfterAck(BlockEntity blockEntity) {
        if (weft$blockEntityCorrections == null) weft$blockEntityCorrections = new LinkedHashSet<>();
        weft$blockEntityCorrections.add(blockEntity);
    }

    // The acknowledgement restores the client's predicted block state. Sending data sooner
    // would lose it if the client had already discarded the block entity.
    @Inject(method = "tick()V", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;isPaused()Z", ordinal = 0), require = 1)
    private void weft$flushBlockEntityCorrections(CallbackInfo callback) {
        var corrections = weft$blockEntityCorrections;
        if (corrections == null) return;
        weft$blockEntityCorrections = null;
        for (var entity : corrections) {
            if (entity.isRemoved() || entity.getLevel() != player.level()) continue;
            var packet = entity.getUpdatePacket();
            if (packet != null) player.connection.send(packet);
        }
    }
}
