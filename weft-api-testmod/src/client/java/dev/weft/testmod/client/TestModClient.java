package dev.weft.testmod.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.weft.api.ClientModInitializer;
import dev.weft.api.client.HudRenderCallback;
import dev.weft.api.client.KeyMappingHelper;
import dev.weft.api.client.ScreenEvents;
import dev.weft.api.lifecycle.ClientLifecycleEvents;
import dev.weft.api.lifecycle.ClientTickEvents;
import dev.weft.api.loader.ModContext;
import dev.weft.api.networking.ClientPlayNetworking;
import dev.weft.api.player.ClientPlayConnectionEvents;
import dev.weft.testmod.BlockBreakProbe;
import dev.weft.testmod.ReloadProbe;
import dev.weft.testmod.TestMod;
import dev.weft.testmod.TestPayloads;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.PackType;
import org.lwjgl.glfw.GLFW;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class TestModClient implements ClientModInitializer {
    private int sequence;
    private long pongUntil;
    private ClientPacketListener pongConnection;

    @Override public void onInitializeClient() {
        var context = ModContext.current();
        if (context.phase() != ModContext.Phase.CLIENT || !context.modId().equals(TestMod.ID)) {
            throw new IllegalStateException("Wrong client mod context: " + context.mod());
        }
        var category = KeyMappingHelper.registerCategory(TestMod.id("controls"));
        var pingKey = KeyMappingHelper.register(TestMod.id("ping"), InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, category);
        ReloadProbe.register(PackType.CLIENT_RESOURCES, TestMod.id("lang/de_de.json"), TestMod.id("lang/en_us.json"),
                TestMod.id("items/ruby.json"), TestMod.id("models/item/ruby.json"), TestMod.id("textures/item/ruby.png"));
        ClientLifecycleEvents.CLIENT_STARTED.register(client -> TestMod.LOGGER.info("[Weft Test] CLIENT_STARTED"));
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> TestMod.LOGGER.info("[Weft Test] CLIENT_STOPPING"));
        var levelTick = new AtomicBoolean();
        ClientTickEvents.END_LEVEL_TICK.register(level -> TestMod.logFirst(levelTick, "END_CLIENT_LEVEL_TICK"));
        if (BlockBreakProbe.SMOKE) ClientTickEvents.END_CLIENT_TICK.register(new ClientBlockBreakProbe()::tick);
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (pingKey.consumeClick()) {
                if (client.player == null) continue;
                if (!ClientPlayNetworking.canSend(TestPayloads.Ping.TYPE)) {
                    TestMod.LOGGER.info("[Weft Test] Server did not advertise testmod:ping");
                    continue;
                }
                if (ClientPlayNetworking.canSend(TestPayloads.ThreadProbe.TYPE)) ClientPlayNetworking.send(new TestPayloads.ThreadProbe());
                ClientPlayNetworking.send(new TestPayloads.Ping(++sequence));
            }
        });

        ClientPlayNetworking.registerGlobalReceiver(TestPayloads.Pong.TYPE, (pong, client) -> {
            if (!client.isSameThread()) throw new IllegalStateException("Pong was dispatched off the client thread");
            pongConnection = client.getConnection();
            pongUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            TestMod.LOGGER.info("[Weft Test] S2C pong {} on {} (HUD: 3 s)", pong.sequence(), Thread.currentThread().getName());
        });
        ClientPlayNetworking.receive(TestMod.reply, (pulse, client) -> {
            if (!client.isSameThread()) throw new IllegalStateException("Record handled off the client thread");
            TestMod.LOGGER.info("[Weft Test] record round trip {} on {}", pulse.value(), Thread.currentThread().getName());
        });
        ClientPlayConnectionEvents.JOIN.listen((handler, client) ->
                ClientPlayNetworking.send(TestMod.request, new TestMod.Pulse(TestMod.intensity())));
        HudRenderCallback.EVENT.register((graphics, delta) -> {
            var client = Minecraft.getInstance();
            if (client.player == null || client.getConnection() != pongConnection || pongUntil - System.nanoTime() <= 0) return;
            graphics.centeredText(client.font, Component.translatable("hud.testmod.pong"), graphics.guiWidth() / 2, 12, 0xfff68cd1);
        });
        ScreenEvents.AFTER_INIT.register((screen, width, height) -> {
            if (screen instanceof TitleScreen) {
                ScreenEvents.addWidget(screen, Button.builder(Component.translatable("screen.testmod.probe"),
                                button -> TestMod.LOGGER.info("[Weft Test] Title-screen widget clicked"))
                        .bounds(6, 6, 105, 20).build());
                TestMod.LOGGER.info("[Weft Test] title widget installed");
            }
        });
    }
}
