# Weft API 0.2.0 — Minecraft Java Edition 26.1.2

| Gradle module under `:weft-api` | Public classes under `dev.weft.api` | Module entrypoint | Minecraft Mixin targets |
| --- | --- | --- | --- |
| `event` | `event.Event`, `EventFactory`, `ListenerHandle` | `event.EventEntrypoint` | None; typed invokers are ordinary Java. |
| `loader` | `loader.WeftLoader`, `ModInfo`, `ModContext`, `ContextualModInitializer` | None | None; reads the loader's launch state. |
| `lifecycle` | `lifecycle.ServerLifecycleEvents`, `ServerTickEvents`, `ClientLifecycleEvents`, `ClientTickEvents` | `lifecycle.LifecycleEntrypoint` | `MinecraftServer`, `ServerLevel`; client: `Minecraft`, `ClientLevel` |
| `registry` | `registry.RegistryHelper` | `registry.RegistryEntrypoint` | `MappedRegistry`, `EntityType$Builder`; the loader supplies the pre-freeze hook. |
| `resource-loader` | `resource.ResourceManagerHelper` | `resource.ResourceEntrypoint` | `BuiltInPackSource`, `PackRepository`, `DataPackCommand`, `MinecraftServer`, `ReloadableServerResources`; client: `ReloadableResourceManager` |
| `item-group` | `itemgroup.ItemGroupBuilder`, `ItemGroupEvents`, `ItemGroupEntries`, `ModItems`, `ItemTabs` | `itemgroup.ItemGroupEntrypoint` | `CreativeModeTab`, `CreativeModeTabs`; client: `CreativeModeInventoryScreen` |
| `command` | `command.CommandRegistrationCallback`; client: `ClientCommandRegistrationCallback`, `ClientCommands` | `command.CommandEntrypoint` | `Commands`; client: `ClientPacketListener` |
| `networking` | `networking.PayloadTypeRegistry`, `ServerPlayNetworking`, `ClientPlayNetworking`, `DispatchThread`, `RecordPayload` | `networking.NetworkingEntrypoint` | `ProtocolInfoBuilder`, `Connection`, `ServerCommonPacketListenerImpl`, `ServerConfigurationPacketListenerImpl`, `ServerGamePacketListenerImpl`; client: `ClientCommonPacketListenerImpl` |
| `interaction` | `interaction.UseBlockCallback`, `UseItemCallback`, `AttackBlockCallback`, `AttackEntityCallback`, `BlockBreakEvents` | `interaction.InteractionEntrypoint` | `ServerPlayerGameMode`, `ServerGamePacketListenerImpl`; client: `MultiPlayerGameMode` |
| `client` | `client.KeyMappingHelper`, `HudRenderCallback`, `ScreenEvents`, `ItemTooltipCallback`, `EntityRendererRegistry`, `BlockEntityRendererRegistry` | `client.ClientEntrypoint` (client only) | Client: `Options`, `Gui`, `Screen`, `ItemStack`, `EntityRenderers`, `BlockEntityRenderers` |
| `player` | `player.ServerPlayConnectionEvents`, `ServerPlayerEvents`; client: `ClientPlayConnectionEvents` | None | `PlayerList`, `ServerPlayer`; client: `ClientPacketListener` |
| `loot` | `loot.LootTableEvents`, `LootTableEditor` | None | `SimpleJsonResourceReloadListener`, `LootTable` |
| `config` | `config.ConfigFile` | None | None; typed JSON with reload on read. |
| `datagen` | `datagen.DatagenInitializer`, `DataOutput` | None | None; uses the loader's existing registry bootstrap hooks. |

Modules supply entrypoints under `dev.weft.impl` and Mixin configurations as needed; the `event` config is intentionally empty. Install **only the combined** `weft-api/build/libs/weft-api-0.2.0.jar` in `mods/`, not the individual module JARs. The combined JAR has one root [`weft.mod.json`](src/main/resources/weft.mod.json). Only `ModInitializer`, `ClientModInitializer` and `DedicatedServerModInitializer` are defined by the parent loader (in `weft-bootstrap`); Weft loads the rest of `dev.weft.api` with the game. Mods should never import `dev.weft.impl.*`.

## Use the API from a mod

In a Shuttle `0.2.0` project, add:

```kotlin
weft {
    minecraft.set("26.1.2")
    loader.set("0.2.0")
    splitEnvironmentSourceSets() // if the mod has client-only code or resources
}

dependencies { add("weftMod", "dev.weft:weft-api:0.2.0") }
```

