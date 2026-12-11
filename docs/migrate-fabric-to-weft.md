# Migrating a Fabric mod to the Weft API (Minecraft 26.1.2)

Migration is optional. [Run supported Fabric JARs unchanged](fabric-26.1.2.md) if that meets your needs. To adopt the Weft API, keep Mojang's `official` names, use Java 25 and Shuttle, and add the combined `weft-api` as a `weftMod` dependency and to `weft.mod.json`'s `depends`. [See the project setup](../weft-api/README.md#use-the-api-from-a-mod). Move your native Weft entrypoints into `weft.mod.json`; keep client-only code in `src/client`. The old Weft initializer signatures, `Event.register`, `RegistryHelper`, `ItemGroupEvents` and `CustomPacketPayload` registration still work.

## Same ruby mod, measured

The samples do the same jobs: describe the current mod, put Ruby in Ingredients, report server ticks until unsubscribed, send an optional S2C integer pulse, read a validated setting and generate Ruby's resources. Both sides take already-built vanilla recipe and loot objects. The texture is supplied by the mod on both sides.

- **Fabric:** [common helpers](migration/fabric/MigrationCommon.java) and [client receiver](migration/fabric/MigrationClient.java), compile-checked with upstream Fabric Loader `0.19.2` and the modules from Fabric API `0.155.3+26.1.2`.
- **Weft:** [common helpers](migration/weft/MigrationCommon.java) and [client receiver](migration/weft/MigrationClient.java), compile-checked with the assembled Weft API and bootstrap JARs. The [test mod](../weft-api-testmod/README.md) exercises these APIs in game; the four measurement files are compile examples, not installable mods.

| Job | Java lines (Fabric → Weft) | Concepts the mod author uses | Failure modes to watch for |
| --- | ---: | --- | --- |
| **Mod context** | 6 → 3 | Global loader, container lookup and manual namespace → bound `ModContext`, typed side/phase, namespaced IDs. | Fabric: the hard-coded lookup can name the wrong mod or find none. Weft: capture the context inside the synchronous initializer; `current()` is not available on worker threads or later callbacks. |
| **Ruby + Ingredients** | 8 → 3 | `Identifier`, item `ResourceKey`, registry, keyed properties and tab callback → `ModItems.register` plus a tab key. The registration itself is one statement. | Fabric: missing property key or duplicated namespace/tab wiring. Both: register before freeze, supply the PNG, use a real tab and unique item ID. |
| **Stoppable server tick report** | 7 → 3 | Permanent registration plus a separate atomic guard → removable `ListenerHandle` on a server-typed event. | Fabric sample: `close()` suppresses the callback's work but leaves the wrapper registered. Weft: `close()` removes the entry from future snapshots; an already-fetched invoker still contains it. |
| **Optional S2C pulse** | 16 → 11 | Payload interface, vanilla type and codec, registration, capability check and receiver → record, stream codec, directional channel, receiver. | Both: register before connecting, match IDs/direction/wire format on both peers and keep client receiver code on the client. Weft's `send` returns `false` for an unsupported connection. The new Weft helpers do not negotiate with Fabric's networking API. |
| **Live intensity setting** | 26 → 6 | Loader path, directory/default creation, strict JSON, validation, reload and last-good state → `ConfigFile`, codec, defaults and `get()`. | The codec still defines what is valid. Invalid edits never replace the last good value. `get()` reads from disk; call at a meaningful boundary, not each render frame. The Fabric example reparses each read; Weft only decodes changed contents. |
| **Recipes, loot, tags, models, language** | 19 → 5 | Pack/provider, async registry lookup, codecs and six paths → a typed `DataOutput` with three writes, plus the model/definition/language declared in the item row. | Fabric sample: wrong output paths or missing JSON definitions. Weft: declare the optional entrypoint and include the generated resources in the JAR. Both: provide a texture and valid registry references. |
| **Total** | **82 → 31** | **51 fewer lines (62.2%) for these examples.** | Not a project-wide estimate or a comparison with third-party Fabric convenience libraries. |

Recount with `python tools/count-migration.py`. It sums nonblank, non-comment lines between `// measure: …` and `// end measure` in the Java sources (including method signatures, braces and the expanded client receiver). Imports, package declarations, manifests, Gradle setup, texture data and game-logic callers are outside the count. The Fabric model and language writes are counted in datagen, and Weft's asset declaration is counted once in item registration. To recompile, add Minecraft's 26.1.2 client and libraries to `javac -proc:none`'s classpath on both sides. Add Fabric Loader and the Fabric API nested module JARs for `fabric/`; add `weft-api` and `weft-bootstrap` for `weft/`. On Windows, use a `javac` argument file for a long classpath.

## Wiring the Weft side

Declare the common class in `entrypoints.main`. An existing `ModInitializer` can call `ModContext.current()`, or you can implement `ContextualModInitializer` and receive a context parameter:

```java
public final class Demo implements ContextualModInitializer {
    @Override public void onInitialize(ModContext mod) {
        ruby = ModItems.register(mod, "ruby", ItemTabs.INGREDIENTS, "Ruby");
    }

    static Item ruby;
}
```

Register play channel codecs in common initialization. Install `ClientPlayNetworking.receive(channel, handler)` from `entrypoints.client`. For the opposite direction, use `RecordPayload.toServer`, `channel.receive` in common code and `ClientPlayNetworking.send(channel, value)` on the client. Both helpers dispatch handlers on their game thread. For listeners, use `event.listen(callback)`, `event.listen(priority, callback)` or `event.listen(phase, priority, callback)`. A phase edge declared via `addPhaseOrdering` wins over numeric priority; within a phase higher numbers run first, ties keep registration order. `ServerTickEvents` receives logical servers (including single-player); `ClientTickEvents` is client-only and receives a client or client level. This is independent of the mod's physical `ModContext.Side`.

If you inject into `ServerPlayerGameMode.destroyBlock` for protection or tracking, use [Weft's `BlockBreakEvents`](../weft-api/README.md#protect-and-track-block-breaks-without-a-mixin) instead. If porting from Fabric's `PlayerBlockBreakEvents`, note that Weft's `AFTER` runs later: vanilla has also processed any tool damage, drops and statistics. Don't subscribe to both APIs for the same effect.

## Run and package datagen

Put a public, no-argument `DatagenInitializer` in the main source set, and add its binary name to `entrypoints.datagen` alongside `main`, `client` and `server`. Datagen-only declarations are optional; items registered with `ModItems` also generate their assets without a custom initializer. Add further assets with `out.generatedItemModel` (or `out.itemModel` with custom JSON) and `out.translation`. Duplicate files or translation keys are errors. `out.registries()` provides the built-in and vanilla dynamic registries, not registries from a particular world's datapacks.

```powershell
.\gradlew.bat --offline :your-mod:runDatagen
```

Shuttle uses the client distribution to bootstrap registries headlessly, in `build/weft/datagen-run`. It runs common initialization and the local dev mod's datagen entries, not client/dedicated entrypoints or Fabric's `fabric-datagen` entries. It does not open a game window, world, or dedicated-server listener, and does not read or write the EULA file. Use a `*` or `client` dev mod; `server`-only manifests and client-source-set dependencies are not included in this task. Guard runtime-only common initialization with `ModContext.isDataGeneration()` when needed.

By default output goes to `build/generated/weft`; add it to your resource roots explicitly or copy it into a generated source folder. The acceptance test mod uses this configuration:

```kotlin
weft { datagenOutput.set(layout.projectDirectory.dir("src/generated/resources")) }
sourceSets.main { resources.srcDir("src/generated/resources") }
```

Run datagen **before** assembling the mod. Use a dedicated output directory: Weft replaces the files it generates, leaves unchanged files alone and does not delete stale files. Keep textures and hand-authored resources in a different root; avoid declaring the same output path in both.
