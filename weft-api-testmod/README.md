# Weft API acceptance test mod

This unpublished, Mixin-free mod targets **Minecraft Java Edition 26.1.2**, **Weft / Weft API 0.2.0**, and **Java 25**. It uses public `dev.weft.api` classes only. See the [module → classes → Mixin targets map](../weft-api/README.md) and [`javap` selector checks](../weft-api/selectors-26.1.2.md).

## Build and inspect

From the Weft checkout (`./gradlew.bat` on Windows):

```sh
./gradlew check assemble sourceDistribution --warning-mode fail
```

`check` covers event phase ordering and returns (including block-break vetoes), loader phases and sides, required packs and split resource roots, reload dependencies, payload codecs/negotiation, and the aggregate JAR layout. It does not start Minecraft. Add `--offline` only after the Gradle dependencies and relevant game files are cached.

| File | Use |
| --- | --- |
| `weft-api/build/libs/weft-api-0.2.0.jar` | The **one** installable API JAR, with one `weft.mod.json` and its module Mixin configs. |
| `weft-api-testmod/build/libs/weft-api-testmod-1.0.0.jar` | The example mod, for local tests only. |
| `weft-api/build/libs/weft-api-0.2.0-sources.jar` | API module sources for IDEs; do not install it. |
| `weft-api/build/libs/weft-api-0.2.0-javadoc.jar` | Generated API docs, including the bootstrap contracts. Open `weft-api/build/docs/javadoc/index.html` after building. |
| `build/distributions/weft-0.2.0-source.zip` | The full source checkout and wrappers, including [`src/main`](src/main) and [`src/client`](src/client) of this mod. No game or runtime files. |

## Packaged client evidence with Fabric API (stage 6)