Add `"weft-api": "0.2.0"` to `depends` in `weft.mod.json`. Declare `mixins: []` if your mod needs no Mixins. Keep the `client` entrypoint and any client-specific types or calls in `src/client/java`, with optional resources in `src/client/resources`. Do not reference client-only types in common entrypoints, field signatures or initializers. Shuttle packages both source sets but adds `src/client` outputs only to the dev client run. The installed JAR uses the `client` entrypoint and the `client` arrays of Mixin configs for side isolation.

The complete, unpublished [test mod](../weft-api-testmod/src) shows each feature without a Mixin or `dev.weft.impl` dependency. Its [manifest](../weft-api-testmod/src/main/resources/weft.mod.json), [common initializer](../weft-api-testmod/src/main/java/dev/weft/testmod/TestMod.java), [client initializer](../weft-api-testmod/src/client/java/dev/weft/testmod/client/TestModClient.java) and [typed payloads](../weft-api-testmod/src/main/java/dev/weft/testmod/TestPayloads.java) can be read together.

For the shorter APIs—typed mod context, a one-statement item registration, removable priority listeners, record networking, reloadable config, and `runDatagen`—see the [Fabric → Weft guide](../docs/migrate-fabric-to-weft.md) and its paired, compile-checked examples. These APIs are opt-in; the lower-level entrypoints below are unchanged.

- **Event:** Use `EventFactory.createArrayBacked(Callback.class, listeners -> ...)`; the factory defines the empty result, dispatch and return aggregation. Fetch `invoker()` when you dispatch. Registration publishes a new typed snapshot; listeners added or removed during dispatch affect later snapshots, not the current one. `addPhaseOrdering(before, after)` orders `Identifier` phases; unconstrained phases keep creation order. In the same phase, higher priorities go first, ties keep insertion order and legacy `register` uses priority zero. A phase cycle is rejected without replacing the old invoker.
- **Lifecycle and registry:** Register built-in content synchronously in `ModInitializer.onInitialize()`, after Vanilla creates built-in entries but before it freezes them. Pass the mod ID and path to `RegistryHelper`; it sets the block/item property key before calling the factory. Use client lifecycle/tick events from `src/client`. Server events refer to the logical server, including single-player; only a dedicated launch calls `DedicatedServerModInitializer`. Registering an entity type alone does not give it a client renderer, spawn rules, or a data-fixer schema. Weft does not synchronize arbitrary built-in registries between different mod sets. Instead, a Weft client sends a fingerprint of its shared (`*`) mods and modded built-in registry entries during Configuration; when the registries differ from the server's, the server disconnects it with a list of mods to install, remove or update. Matching registries with different mod versions are allowed. Vanilla and older Weft clients are not checked.
- **Resources:** Put `assets/<namespace>/` or `data/<namespace>/` in the mod's ordinary resource roots. Weft mounts one required pack per active mod per pack type (`weft:<modid>`, at the bottom of the pack stack). No registration code, `pack.mcmeta`, or directory entries in a mod JAR are needed. With split dev roots, the later roots win within that mod pack. For 26.1.2, item definitions live under `assets/<namespace>/items/`, item models under `models/item/`, textures under `textures/item/`, languages under `lang/`, and data in `recipe/`, `loot_table/` and `tags/item/`. Use `ResourceManagerHelper.registerReloadListener(PackType, Listener)` before the first reload. Dependencies name other Weft listeners of the same pack type. Preparations may run in parallel; apply runs after Vanilla in dependency order.
- **Creative tabs:** Use `ItemGroupEvents.modifyEntries(tabKey)` to append one-count entries. For Ingredients, use `ResourceKey.create(Registries.CREATIVE_MODE_TAB, Identifier.withDefaultNamespace("ingredients"))`; the Vanilla field is private. Use `ItemGroupBuilder.create(modId, path)` in common initialization for a registry-backed custom tab. Its contents and icon are supplied on the client. The creative inventory has a page button when a nonempty Weft tab is available; Vanilla uses page one.
- **Commands:** Subscribe to `CommandRegistrationCallback.EVENT` with `(dispatcher, buildContext, selection)` and register a Brigadier literal or tree. It runs when the logical server builds a dispatcher; keep any permissions on the command nodes. For client-only commands, subscribe to `ClientCommandRegistrationCallback.EVENT` from `src/client`. They run locally with the connection's `ClientSuggestionProvider` as source, are never sent to the server, and appear in chat suggestions. A client command shadows a server command with the same first word. Report results with `ClientCommands.sendFeedback` or `sendError`.
- **Networking:** Register a `CustomPacketPayload.Type<T>` and `StreamCodec<? super RegistryFriendlyByteBuf, T>` for each Play direction in common initialization on both peers. Register global C2S receivers in common code and S2C receivers in the client entrypoint. `canSend` is per Play connection; use it before an optional `send`. Default handlers run on the game thread. `DispatchThread.NETWORK` is opt-in: enqueue any world/UI work yourself. The internal Configuration hello advertises receiver IDs, not codec versions or registry mappings. Public Configuration payload registration is not exposed. `requireClientReceiver` rejects missing peers before registry sync; it is a compatibility check, not an authentication or permission check.
- **Use and attack callbacks:** The first non-`PASS` listener result takes over; otherwise Vanilla runs. In client callbacks, consuming results forward the relevant interaction to the server; non-consuming, non-`PASS` results suppress that interaction. The server still applies its own checks and listeners. Change authoritative game state only on the logical server. For completed block breaks and vetoes, use `BlockBreakEvents` below.
- **Client:** Register `KeyMappingHelper` keys and categories in the client initializer. Poll `consumeClick()` during a client tick; mappings appear in Vanilla controls and persist in `options.txt`. Use `HudRenderCallback.EVENT` with `GuiGraphicsExtractor`, and `ScreenEvents.AFTER_INIT` with `ScreenEvents.addWidget` to add renderable, interactive, narratable widgets when a screen initializes or rebuilds widgets. `ItemTooltipCallback.EVENT` edits visible item tooltips (line 0 is the name). Register entity and block entity renderers with `EntityRendererRegistry.register` and `BlockEntityRendererRegistry.register` in the client initializer, before the first resource reload.
- **Loader:** `WeftLoader.isModLoaded(id)`, `getMod(id)` and `getMods()` describe the mods active on this physical side, in initialization order. `getGameDir()` and `getConfigDir()` (`<gameDir>/config`, created on demand) locate files; `isClient()` and `isDedicatedServer()` report the physical side.
- **Player:** `ServerPlayConnectionEvents.JOIN` and `DISCONNECT` fire on the logical server when a player enters or leaves the player list. `ServerPlayerEvents.AFTER_RESPAWN` gives the old and new player entity (copy custom data there) and `AFTER_DEATH` fires after Vanilla handled a death. On the client, `ClientPlayConnectionEvents.JOIN` fires after the login packet and `DISCONNECT` once when the connection closes.
- **Loot:** `LootTableEvents.MODIFY` runs for every data-pack loot table on each reload, on a worker thread, before validation. Use `editor.addPool(...)` to append pools or `editor.replace(table)` to swap the table. Look up keys in `BuiltInLootTables`.

