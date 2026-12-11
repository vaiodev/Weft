package dev.weft.impl.interaction.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import dev.weft.api.interaction.AttackBlockCallback;
import dev.weft.api.interaction.BlockBreakEvents;
import dev.weft.api.interaction.UseBlockCallback;
import dev.weft.api.interaction.UseItemCallback;
import dev.weft.impl.interaction.BlockBreakSync;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.GameMasterBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// VERIFY: javap -classpath "$server" -p -c -s net.minecraft.server.level.ServerPlayerGameMode net.minecraft.server.network.ServerGamePacketListenerImpl
@Mixin(value = ServerPlayerGameMode.class, remap = false)
abstract class ServerPlayerGameModeMixin {
    @Shadow @Final protected ServerPlayer player;
    @Shadow protected ServerLevel level;
    @Shadow private GameType gameModeForPlayer;

    // The packet listener has checked the hit, range, protection and world border. This anchor is
    // after the disabled-block and spectator returns, before either hand or block is used.
    @Inject(method = "useItemOn(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerPlayer;getMainHandItem()Lnet/minecraft/world/item/ItemStack;"),
            cancellable = true, require = 1)
    private void weft$useBlock(ServerPlayer user, Level world, ItemStack stack, InteractionHand hand, BlockHitResult hit,
                               CallbackInfoReturnable<InteractionResult> callback) {
        var result = UseBlockCallback.EVENT.invoker().use(user, world, hand, hit);
        if (!(result instanceof InteractionResult.Pass)) callback.setReturnValue(result);
    }

    // Keep vanilla's held-item replacement and inventory synchronization after the result.
    @Redirect(method = "useItem(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/ItemStack;use(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;"), require = 1)
    private InteractionResult weft$useItem(ItemStack stack, Level world, Player user, InteractionHand hand) {
        var result = UseItemCallback.EVENT.invoker().use(user, world, hand);
        return result instanceof InteractionResult.Pass ? stack.use(world, user, hand) : result;
    }

    @Inject(method = "handleBlockBreakAction(Lnet/minecraft/core/BlockPos;Lnet/minecraft/network/protocol/game/ServerboundPlayerActionPacket$Action;Lnet/minecraft/core/Direction;II)V",
            at = {
                    @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerPlayerGameMode;destroyAndAck(Lnet/minecraft/core/BlockPos;ILjava/lang/String;)V", ordinal = 0),
                    @At(value = "FIELD", target = "Lnet/minecraft/server/level/ServerPlayerGameMode;destroyProgressStart:I", opcode = Opcodes.PUTFIELD)
            }, cancellable = true, require = 2)
    private void weft$attackBlock(BlockPos pos, ServerboundPlayerActionPacket.Action action, Direction face, int maxY, int sequence,
                                  CallbackInfo callback) {
        if (weft$mayAttack(pos) && !(AttackBlockCallback.EVENT.invoker().attack(player, level, pos, face) instanceof InteractionResult.Pass)) {
            // The outer packet handler still acknowledges the sequence. Correct any client prediction.
            player.connection.send(new ClientboundBlockUpdatePacket(pos, level.getBlockState(pos)));
            callback.cancel();
        }
    }

    @Inject(method = "destroyBlock(Lnet/minecraft/core/BlockPos;)Z",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/Block;playerWillDestroy(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/entity/player/Player;)Lnet/minecraft/world/level/block/state/BlockState;"),
            cancellable = true, require = 1)
    private void weft$beforeBlockBreak(BlockPos pos, CallbackInfoReturnable<Boolean> callback,
                                      @Local BlockState state, @Local BlockEntity blockEntity,
                                      @Share("blockBreak") LocalRef<BlockBreakEvents.Context> attempt) {
        if (state.isAir()) return;
        var context = new BlockBreakEvents.Context(player, level, pos, state, blockEntity);
        if (BlockBreakEvents.BEFORE.invoker().allowBreak(context)) {
            attempt.set(context);
        } else {
            // Delayed mining can call destroyBlock directly, without destroyAndAck's block update.
            var connection = player.connection;
            if (connection != null) {
                connection.send(new ClientboundBlockUpdatePacket(context.pos(), level.getBlockState(pos)));
                var currentEntity = level.getBlockEntity(pos);
                if (currentEntity != null) ((BlockBreakSync) connection).weft$resendBlockEntityAfterAck(currentEntity);
            }
            callback.setReturnValue(false);
        }
    }

    // Both the no-drops and survival returns can return true even if removeBlock returned false.
    @Inject(method = "destroyBlock(Lnet/minecraft/core/BlockPos;)Z", at = @At("RETURN"),
            slice = @Slice(from = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;removeBlock(Lnet/minecraft/core/BlockPos;Z)Z")),
            require = 2)
    private void weft$afterBlockBreak(CallbackInfoReturnable<Boolean> callback, @Local(index = 5) boolean changed,
                                     @Share("blockBreak") LocalRef<BlockBreakEvents.Context> attempt) {
        var context = attempt.get();
        if (changed && context != null) BlockBreakEvents.AFTER.invoker().afterBreak(context);
    }

    @Unique
    private boolean weft$mayAttack(BlockPos pos) {
        if (player.isSpectator() || pos.getY() < level.getMinY() || player.blockActionRestricted(level, pos, gameModeForPlayer)) return false;
        var state = level.getBlockState(pos);
        return !state.isAir() && (!(state.getBlock() instanceof GameMasterBlock) || player.canUseGameMasterBlocks())
                && player.getMainHandItem().canDestroyBlock(state, level, pos, player);
    }
}
