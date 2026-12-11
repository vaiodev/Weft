package dev.weft.api.interaction;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class BlockBreakEventsTest {
    @Test void beforeAllowsByDefaultAndStopsAtTheFirstVeto() {
        var event = BlockBreakEvents.BEFORE;
        var context = context(BlockPos.ZERO);
        List<String> calls = new ArrayList<>();
        assertTrue(event.invoker().allowBreak(context));
        try (var later = event.listen(-10, ignored -> record(calls, "later", true));
             var veto = event.listen(ignored -> record(calls, "veto", false));
             var first = event.listen(10, ignored -> record(calls, "first", true))) {
            assertFalse(event.invoker().allowBreak(context));
            assertEquals(List.of("first", "veto"), calls);
            veto.close();
            calls.clear();
            assertTrue(event.invoker().allowBreak(context));
            assertEquals(List.of("first", "later"), calls);
        }
    }

    @Test void afterDeliversTheSameContextToEachListener() {
        var event = BlockBreakEvents.AFTER;
        var mutable = new BlockPos.MutableBlockPos(1, 2, 3);
        var context = context(mutable);
        mutable.set(4, 5, 6);
        assertEquals(new BlockPos(1, 2, 3), context.pos());
        List<BlockBreakEvents.Context> calls = new ArrayList<>();
        try (var first = event.listen(calls::add);
             var second = event.listen(calls::add)) {
            event.invoker().afterBreak(context);
            assertEquals(2, calls.size());
            calls.forEach(received -> assertSame(context, received));
        }
    }

    // These tests exercise dispatch and position copying without starting a Minecraft server.
    private static BlockBreakEvents.Context context(BlockPos pos) {
        return new BlockBreakEvents.Context(null, null, pos, null, null);
    }

    private static boolean record(List<String> calls, String name, boolean result) {
        calls.add(name);
        return result;
    }
}