## Protect and track block breaks without a Mixin

Register these listeners in your common initializer. For example, protect waxed signs and log successful sign breaks:

```java
// dev.weft.api.interaction.BlockBreakEvents and net.minecraft.world.level.block.entity.SignBlockEntity
BlockBreakEvents.BEFORE.register(ctx ->
        !(ctx.blockEntity() instanceof SignBlockEntity sign && sign.isWaxed()));
BlockBreakEvents.AFTER.register(ctx -> {
    if (ctx.blockEntity() instanceof SignBlockEntity) {
        LOGGER.info("Sign broken at {}", ctx.pos().toShortString());
    }
});
```

These replace custom `ServerPlayerGameMode.destroyBlock` injections for protection, quests or logging. They run on the logical server (including single-player), not on the mining click. `BEFORE` runs after Vanilla's checks; the first `false` vetoes the break. `AFTER` runs only when Vanilla removed the block, after any tool damage, drops and statistics. Both receive the same context with the original state and optional block entity, even if the block was replaced by water or the block entity is now removed. `listen` also supports priorities and removable registrations. For the start of mining (including on the client), use `AttackBlockCallback`. Neither hook sees explosions, `/setblock` or other non-player edits.

Run `./gradlew :weft-api:javadoc` to generate public API documentation in `weft-api/build/docs/javadoc/`. See [selector verification](selectors-26.1.2.md) before changing any Minecraft target, and the [run and acceptance guide](../weft-api-testmod/README.md) for expected results and troubleshooting.
