# VERIFY: Minecraft 26.1.2 Mixin targets

Use the shipped, unobfuscated names and descriptors. All selectors below use `remap = false`. The source next to each Mixin contains a `VERIFY:` command; the compiled `javap` output is the source of truth for call sites, counts, and field descriptors. No `@Overwrite` is used. Avoid changing a whole method to intercept one call, and recheck the exact JAR before porting.

First provision the official JARs with Shuttle. This does not run the game or touch the EULA. In PowerShell with JDK 25 tools on `PATH`:

```powershell
./gradlew.bat :weft-api-testmod:runClient --prepare-only :weft-api-testmod:runServer --prepare-only
$homeDir = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { "$HOME/.gradle" }
$cache = "$homeDir/caches/weft-shuttle"
$client = "$cache/maven/dev/weft/minecraft/client/26.1.2/client-26.1.2.jar"
$server = "$cache/versions/26.1.2/server/versions/26.1.2/server-26.1.2.jar"
```

`$server` is the **inner** JAR, not the downloaded Mojang launcher bundle. Single-quote nested class names (`$`) in PowerShell or a POSIX shell. `src/client` hooks are listed in the `client` array, even when their target class also exists in the server JAR.

## Loader bootstrap (outside the API JAR)

```powershell
javap -classpath "$server" -p -c -s net.minecraft.core.registries.BuiltInRegistries
```
**VERIFY:** `bootStrap()V` calls `createContents()V`, `freeze()V`, then `validate(...)`. `RegistryBootstrapMixin` invokes the common entrypoints at the head of `freeze()V`. If the client hook already ran, the same injection then invokes the Fabric client entrypoints before the freeze. The pending native Weft client entrypoints run at `bootStrap()V` return.

