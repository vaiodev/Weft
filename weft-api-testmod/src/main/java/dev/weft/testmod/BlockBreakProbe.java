package dev.weft.testmod;

import dev.weft.api.interaction.BlockBreakEvents;
import dev.weft.api.lifecycle.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.SignBlockEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

public final class BlockBreakProbe {
    public static final boolean SMOKE = "1".equals(System.getenv("WEFT_TEST_BLOCK_BREAK"));
    public static final String SIGN_TEXT = "Weft block break probe";
    private static volatile ClientProbe clientProbe;

    private BlockBreakProbe() {}

    static void register() {
        // These two listeners are all a mod needs to protect waxed signs and observe other sign breaks.
        BlockBreakEvents.BEFORE.register(context -> {
            if (!(context.blockEntity() instanceof SignBlockEntity sign) || !sign.isWaxed()) return true;
            TestMod.LOGGER.info("[Weft Test] BlockBreak vetoed waxed sign at {}", context.pos().toShortString());
            return false;
        });
        BlockBreakEvents.AFTER.register(context -> {
            if (context.blockEntity() instanceof SignBlockEntity) {
                TestMod.LOGGER.info("[Weft Test] BlockBreak AFTER (sign) at {}", context.pos().toShortString());
            }
        });

        if (SMOKE) ServerLifecycleEvents.STOPPING.register(server -> clientProbe = null);
    }

    public static ClientProbe clientProbe() { return clientProbe; }

    public record ClientProbe(BlockPos pos, Runnable finishOnServer) {}

    public static void runSmoke(ServerPlayer player, BlockPos pos) {
        check(player != null, "block-break smoke needs the joined local player");
        var level = player.level();
        var support = pos.below();
        var original = level.getBlockState(pos);
        var originalSupport = level.getBlockState(support);
        check(!level.isOutsideBuildHeight(pos) && original.isAir() && originalSupport.isAir(),
                "block-break smoke needs open space next to the saved player");
        var mode = player.gameMode.getGameModeForPlayer();
        var held = player.getMainHandItem();
        Runnable restore = () -> {
            level.setBlockAndUpdate(pos, original);
            level.setBlockAndUpdate(support, originalSupport);
            player.setGameMode(mode);
        };
        boolean waitingForClient = false;
        try {
            level.setBlockAndUpdate(support, Blocks.STONE.defaultBlockState());
            player.setGameMode(GameType.SURVIVAL);
            var tool = new ItemStack(Items.IRON_PICKAXE);
            player.setItemInHand(InteractionHand.MAIN_HAND, tool);
            level.setBlockAndUpdate(pos, Blocks.GLASS.defaultBlockState());
            expectRemoval(player, pos, () -> tool.getDamageValue() == 1);

            player.setGameMode(GameType.CREATIVE);
            level.setBlockAndUpdate(pos, Blocks.WATER.defaultBlockState());
            try (var after = BlockBreakEvents.AFTER.listen(ignored -> {
                throw new IllegalStateException("BlockBreak AFTER on unchanged water");
            })) {
                check(player.gameMode.destroyBlock(pos) && level.getBlockState(pos).is(Blocks.WATER),
                        "expected vanilla to handle the attempt but leave water unchanged");
            }

            placeSign(level, pos);
            expectRemoval(player, pos, () -> true);
            var sign = placeSign(level, pos);
            sign.setText(sign.getFrontText().setMessage(0, Component.literal(SIGN_TEXT)), true);
            sign.setWaxed(true);
            clientProbe = new ClientProbe(pos, () -> {
                try {
                    check(level.getBlockEntity(pos) == sign && !sign.isRemoved(), "veto removed the server's sign");
                } finally {
                    clientProbe = null;
                    restore.run();
                }
                TestMod.LOGGER.info("[Weft Test] BlockBreak smoke passed");
            });
            waitingForClient = true;
            TestMod.LOGGER.info("[Weft Test] BlockBreak prepared waxed sign at {}", pos.toShortString());
        } finally {
            player.setItemInHand(InteractionHand.MAIN_HAND, held);
            if (!waitingForClient) restore.run();
        }
    }

    private static SignBlockEntity placeSign(ServerLevel level, BlockPos pos) {
        level.setBlockAndUpdate(pos, Blocks.OAK_SIGN.defaultBlockState());
        return (SignBlockEntity) level.getBlockEntity(pos);
    }

    private static void expectRemoval(ServerPlayer player, BlockPos pos, BooleanSupplier afterVanilla) {
        var level = player.level();
        var state = level.getBlockState(pos);
        var entity = level.getBlockEntity(pos);
        List<BlockBreakEvents.Context> calls = new ArrayList<>();
        try (var before = BlockBreakEvents.BEFORE.listen(context -> {
            check(level.getServer().isSameThread() && context.player() == player && context.level() == level
                    && context.pos().equals(pos) && context.state() == state && context.blockEntity() == entity
                    && level.getBlockState(pos) == state, "wrong BlockBreak BEFORE context");
            calls.add(context);
            return true;
        }); var after = BlockBreakEvents.AFTER.listen(context -> {
            check(calls.size() == 1 && calls.getFirst() == context && level.getBlockState(pos).isAir()
                    && (entity == null || entity.isRemoved()) && afterVanilla.getAsBoolean(), "wrong BlockBreak AFTER context or timing");
            calls.add(context);
        })) {
            check(player.gameMode.destroyBlock(pos) && calls.size() == 2, "missing block-break notification");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