On 2026-11-29, the assembled API and test mod ran on Windows x64 / Oracle Java 25.0.1 alongside the Weft example and the [unmodified Fabric API `0.155.3+26.1.2`](../docs/fabric-26.1.2.md#loader-baseline). Both fresh launches initialized Fabric's Indigo renderer and exited with code 0 after an orderly close. Logs from this test are under `%LOCALAPPDATA%\Temp\opencode\weft-fabric`:

| Run | `client.log` | Verified markers |
| --- | --- | --- |
| Title | `stage6-title-b00723d6/client.log` | `context testmod / CLIENT; config intensity 7`, `CLIENT_RESOURCES reload order OK`, `[ExampleMod] Mixin aktiv!`, `title widget installed`, `CLIENT_STARTED` |
| Integrated world | `stage6-world-b00723d6/client.log` | `SERVER_DATA reload order OK`, `SERVER_STARTED (integrated)`, `WeftSmoke joined the game`, exactly one `one-shot prioritized tick on Server thread`, `record echoed on Server thread` and `record round trip 7 on Render thread` |

SHA-256 of the local builds used: `weft-api-0.2.0.jar` — `deacd19512c55243126fd1db18c318f5f64e4999023991845672683666e95bb5`; `weft-api-testmod-1.0.0.jar` — `394b789fc2d3df39f2dead64e64e166d596cb3ebb4088bca89d9e49096acf592`.

`runDatagen` bootstrapped Minecraft 26.1.2 headlessly and produced six JSON files. The packaged JAR contains one byte-identical copy of each. In both client runs, the reload probe found the generated item definition, model and English language file (plus the handwritten German language file and texture) only in `weft:testmod`. The world run checked the same pack ownership for the generated recipe, loot table and item tag. Before logging `SERVER_STARTED`, the mod also verified the recipe lookup, Ruby's tag membership and the loaded loot table. An integrated control run without Fabric API (`stage6-native-world-b00723d6/client.log`) passed the client/data reloads and record round trip as well.

These smokes check mounted assets, loaded server data and local Play dispatch. They do not verify visual rendering, manual interactions, TCP, dedicated-server login or Fabric Datagen. The offline user can log 401/Realms warnings; these did not block either launch.

### Reproduce on Windows

Use a Windows desktop session, Java 25, cached Gradle and Shuttle dependencies, and an existing 26.1.2 save. `--world` copies the save; it does not open the original.

```powershell
.\gradlew.bat --offline :weft-api-testmod:runDatagen
.\gradlew.bat --offline check assemble :weft-api:javadoc :weft-loader:stageServerRuntime
.\gradlew.bat --offline :example-mod:runClient --prepare-only
```

From the checkout, run the [smoke driver](../tools/smoke-client.py) with the original distribution JAR:

```powershell
$java = 'C:\Program Files\Java\jdk-25\bin\java.exe'
$fabric = 'path/to/fabric-api-0.155.3+26.1.2.jar'
if ((Get-FileHash -LiteralPath $fabric -Algorithm SHA256).Hash -ne '7fe7bea3dbb7b2e9ff998ab583130cd62fab22ab8a5229656ff14b2e648c91dd') {
    throw 'Wrong Fabric API JAR'
}
$root = Join-Path $env:LOCALAPPDATA 'Temp\opencode\weft-fabric'
$id = (New-Guid).ToString('N').Substring(0, 8)
$title = Join-Path $root "stage6-title-$id"
$world = Join-Path $root "stage6-world-$id"
$common = @('--java', $java, '--mod', $fabric,
    '--mod', 'weft-api/build/libs/weft-api-0.2.0.jar',
    '--mod', 'weft-api-testmod/build/libs/weft-api-testmod-1.0.0.jar',
    '--expect', '[Indigo] Registering Indigo renderer!', '--expect', 'CLIENT_RESOURCES reload order OK', '--timeout', '75')
python tools/smoke-client.py $title @common `
    --expect 'title widget installed' --expect 'context testmod / CLIENT; config intensity 7' `
    --expect '[Weft Test] CLIENT_STARTED'
if ($LASTEXITCODE -ne 0) { throw 'Title smoke failed' }
python tools/smoke-client.py $world @common --world 'run/client/saves/New World' `
    --expect 'SERVER_DATA reload order OK' --expect 'SERVER_STARTED (integrated)' `
    --expect 'one-shot prioritized tick on Server thread' --expect 'record echoed on Server thread' `
    --expect 'record round trip 7 on Render thread'
if ($LASTEXITCODE -ne 0) { throw 'Integrated-world smoke failed' }
$ticks = @(Select-String -LiteralPath (Join-Path $world 'client.log') -SimpleMatch 'one-shot prioritized tick on Server thread')
if ($ticks.Count -ne 1) { throw "Expected one prioritized tick, saw $($ticks.Count)" }
```

### Packaged block-break probe

Run the opt-in probe with `--world` so the driver edits only a copy. The saved player needs open air two blocks east and one to two blocks up. The [test mod](src/main/java/dev/weft/testmod/BlockBreakProbe.java) checks both creative and survival completion, including the original block entity and tool damage before `AFTER`. It also checks that unchanged water does not fire `AFTER` even when vanilla reports the attempt as handled. Finally, the client predicts breaking a waxed sign. The veto keeps the server's original sign and the client must recover its text and wax state. This is an integrated-world test, not a dedicated TCP join.

On 2026-12-11 this passed with the packaged Weft JARs alone and with the unmodified Fabric API `0.155.3+26.1.2` and Lithium `0.24.7+mc26.1.2` JARs installed together. Both runs also passed the record round trip and shut down cleanly. The local logs are `weft-break-native-c2253985/client.log` and `weft-break-fabric-lithium-6fdd5d9e/client.log` under `%LOCALAPPDATA%\Temp\opencode`.

```powershell
$previous = $env:WEFT_TEST_BLOCK_BREAK
$env:WEFT_TEST_BLOCK_BREAK = '1'
try {
    python tools/smoke-client.py (Join-Path $root "block-break-$id") --java $java `
        --world 'run/client/saves/New World' --timeout 90 `
        --mod 'weft-api/build/libs/weft-api-0.2.0.jar' `
        --mod 'weft-api-testmod/build/libs/weft-api-testmod-1.0.0.jar' `
        --expect 'BlockBreak client predicted removal' `
        --expect 'BlockBreak vetoed waxed sign' `
        --expect 'BlockBreak client prediction restored sign text and wax' `
        --expect 'BlockBreak smoke passed'
    if ($LASTEXITCODE -ne 0) { throw 'Block-break smoke failed' }
} finally {
    $env:WEFT_TEST_BLOCK_BREAK = $previous
}
```

Use a fresh run directory and add `--mod $fabric` to repeat with Fabric API. Add a second `--mod` for Lithium to reproduce the combined run; verify its SHA-256 against the [pinned matrix](../tools/fabric-matrix-26.1.2.json).

## Shuttle client and integrated world

```sh
./gradlew :weft-api-testmod:runClient
```

Shuttle launches the API JAR and the split development outputs. Do not copy these two JARs into `weft-api-testmod/run/mods/` for this command. Create a new **Creative** world with commands enabled. Keep test edits in this world; do not open a world that matters with the acceptance mod.

| Check | Action and expected result |
| --- | --- |
| Startup | Dismiss first-run accessibility if present. At the title screen, click **Weft Test Widget** and look for `Title-screen widget clicked`. `CLIENT_STARTED` and `CLIENT_RESOURCES reload order OK` appear in `run/logs/latest.log`. |
| Controls | In **Options → Controls → Key Binds**, find **Send Weft ping** in **Weft Test**, bound to **K**. Check it can be rebound; restore K for the other steps. |
| Creative tabs and assets | In creative inventory on page one, look for the textured **Ruby** under **Ingredients**. Click the `1/2 >` button to open the **Weft Test** tab with the same item. Switch to **Deutsch (Deutschland)**; expect **Rubin** in **Zutaten** and **Weft Test**, with the same texture. The Assets pack `weft:testmod` is required; it stays active on resource reload (F3+T). |
| Command and datapack data | `/weftping` returns `pong`. The test mod checks that the `testmod:ruby` recipe, `#testmod:rubies` item tag, and `testmod:ruby` loot table are loaded before it replies. Craft Ruby from **redstone dust + nether quartz**, shapeless in the crafting grid. `/loot give @s loot testmod:ruby` gives another Ruby. |
| Required data pack and reload | `/datapack list enabled` includes `weft:testmod`. `/datapack disable "weft:testmod"` is refused with `Required Weft mod pack cannot be disabled: weft:testmod`. Run `/reload`; expect another `SERVER_DATA reload order OK` and a working `/weftping`. |
| Play packets and HUD | With no menu open, press **K**. Expect `Weft pong!` (German: `Weft-Pong!`) at the top of the HUD for about three seconds, not in chat. Logs show the C2S handler on `Server thread`, the S2C handler on `Render thread`, and a separate opt-in `NETWORK` receiver. |
| Interactions | With a Ruby in the main hand, right-click air (`UseItem PASS`), then right-click a placed **stone** block within reach. It becomes a **diamond block** on the logical server. Left-click a block and an armor stand in Creative; Vanilla still handles them after `AttackBlock PASS` and `AttackEntity PASS`. Right-clicking a chest with Ruby still opens it. |
| Block breaks | In Creative, place two standing signs. Add text and apply honeycomb to one of them. Try breaking both: the waxed sign stays with its text (`BlockBreak vetoed waxed sign`); the unwaxed sign breaks (`BlockBreak AFTER (sign)`). |
| Lifecycle | Joining the world logs `SERVER_STARTED (integrated)` and the first `END_SERVER_TICK`, `END_SERVER_LEVEL_TICK`, and `END_CLIENT_LEVEL_TICK`. There is **no** dedicated initializer line. Leaving and quitting log `SERVER_STOPPING` and `CLIENT_STOPPING`. |

An integrated world uses a local in-memory connection. This run proves Play dispatch and gameplay, not TCP encoding and login on a dedicated server.

## Dedicated server over loopback

1. Read the [Minecraft EULA](https://aka.ms/MinecraftEULA). If you accept, **you** create `weft-api-testmod/run-server/eula.txt` with `eula=true`. Shuttle will not accept it or write the file for you.
2. For an isolated local run, put the following in `weft-api-testmod/run-server/server.properties`. The local `Dev` client is not authenticated. **Keep the bind address on loopback when using these authentication settings.** Do not use them for a public server.

   ```properties
   server-ip=127.0.0.1
   server-port=25565
   online-mode=false
   enforce-secure-profile=false
   level-name=weft-api-acceptance
   gamemode=creative
   spawn-protection=0
   ```

3. Run `./gradlew :weft-api-testmod:runServer` in a terminal. Look for `dedicated initializer; late-registration diagnostic OK` (the error names `'testmod'` and `registry is frozen`), `SERVER_DATA reload order OK`, `Done`, and `SERVER_STARTED (dedicated)`. No client entrypoint should run. The dedicated test uses the same API JAR; Shuttle does not pass the test mod's `src/client` outputs to this run.
4. Connect to **127.0.0.1:25565** with the matching `runClient` or a non-Demo Prism instance. Verify `/weftping`, **K** and the three-second HUD, and Ruby on stone. The logs must show both directions on the expected game threads and the explicit `NETWORK` probe on a Netty I/O thread. Use the dedicated server's logs to distinguish this from an integrated game. If needed, use the server console to `op Dev` (or the actual test player's name) for the admin-only manual checks, then `deop` afterward.
5. Try the same address with a clean, non-Demo **Vanilla 26.1.2** client that has no Weft component or mods. Expected Configuration disconnect: `Install Weft API and Weft API Test Mod for Minecraft 26.1.2 to join this server.` A generic login failure does **not** verify this check. Type `stop` in the server console when finished.

`requireClientReceiver` makes the test mod fail early before registry sync when the peer does not advertise `testmod:pong`. It is not authentication and does not synchronize custom registries; install the same mods on both peers. Other mods can use optional channels via `canSend` without requiring every player to advertise their receivers.

For a packaged dedicated run, use `:weft-loader:stageServerRuntime`, Mojang's **inner** server JAR and its matching libraries as described in the [loader guide](../README.md#test-4-dedicated-server), then place both acceptance JARs in the server working directory's `mods/`. `WeftServer --initSettings` alone verifies startup/entrypoint order but does not start a world or listen on TCP. To check class isolation for a packaged run, add `-Xlog:class+load=info:file=classes.log` to that Java invocation and look for unexpected `net.minecraft.client.`, `dev.weft.api.client.`, or `dev.weft.testmod.client.` class loads.

## Prism packaged client

For a local install, use the same artifacts as `assemble`:

```sh
./gradlew publishLauncherTest generateLauncherProfiles -PweftMavenRepoUrl=http://127.0.0.1:8765/
jwebserver -b 127.0.0.1 -p 8765 -d "$PWD/build/maven"
```

1. In Prism, create a clean Minecraft **26.1.2** instance on Java **25**. Import [`build/launcher/prism/dev.weft.loader.json`](../build/launcher/prism/dev.weft.loader.json) using **Edit Instance → Version → Import Components**. Verify Weft **0.2.0** appears after Minecraft. Do not add another loader.
2. Copy **only** `weft-api-0.2.0.jar` and `weft-api-testmod-1.0.0.jar` from the build into the instance's `.minecraft/mods/`. Compare their hashes to the originals (`Get-FileHash` in PowerShell, `sha256sum` on Linux). Do not put the API on the application classpath; the launcher component supplies only the loader and its runtime dependencies.
3. Launch and check the Prism console for both mod discoveries and the API and test mod client entrypoints. The game log should show `Reloading ResourceManager: weft:testmod, vanilla`, `CLIENT_RESOURCES reload order OK`, and `CLIENT_STARTED`. For a startup smoke only, the launcher's official **Play Demo** option works without an account. Use a signed-in instance to verify the authenticated path or join a server.

## Troubleshooting

- **Wrong Java / missing files:** select a Java 25 JDK in the launcher. On the first Gradle run omit `--offline`. For bytecode checks, use the inner server JAR, not Mojang's outer bundle.
- **Duplicate mod or unresolved dependency:** remove stale `0.1.0` copies and individual API modules from the test profile. Do not install `-sources` or `-javadoc` JARs. Shuttle already supplies `weftMod` dependencies to dev runs. If the mod is absent in Prism, confirm that you used the instance's actual game directory, not the shared launcher data folder.
- **Prism cannot fetch Weft:** keep the loopback Maven server running until the launcher downloads the dependencies, or generate the component for the intended HTTPS Maven read URL. A generated loopback component is for the machine serving `build/maven`, not a public release.
- **No text/texture/tabs:** verify `weft:testmod` in the resource reload log; check for missing models or textures. Creative page controls show only when an extra tab has entries. If the title widget is missing, dismiss accessibility onboarding and return to the title screen.
- **No pong:** distinguish `/weftping` (chat) from **K** (typed packets/HUD). Close menus, check the key binding, and check that both peers have the same API/test JARs. `Server did not advertise testmod:ping` means that connection cannot send the packet. Shuttle's local identity can log harmless 401/Realms warnings; a launcher account is a separate concern.
- **Stone unchanged:** hold Ruby, use plain stone within reach, and check that you may build there. Weft does not bypass Vanilla's range, spectator, block or spawn-protection rules.
- **No listener:** an EULA guidance line is not a successful start even if Gradle says `BUILD SUCCESSFUL`. Check the EULA file in the actual server working directory, the bind address and that the port is free.
