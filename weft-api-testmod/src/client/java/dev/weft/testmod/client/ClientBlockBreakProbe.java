package dev.weft.testmod.client;

import dev.weft.testmod.BlockBreakProbe;
import dev.weft.testmod.TestMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.SignBlockEntity;

final class ClientBlockBreakProbe {
    private enum Step { SETUP, BREAK, VERIFY, DONE }

    private ClientLevel previousLevel;
    private Step step = Step.SETUP;

    void tick(Minecraft client) {
        var server = client.getSingleplayerServer();
        var level = client.level;
        if (level != previousLevel) {
            previousLevel = level;
            step = Step.SETUP;
        }
        if (server == null || level == null || client.gameMode == null || client.player == null || step == Step.DONE) return;

        if (step == Step.SETUP) {
            // The server ignores mining packets until the client has reported that the world is ready.
            var connection = client.getConnection();
            if (connection == null || !connection.hasClientLoaded()) return;
            // Don't place the sign until the client is tracking the chunk and can receive its update.
            var pos = client.player.blockPosition().above(2).east(2);
            var chunk = ChunkPos.containing(pos);
            if (level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null) return;
            var id = client.player.getUUID();
            server.execute(() -> BlockBreakProbe.runSmoke(server.getPlayerList().getPlayer(id), pos));
            step = Step.BREAK;
            return;
        }

        var probe = BlockBreakProbe.clientProbe();
        if (probe == null || !client.player.isCreative()) return;
        var pos = probe.pos();
        if (!(level.getBlockEntity(pos) instanceof SignBlockEntity sign) || !sign.isWaxed()
                || !BlockBreakProbe.SIGN_TEXT.equals(sign.getFrontText().getMessage(0, false).getString())) return;

        if (step == Step.BREAK) {
            if (!client.gameMode.startDestroyBlock(pos, Direction.UP) || !level.isEmptyBlock(pos)
                    || level.getBlockEntity(pos) != null) {
                throw new IllegalStateException("Client did not predict removal of the waxed sign");
            }
            step = Step.VERIFY;
            TestMod.LOGGER.info("[Weft Test] BlockBreak client predicted removal");
        } else {
            step = Step.DONE;
            TestMod.LOGGER.info("[Weft Test] BlockBreak client prediction restored sign text and wax");
            server.execute(probe.finishOnServer());
        }
    }
}
