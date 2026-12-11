package dev.weft.testmod;

import com.mojang.logging.LogUtils;
import com.mojang.serialization.Codec;
import dev.weft.api.command.CommandRegistrationCallback;
import dev.weft.api.config.ConfigFile;
import dev.weft.api.event.Event;
import dev.weft.api.event.ListenerHandle;
import dev.weft.api.interaction.AttackBlockCallback;
import dev.weft.api.interaction.AttackEntityCallback;
import dev.weft.api.interaction.UseBlockCallback;
import dev.weft.api.interaction.UseItemCallback;
import dev.weft.api.itemgroup.ItemGroupBuilder;
import dev.weft.api.itemgroup.ItemTabs;
import dev.weft.api.itemgroup.ModItems;
import dev.weft.api.lifecycle.ServerLifecycleEvents;
import dev.weft.api.lifecycle.ServerTickEvents;
import dev.weft.api.loader.ContextualModInitializer;
import dev.weft.api.loader.ModContext;
import dev.weft.api.networking.DispatchThread;
import dev.weft.api.networking.PayloadTypeRegistry;
import dev.weft.api.networking.RecordPayload;
import dev.weft.api.networking.ServerPlayNetworking;
import dev.weft.api.registry.RegistryHelper;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.packs.PackType;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.LootTable;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class TestMod implements ContextualModInitializer {
    public static final String ID = "testmod";
    public static final Logger LOGGER = LogUtils.getLogger();
    private static final ResourceKey<Recipe<?>> RECIPE = ResourceKey.create(Registries.RECIPE, id("ruby"));
    private static final ResourceKey<LootTable> LOOT = ResourceKey.create(Registries.LOOT_TABLE, id("ruby"));
    private static final TagKey<Item> RUBIES = TagKey.create(Registries.ITEM, id("rubies"));
    public static Item ruby;
    public static RecordPayload.ToServer<Pulse> request;
    public static RecordPayload.ToClient<Pulse> reply;
    private static ConfigFile<Settings> settings;
    private static Block probeBlock;
    private static BlockEntityType<ProbeBlockEntity> probeBlockEntity;
    private static EntityType<Marker> probeMarker;
    private static SoundEvent transmuteSound;

    public record Pulse(int value) {}
    private record Settings(int intensity) {}

    public static int intensity() { return settings.get().intensity(); }

    public static Identifier id(String path) { return Identifier.fromNamespaceAndPath(ID, path); }

    @Override public void onInitialize(ModContext context) {
        if (!context.modId().equals(ID) || context.phase() != ModContext.Phase.MAIN || !context.id("ruby").equals(id("ruby"))) {
            throw new IllegalStateException("Wrong mod context: " + context.mod());
        }
        ruby = ModItems.register(context, "ruby", ItemTabs.INGREDIENTS, "Ruby");
        probeBlock = RegistryHelper.registerBlock(ID, "probe", ProbeBlock::new, BlockBehaviour.Properties.of().strength(1));
        probeBlockEntity = RegistryHelper.registerBlockEntityType(ID, "probe", ProbeBlockEntity::new, probeBlock);
        probeMarker = RegistryHelper.registerEntityType(ID, "probe_marker",
                EntityType.Builder.of(Marker::new, MobCategory.MISC).sized(0, 0).clientTrackingRange(0).noSave().noSummon().noLootTable());
        transmuteSound = RegistryHelper.registerSoundEvent(ID, "transmute");
        checkBlockEntityRegistration();

        ItemGroupBuilder.create(ID, "weft_test").title(Component.translatable("itemGroup.testmod.weft_test"))
                .icon(() -> new ItemStack(ruby)).displayItems((parameters, entries) -> entries.accept(ruby)).register();

        if (!context.isDataGeneration()) {
            registerSimplifiedApiProbes(context);
            BlockBreakProbe.register();
        }

        ReloadProbe.register(PackType.SERVER_DATA, id("recipe/ruby.json"), id("loot_table/ruby.json"), id("tags/item/rubies.json"));
        CommandRegistrationCallback.EVENT.register((dispatcher, buildContext, selection) ->
                dispatcher.register(Commands.literal("weftping").executes(command -> {
                    var source = command.getSource();
                    checkData(source.getServer());
                    source.sendSuccess(() -> Component.literal("pong"), false);
                    LOGGER.info("[Weft Test] /weftping -> pong");
                    return 1;
                })));

        PayloadTypeRegistry.registerPlayC2S(TestPayloads.Ping.TYPE, TestPayloads.Ping.CODEC);
        PayloadTypeRegistry.registerPlayC2S(TestPayloads.ThreadProbe.TYPE, TestPayloads.ThreadProbe.CODEC);
        PayloadTypeRegistry.registerPlayS2C(TestPayloads.Pong.TYPE, TestPayloads.Pong.CODEC);
        ServerPlayNetworking.requireClientReceiver(TestPayloads.Pong.TYPE,
                Component.literal("Install Weft API and Weft API Test Mod for Minecraft 26.1.2 to join this server."));
        ServerPlayNetworking.registerGlobalReceiver(TestPayloads.Ping.TYPE, (ping, server, player) -> {
            if (!server.isSameThread()) throw new IllegalStateException("Ping was dispatched off the server thread");
            if (!ServerPlayNetworking.canSend(player, TestPayloads.Pong.TYPE)) throw new IllegalStateException("Pong was not negotiated");
            ServerPlayNetworking.send(player, new TestPayloads.Pong(ping.sequence()));
            LOGGER.info("[Weft Test] C2S ping {} -> S2C pong on {}", ping.sequence(), Thread.currentThread().getName());
        });
        ServerPlayNetworking.registerGlobalReceiver(TestPayloads.ThreadProbe.TYPE, DispatchThread.NETWORK, (packet, server, player) ->
                LOGGER.info("[Weft Test] explicit NETWORK receiver on {}", Thread.currentThread().getName()));

        ServerLifecycleEvents.STARTED.register(server -> {
            checkData(server);
            var marker = probeMarker.create(server.overworld(), EntitySpawnReason.COMMAND);
            if (marker == null || marker.getType() != probeMarker) throw new IllegalStateException("Entity type factory did not run");
            LOGGER.info("[Weft Test] SERVER_STARTED ({})", server.isDedicatedServer() ? "dedicated" : "integrated");
        });
        ServerLifecycleEvents.STOPPING.register(server -> LOGGER.info("[Weft Test] SERVER_STOPPING"));
        var serverTick = new AtomicBoolean();
        var levelTick = new AtomicBoolean();
        ServerTickEvents.END_SERVER_TICK.register(server -> logFirst(serverTick, "END_SERVER_TICK"));
        ServerTickEvents.END_LEVEL_TICK.register(level -> logFirst(levelTick, "END_SERVER_LEVEL_TICK"));

        // A phased PASS listener must not prevent the Ruby action in the default phase.
        var first = id("inspect_first");
        UseBlockCallback.EVENT.addPhaseOrdering(first, Event.DEFAULT_PHASE);
        UseBlockCallback.EVENT.register(first, (player, level, hand, hit) -> InteractionResult.PASS);
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            var pos = hit.getBlockPos();
            if (!player.mayBuild() || !player.getItemInHand(hand).is(ruby) || !level.getBlockState(pos).is(Blocks.STONE)) {
                return InteractionResult.PASS;
            }
            if (level instanceof ServerLevel server) {
                if (!server.setBlockAndUpdate(pos, Blocks.DIAMOND_BLOCK.defaultBlockState())) return InteractionResult.FAIL;
                server.playSound(null, pos, transmuteSound, SoundSource.BLOCKS, 1f, 1f);
                LOGGER.info("[Weft Test] Ruby changed stone into diamond block at {}", pos.toShortString());
            }
            return InteractionResult.SUCCESS_SERVER;
        });
        demoPassThrough();
        LOGGER.info("[Weft Test] registered Ruby, block, block entity, marker, sound, tabs and channels");
    }

    private static void registerSimplifiedApiProbes(ModContext context) {
        settings = ConfigFile.open(context, "settings", Codec.intRange(1, 99).xmap(Settings::new, Settings::intensity), new Settings(7));
        LOGGER.info("[Weft Test] context {} / {}; config intensity {}", context.modId(), context.side(), intensity());

        var codec = ByteBufCodecs.VAR_INT.map(Pulse::new, Pulse::value);
        request = RecordPayload.toServer(context.id("pulse_request"), codec);
        reply = RecordPayload.toClient(context.id("pulse_reply"), codec);
        request.receive((value, server, player) -> {
            if (!server.isSameThread()) throw new IllegalStateException("Record handled off the server thread");
            if (reply.send(player, value)) LOGGER.info("[Weft Test] record echoed on {}", Thread.currentThread().getName());
        });

        var once = new AtomicReference<ListenerHandle>();
        once.set(ServerTickEvents.END_SERVER_TICK.listen(10, server -> {
            once.get().close();
            LOGGER.info("[Weft Test] one-shot prioritized tick on {}", Thread.currentThread().getName());
        }));
    }

    private static void demoPassThrough() {
        var usedItem = new AtomicBoolean();
        var attackedBlock = new AtomicBoolean();
        var attackedEntity = new AtomicBoolean();
        UseItemCallback.EVENT.register((player, level, hand) -> {
            if (level instanceof ServerLevel && player.getItemInHand(hand).is(ruby)) logFirst(usedItem, "UseItem PASS (Ruby in air)");
            return InteractionResult.PASS;
        });
        AttackBlockCallback.EVENT.register((player, level, pos, face) -> {
            if (level instanceof ServerLevel) logFirst(attackedBlock, "AttackBlock PASS");
            return InteractionResult.PASS;
        });
        AttackEntityCallback.EVENT.register((player, level, target) -> {
            if (level instanceof ServerLevel) logFirst(attackedEntity, "AttackEntity PASS");
            return InteractionResult.PASS;
        });
    }

    public static void logFirst(AtomicBoolean flag, String message) {
        if (flag.compareAndSet(false, true)) LOGGER.info("[Weft Test] {}", message);
    }

    static void checkBlockEntityRegistration() {
        var state = probeBlock.defaultBlockState();
        var entity = probeBlockEntity.create(BlockPos.ZERO, state);
        if (entity == null || entity.getType() != probeBlockEntity || !probeBlockEntity.isValid(state)
                || Block.BLOCK_STATE_REGISTRY.getId(state) < 0) {
            throw new IllegalStateException("Block state or block entity registration did not take effect");
        }
    }

    private static void checkData(MinecraftServer server) {
        if (server.getRecipeManager().byKey(RECIPE).isEmpty() || !new ItemStack(ruby).is(RUBIES)
                || server.reloadableRegistries().getLootTable(LOOT) == LootTable.EMPTY) {
            throw new IllegalStateException("Mounted testmod pack is missing its recipe, tag or loot table");
        }
    }

    private static final class ProbeBlock extends Block implements EntityBlock {
        ProbeBlock(Properties properties) { super(properties); }
        @Override public BlockEntity newBlockEntity(BlockPos pos, BlockState state) { return new ProbeBlockEntity(pos, state); }
    }

    private static final class ProbeBlockEntity extends BlockEntity {
        ProbeBlockEntity(BlockPos pos, BlockState state) { super(probeBlockEntity, pos, state); }
    }
}
