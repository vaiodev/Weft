package dev.weft.api.interaction;

import dev.weft.api.event.Event;
import dev.weft.api.event.EventFactory;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * Player block breaks on the logical server thread, including in single-player.
 * Unlike {@link AttackBlockCallback}, these events track the actual break, not the start of mining.
 * They do not cover explosions, commands such as {@code /setblock}, or other world edits.
 */
public final class BlockBreakEvents {
    /**
     * Before a non-air block is broken, after vanilla's checks. The first {@code false} vetoes the
     * break without drops, tool damage or an {@link #AFTER} notification. {@code true} allows the
     * next listener or vanilla to run; it cannot override a veto or force the break. Listeners
     * should not replace the target block here.
     */
    public static final Event<Before> BEFORE = EventFactory.createArrayBacked(Before.class, listeners -> context -> {
        for (var listener : listeners) {
            if (!listener.allowBreak(context)) return false;
        }
        return true;
    });

    /**
     * After a successful removal and vanilla's handling of tools, drops and statistics, if applicable.
     * Runs for creative breaks too. The context still describes the original block, not its replacement
     * (for example water from a waterlogged block).
     */
    public static final Event<After> AFTER = EventFactory.createArrayBacked(After.class, listeners -> context -> {
        for (var listener : listeners) listener.afterBreak(context);
    });

    private BlockBreakEvents() {}

    /**
     * The original block and the player breaking it. The same context is used before and after a break.
     *
     * @param player the player breaking the block
     * @param level the logical server level
     * @param pos an immutable copy of the block position
     * @param state the original block state
     * @param blockEntity the original block entity, or {@code null}; a live reference, not a snapshot
     *                    (by {@link #AFTER} it may already be removed)
     */
    public record Context(ServerPlayer player, ServerLevel level, BlockPos pos, BlockState state,
                          @Nullable BlockEntity blockEntity) {
        public Context {
            pos = pos.immutable();
        }
    }

    /** Decides whether to let a block break proceed. */
    @FunctionalInterface public interface Before {
        /** Returns {@code false} to veto or {@code true} to continue. */
        boolean allowBreak(Context context);
    }

    /** Observes a successful block break. */
    @FunctionalInterface public interface After {
        /** Receives the original block's context after vanilla processed the break. */
        void afterBreak(Context context);
    }
}