```powershell
javap -classpath "$client" -p -c -s net.minecraft.client.ClientBootstrap net.minecraft.client.main.Main
```
**VERIFY:** `ClientBootstrap.bootstrap()V` at `RETURN`. Client `Main` calls it after the common `Bootstrap.bootStrap()` and before constructing `Minecraft` or `Options`.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.Main
```
**VERIFY:** `main([Ljava/lang/String;)V`, just after `Bootstrap.validate()V`. Dedicated initialization is after common freeze but before loading the world and starting the listener. This selector is not reached by the integrated server. Exact constants are in [`LifecycleTargets.java`](../weft-loader/src/main/java/dev/weft/loader/mixin/LifecycleTargets.java).

## Event

No Minecraft target. The required config is deliberately empty; the generated invoker is a typed lambda supplied by the event owner.

## Lifecycle

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.MinecraftServer
```
**VERIFY:** `runServer()V` invokes `initServer()Z`, branches out on failure, then invokes `loadStatusIcon()Ljava/util/Optional;`. The first call is the `STARTING` anchor, the second is the `STARTED` anchor. `stopServer()V` fires at head and normal return (once per server), and `tickServer(Ljava/util/function/BooleanSupplier;)V` at head and normal return.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.level.ServerLevel
```
**VERIFY:** `tick(Ljava/util/function/BooleanSupplier;)V`, head and return.

```powershell
javap -classpath "$client" -p -c -s net.minecraft.client.Minecraft
```
**VERIFY:** `onGameLoadFinished(Lnet/minecraft/client/Minecraft$GameLoadCookie;)V` return (not a title-screen event), `close()V` head, and `tick()V` head and return.

```powershell
javap -classpath "$client" -p -c -s net.minecraft.client.multiplayer.ClientLevel
```
**VERIFY:** `tick(Ljava/util/function/BooleanSupplier;)V`, head and return.

## Registry

```powershell
javap -classpath "$server" -p -c -s net.minecraft.core.MappedRegistry
```
**VERIFY:** `frozen:Z` is the private flag used by the write guards and set by `freeze()`. The Mixin shadows it for early, mod-named diagnostics without attempting a write or thawing anything.

```powershell
javap -classpath "$server" -p -c -s 'net.minecraft.world.entity.EntityType$Builder' net.minecraft.util.Util
```
**VERIFY:** `build(Lnet/minecraft/resources/ResourceKey;)Lnet/minecraft/world/entity/EntityType;` calls `Util.fetchChoiceType(Lcom/mojang/datafixers/DSL$TypeReference;Ljava/lang/String;)Lcom/mojang/datafixers/types/Type;` for saved types. Redirect that one call only for the specific `RegistryHelper` registration in progress; keep the Vanilla check otherwise. This does not supply data-fix rules for mod entities.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.world.level.block.entity.BlockEntityType 'net.minecraft.world.level.block.entity.BlockEntityType$BlockEntitySupplier'
```
**VERIFY (bridge, not a Mixin):** `BlockEntityType` takes `(Lnet/minecraft/world/level/block/entity/BlockEntityType$BlockEntitySupplier;Ljava/util/Set;)V`; the inaccessible supplier's `create` takes `BlockPos` and `BlockState` and returns `BlockEntity`. A cached method handle and generated lambda link the constructor at setup. Do not expose the Vanilla private supplier in the public API.

## Resource loader

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.packs.repository.BuiltInPackSource
```
**VERIFY:** `loadPacks(Ljava/util/function/Consumer;)V` return, after it emits Vanilla and bundled packs. Use its `packType` field to emit assets or data packs.

```powershell
$fabricResourceLoaderV1 = 'path/to/fabric-resource-loader-v1-2.0.10+7c44c7324c.jar' # from Fabric API 0.155.3+26.1.2
javap -classpath "$fabricResourceLoaderV1" -p -c -s net.fabricmc.fabric.impl.resource.pack.ModPackResourcesUtil
```
**VERIFY (optional Fabric target):** `getModResourcePacks(Lnet/fabricmc/loader/api/FabricLoader;Lnet/minecraft/server/packs/PackType;Ljava/lang/String;)Ljava/util/List;` calls `FabricLoader.getAllMods()Ljava/util/Collection;` once. Filter native Weft mods from that call only so `BuiltInPackSourceMixin` remains their sole pack source. Register the selector only when Fabric Resource Loader v1 is an active mod.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.packs.repository.PackRepository
```
**VERIFY:** `removePack(Ljava/lang/String;)Z` head. Return `false` only for Weft packs. `setSelected` already restores required packs when rebuilding the repository selection.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.commands.DataPackCommand
```
**VERIFY:** `disablePack(Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/server/packs/repository/Pack;)I` head; Vanilla's datapack command has its own removal path. Report that the pack is required and return `0` instead of scheduling that reload.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.MinecraftServer
```
**VERIFY:** `reloadResources(Ljava/util/Collection;)Ljava/util/concurrent/CompletableFuture;` captures the caller's list and opens those packs before the later repository update. Restore required pack IDs on the argument at head so they actually participate in that reload.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.ReloadableServerResources
```
**VERIFY:** `listeners()Ljava/util/List;` returns the Vanilla data listener list. Append the ordered Weft listeners to the returned list.

```powershell
javap -classpath "$client" -p -c -s net.minecraft.server.packs.resources.ReloadableResourceManager
```
**VERIFY:** `createReload(Ljava/util/concurrent/Executor;Ljava/util/concurrent/Executor;Ljava/util/concurrent/CompletableFuture;Ljava/util/List;)Lnet/minecraft/server/packs/resources/ReloadInstance;` calls `SimpleReloadInstance.create(ResourceManager, List, Executor, Executor, CompletableFuture, boolean)`; replace argument `1`, the listener list. Do not add the listener to the stored Vanilla list on each reload.

## Item groups

```powershell
javap -classpath "$server" -p -c -s net.minecraft.world.item.CreativeModeTab
```
**VERIFY:** `buildContents(Lnet/minecraft/world/item/CreativeModeTab$ItemDisplayParameters;)V` stores `displayItems` and `displayItemsSearchTab` before return. Append to those collections there; Vanilla's protected `Output` is not a public API type.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.world.item.CreativeModeTabs
```
**VERIFY:** `validate()V` iterates `Registry.registryKeySet()Ljava/util/Set;` to assert unique positions on Vanilla's single grid. The redirect removes only Weft-managed extra-page tabs from that validation; Weft allocates distinct slots per extra page. Also confirm that `minecraft:ingredients` is the ID used for the private `INGREDIENTS` key.

```powershell
javap -classpath "$client" -p -c -s net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen
```
**VERIFY:** `init()V` and `containerTick()V` return for page-button setup and refresh. Redirect four calls to `CreativeModeTabs.tabs()Ljava/util/List;`, one each in `mouseClicked(Lnet/minecraft/client/input/MouseButtonEvent;Z)Z`, `mouseReleased(Lnet/minecraft/client/input/MouseButtonEvent;)Z`, `extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V`, and `extractBackground(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V`. Hit testing and drawing share the active page. The fifth call is in `getTooltipFromContainerItem(Lnet/minecraft/world/item/ItemStack;)Ljava/util/List;`: leave it intact so item tooltips can list categories from any page. `CreativeScreenSelectorsTest` checks the compiled redirect against the client JAR.

## Commands

```powershell
javap -classpath "$server" -p -c -s net.minecraft.commands.Commands
```
**VERIFY:** `<init>(Lnet/minecraft/commands/Commands$CommandSelection;Lnet/minecraft/commands/CommandBuildContext;)V` return. Vanilla has constructed and populated its dispatcher. This does not inject into a client command dispatcher.

## Networking

```powershell
javap -classpath "$server" -p -c -s net.minecraft.network.protocol.ProtocolInfoBuilder net.minecraft.network.protocol.game.GameProtocols net.minecraft.network.protocol.configuration.ConfigurationProtocols
```
**VERIFY:** `addPacket(Lnet/minecraft/network/protocol/PacketType;Lnet/minecraft/network/codec/StreamCodec;)Lnet/minecraft/network/protocol/ProtocolInfoBuilder;`, replace the codec argument at head for the two custom payload packet types only. The classes above show why the builder's `protocol` matters: Play and Configuration both use `ServerboundCustomPayloadPacket.STREAM_CODEC`. The wrapper knows which protocol is being built; it leaves Minecraft and unknown payload IDs to Vanilla.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.network.Connection
```
**VERIFY:** `Connection` is the shared transport object across listener and protocol changes. Add a unique per-connection negotiation field; no method redirect or replacement.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.network.ServerCommonPacketListenerImpl
```
**VERIFY:** `handleCustomPayload(Lnet/minecraft/network/protocol/common/ServerboundCustomPayloadPacket;)V` head reads the internal client advertisement only in Configuration. Preserve the remaining Vanilla branches. The shared listener's `connection` field also supplies the connection bridge used for `canSend`.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.network.ServerConfigurationPacketListenerImpl
```
**VERIFY:** `startConfiguration()V` head sends the server advertisement. In `handleSelectKnownPacks(Lnet/minecraft/network/protocol/configuration/ServerboundSelectKnownPacks;)V`, insert at the call to `SynchronizeRegistriesTask.handleResponse(Ljava/util/List;Ljava/util/function/Consumer;)V`. Vanilla has moved the packet to the server thread but has not sent registry contents. This is the rejection point for a missing required receiver.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.network.ServerGamePacketListenerImpl
```
**VERIFY:** `handleCustomPayload(Lnet/minecraft/network/protocol/common/ServerboundCustomPayloadPacket;)V` head claims only registered Play types. For default dispatch call `PacketUtils.ensureRunningOnSameThread` with the listener and server processor; otherwise process on the network thread. Vanilla handles everything not claimed by Weft.

```powershell
javap -classpath "$client" -p -c -s net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl net.minecraft.client.multiplayer.ClientConfigurationPacketListenerImpl net.minecraft.client.multiplayer.ClientPacketListener
```
**VERIFY:** `ClientCommonPacketListenerImpl.handleCustomPayload(Lnet/minecraft/network/protocol/common/ClientboundCustomPayloadPacket;)V` head. During Configuration it consumes and answers the internal advertisement; in Play it dispatches only registered types, using the same Vanilla thread handoff by default. It does not intercept Vanilla `DiscardedPayload`.

## Interactions

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.level.ServerPlayerGameMode net.minecraft.server.network.ServerGamePacketListenerImpl
```
**VERIFY:** In `ServerPlayerGameMode`:

- `useItemOn(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;`: anchor at `ServerPlayer.getMainHandItem()`, after the disabled-block and spectator returns. The packet handler's range, protection and border checks run first.
- `useItem(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;`: redirect `ItemStack.use(Level, Player, InteractionHand)` after the Vanilla guards; keep Vanilla's result processing and inventory synchronization.
- `handleBlockBreakAction(Lnet/minecraft/core/BlockPos;Lnet/minecraft/network/protocol/game/ServerboundPlayerActionPacket$Action;Lnet/minecraft/core/Direction;II)V`: first `destroyAndAck(BlockPos, int, String)` (creative start) or `PUTFIELD destroyProgressStart:I` (survival start), exactly two anchors. Check the remaining block-action restrictions before allowing a listener to take over; preserve the outer packet acknowledgement.
- `destroyBlock(Lnet/minecraft/core/BlockPos;)Z`: inject before `Block.playerWillDestroy(Level, BlockPos, BlockState, Player)`, after the tool, game-master block and game-mode guards. `javap -l` shows the original `blockEntity` in slot 2 and `state` in slot 5 there. Share the original context within this invocation. After `ServerLevel.removeBlock(Lnet/minecraft/core/BlockPos;Z)Z`, slot 5 is reused for `changed:Z`. Check it at both `IRETURN` sites in that slice: the no-drops and survival branches can both return `true` for an unchanged block. The `tick()V` delayed-break path calls `destroyBlock` directly, so send an authoritative block update on a veto rather than relying on `destroyAndAck` alone. Check the slots on `$client` too for the integrated server.

```powershell
javap -classpath "$server" -p -c -s net.minecraft.server.network.ServerGamePacketListenerImpl
```
**VERIFY:** `handleAttack(Lnet/minecraft/network/protocol/game/ServerboundAttackPacket;)V` calls `ServerPlayer.attack(Entity)` only after the server resolves and checks the target and attack. Redirect this call, not packet entry.

**VERIFY:** `handlePlayerAction(...)` calls `ackBlockChangesUpTo(int)` after `handleBlockBreakAction`. In `tick()V`, the first `MinecraftServer.isPaused()Z` call follows the optional `ClientboundBlockChangedAckPacket` send. Resend vetoed block entity data there: the client can discard its predicted block entity and only recreate it when `ClientLevel.handleBlockChangedAck(int)` finishes the prediction. `ClientPacketListener.handleBlockEntityData(...)` ignores data for a missing entity.

```powershell
javap -classpath "$client" -p -c -s net.minecraft.client.multiplayer.MultiPlayerGameMode
```
**VERIFY:** `useItemOn(Lnet/minecraft/client/player/LocalPlayer;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;` and `useItem(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;` intercept the `startPrediction(ClientLevel, PredictiveAction)` call. `startDestroyBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;)Z` anchors at `LocalPlayer.getAbilities()`. `attack(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/entity/Entity;)V` anchors at `ClientPacketListener.send(Packet)`. The exact `@At` member descriptors are in [`MultiPlayerGameModeMixin.java`](interaction/src/client/java/dev/weft/impl/interaction/mixin/MultiPlayerGameModeMixin.java).

## Client tools

```powershell
javap -classpath "$client" -p -c -s net.minecraft.client.Options
```
**VERIFY:** `load()V` head, with a per-instance guard. The constructor writes `keyMappings:[Lnet/minecraft/client/KeyMapping;` and later calls `load()`, so the saved key bindings are read into the extended array. The Vanilla array field is `final` and is explicitly shadowed as mutable.

```powershell
javap -classpath "$client" -p -c -s net.minecraft.client.gui.Gui
```
**VERIFY:** `extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/DeltaTracker;)V` return. HUD callbacks use the 26.1.2 extraction API, not the old `GuiGraphics` rendering signature.

```powershell
javap -classpath "$client" -p -c -s net.minecraft.client.gui.screens.Screen
```
**VERIFY:** `init(II)V` and `rebuildWidgets()V` each invoke `Screen.init()V` exactly once, before Vanilla sets focus. Fire immediately after these calls; a resize that only repositions widgets does not fire again. The widget bridge delegates to `addRenderableWidget`.

## Legacy Mixin example (not the test mod)

```powershell
javap -classpath "$client" -p -c -s net.minecraft.client.gui.screens.TitleScreen
```
**VERIFY:** `added()V` at head logs when Vanilla adds the title screen, not on every resize. [`TitleScreenTarget.java`](../example-mod/src/main/java/dev/weft/examplemod/mixin/TitleScreenTarget.java) is only the original loader example. The API test mod instead registers `ScreenEvents.AFTER_INIT`.
