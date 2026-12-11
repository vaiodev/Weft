# Weft

Weft is a client and dedicated-server mod loader for **Minecraft: Java Edition 26.1.2**. It is not a standalone launcher. Client launchers resolve Minecraft and its libraries and invoke `dev.weft.loader.launch.WeftClient`. For a dedicated server, invoke `dev.weft.loader.launch.WeftServer` with Mojang's extracted server JAR and libraries.

Weft uses SpongePowered Mixin to apply loader and mod hooks before the JVM defines their targets. Minecraft 26.1.2 is unobfuscated: Weft uses the shipped `official` names and does not remap older mods. Weft reads a mod's declared Mixin refmap from that mod's own JAR. Modrinth App integration is not implemented.

For unmodified Fabric 26.1.2 mods alongside Weft mods, see the [Fabric installation and tested compatibility](docs/fabric-26.1.2.md). Install Fabric API if the mod needs it, but do not install a second loader in the same profile.

**Weft API 0.2.0** is a single installable mod JAR. Mods can use its API without writing any Mixins. See the [API guide](weft-api/README.md), [Fabric-to-Weft migration and line counts](docs/migrate-fabric-to-weft.md), [verified selectors](weft-api/selectors-26.1.2.md), and the [unpublished test mod and acceptance runs](weft-api-testmod/README.md).

## Why try Weft?

- **Check a modpack before a launch or server rollout.** [`weft-check`](#check-a-modpack-before-launch) checks both sides offline with Weft's real resolver, without starting Minecraft or touching your profile.
- **Catch unintended modpack changes.** Save a [modpack lock](#lock-a-tested-modpack) and verify it in CI or on a new server. Even a different JAR with the same mod version is detected.
- **Find slow initializers.** The optional [startup report](#find-slow-startup-mods) ranks the Weft and Fabric mods that actually ran in each startup phase.
- **Fix startup failures with fewer restarts.** Weft reports broken JARs and duplicate IDs together, and lists missing dependencies, incompatible versions and wrong-side installs with specific hints. Its crash reports show suspect mods and the Mixins applied to classes in the stack trace.
- **Write fewer custom Mixins.** For example, [block-break events](weft-api/README.md#protect-and-track-block-breaks-without-a-mixin) let a mod protect a block or react to a completed break without patching Minecraft's mining code.
- **Keep compatible Fabric mods while using Weft's tooling.** Weft loads both manifest formats and checks them against the same set of mods. Check the [tested versions and limits](docs/fabric-26.1.2.md); support is not equivalent to running every Fabric pack on Fabric Loader.

## Check a modpack before launch

Get the `weft-check` artifact from a successful [GitHub Actions build](https://github.com/vaiodev/Weft/actions/workflows/build.yml), or run `./gradlew :weft-loader:modCheckDistribution` to create `weft-loader/build/distributions/weft-check-0.2.0.zip`. Extract the ZIP and run the appropriate script from the extracted folder. Point `JAVA_HOME` or `PATH` at Java 25, ideally the same Java runtime your profile uses.

```sh
./bin/weft-check --side both '/path/to/profile/mods'
```

```powershell
.\bin\weft-check.bat --side server 'C:\Minecraft\my server\mods'
```

Pass the **existing `mods` folder**, not the entire Minecraft profile. The default is `--side client`. `--side both` checks the same folder independently for client and dedicated server, even if the first check fails. Run the check separately for each folder if you ship different client and server packs.

The report checks both manifest formats, declared dependencies and incompatibilities, bundled mods, access widener syntax, and whether declared Mixin configs can be read from their own JAR. The command does not run game or mod code, download anything, or write to the profile. It uses an operating-system temporary directory for nested JARs and cleans it up when the check finishes. **A pass does not verify Mixin targets, runtime compatibility or gameplay.** For scripts and CI, the exit status is `0` if all selected checks pass, `1` if any check fails, or `2` for invalid arguments.

### Lock a tested modpack

After testing a pack, save a lock from its unchanged `mods` folder. Check a copy against that file before distributing it or deploying it to a server:

```sh
./bin/weft-check --side both --write-lock ./pack.lock.json ./staging/mods
./bin/weft-check --verify-lock ./pack.lock.json /srv/minecraft/mods
```

On Windows, use `.\bin\weft-check.bat` with the same options. Use `--side server` to lock a server-only pack, or make separate locks for separate folders. Verification repeats the side checks saved in the lock; if you pass `--side`, it must match. The lock is written only after all selected checks pass, to a new file outside `mods/`. It never overwrites an existing lock. Commit the lock with the release or store it with the known-good pack; verify the staged copy before switching over.

The lock stores Weft, Minecraft and Fabric compatibility versions and the Java major version, exact top-level JAR filenames and SHA-256 hashes, and the resolved mod order and bundled sources for each checked side. All top-level `.jar` files count, including other-side mods; nested bytes are covered by the containing JAR's hash. It ignores disabled JARs, non-JAR files and subdirectories. The JSON has no timestamps or absolute paths, so identical packs with identical version pins produce the same lock in different directories. Verification reports missing, extra and byte-changed JARs and exits `1` on drift. Keep the folder stable during each check. This does not install mods, check configs or worlds, or replace a play test.

## Find slow startup mods

Add **`-Dweft.startupReport=true`** to the Minecraft profile's JVM arguments, or before the server main class in the `java` command. Weft writes `<gameDir>/logs/weft-startup.json` and updates it after each phase, including a phase that failed. Each profiled launch replaces the previous report; copy it first if you want to compare before and after a pack update.

The report lists `preLaunch`, `main` and the side-specific phases in execution order. Each phase lists the mods that actually attempted an entrypoint, ranked by cumulative `durationMillis`, with the entrypoint and failure counts. On clients where Fabric API delays the registry freeze, the early Fabric `client` phase is shown separately from the later native Weft `client` phase. The report contains no launcher arguments.

These are wall-clock times for resolving, constructing and calling startup entrypoints, including work they wait for. They do not measure all startup work (such as later resource reloads), async work after an entrypoint returns, or FPS. Use the report to decide what to investigate, not to infer how much faster the game would start without a particular mod.

## Build

Use the Gradle 9.2.1 wrapper. Install a Java 25 JDK (HotSpot), either for Gradle itself or as a detected toolchain. Shuttle reads `javaVersion.majorVersion` from the selected version JSON in [Mojang's Piston Meta manifest](https://piston-meta.mojang.com/mc/game/version_manifest_v2.json). For 26.1.2 this is Java 25 (`java-runtime-epsilon`). The loader and API builds also target Java 25.

```sh
./gradlew check assemble
```

On Windows, use `./gradlew.bat` in PowerShell wherever this guide shows `./gradlew`. If a source archive did not preserve executable permissions on Linux or macOS, run `chmod +x gradlew` first. `./gradlew sourceDistribution` builds `build/distributions/weft-0.2.0-source.zip` without runtime files or caches.

Install `weft-api/build/libs/weft-api-0.2.0.jar` in the game's `mods/` alongside mods that depend on it. Do not install the individual API module JARs. The loader, `weft-bootstrap`, Mixin and ASM are launcher libraries, not mods. The legacy `example-mod` can still run without Weft API; for the API acceptance test install `weft-api-testmod/build/libs/weft-api-testmod-1.0.0.jar` alongside the API.

## Develop a mod with Shuttle

Start with the [standalone template](weft-example-mod/README.md). Its [`settings.gradle.kts`](weft-example-mod/settings.gradle.kts) uses the Weft **read** repository to resolve the Shuttle marker `dev.weft.shuttle:dev.weft.shuttle.gradle.plugin:0.2.0` and the implementation `dev.weft:shuttle:0.2.0`. Maven Central supplies the plugin's Gson dependency.

Set `weftMavenRepoUrl` in the Gradle user-home `gradle.properties` or `WEFT_MAVEN_REPO_URL` in the shell to the published HTTPS URL. For local development you can use a `file:` URL for `build/maven` after `./gradlew publishLauncherTest`. Shuttle reads the same setting for `weft-loader`, `weft-bootstrap`, and `weftMod` dependencies from Weft; do not use the publishing URL or credentials. Shuttle adds project repositories for its verified local Minecraft module, the Fabric Maven Mixin module, and Maven Central, so do not use `FAIL_ON_PROJECT_REPOS` or `PREFER_SETTINGS` with this setup. The template's pinned Foojay settings plugin allows Gradle to obtain a matching JDK if it cannot find one locally.

`build.gradle.kts`:

```kotlin
plugins { id("dev.weft.shuttle") version "0.2.0" }

version = "1.0.0"

weft {
    minecraft.set("26.1.2")
    loader.set("0.2.0")
    splitEnvironmentSourceSets() // use src/client for physical-client-only code
}

dependencies { add("weftMod", "dev.weft:weft-api:0.2.0") }
```

Declare `"weft-api": "0.2.0"` in the mod manifest's `depends`. A mod using only the API can use `"mixins": []`.

| Task | What it does |
| --- | --- |
| `runClient` | Starts as local player `Dev` in `run/`, loading the mod directly from compiled classes and processed resources. Close the client window to finish. |
| `runServer` | Uses Mojang's extracted server and libraries in `run-server/`. If `eula.txt` is missing or not accepted, it prints instructions and does not start Minecraft or write the file. |
| `runDatagen` | Bootstraps registries headlessly with the combined Weft API. Writes the mod's generated resources to `build/generated/weft` by default; no game window or server. |
| `runClient --prepare-only`, `runServer --prepare-only`, `runDatagen --prepare-only` | Verify and warm the respective caches without starting a game process or writing `eula.txt`. |
| `genSources` | Decompiles the client JAR (which also contains common and dedicated-server classes). Reload the Gradle project with dependency sources enabled in IntelliJ. |
| `genIntellijRuns` | Writes **Weft Client** and **Weft Server** under `.idea/runConfigurations/`. They delegate to the Gradle tasks, keeping the same toolchain and runtime. |
| `validateModJson` / `check` | Checks the processed manifest and finds its entrypoint `.class` files and Mixin JSONs in this mod's own outputs. |
| `build` | Produces a normal mod JAR in `build/libs/`, without bundling Minecraft, Weft, Mixin, or the project's other libraries. |

Minecraft, Mojang's selected libraries, the initializer interfaces and Mixin annotations are available at compile time. `weftMod` resolves non-transitive mod JARs for compilation and passes those same JARs to Weft in dev runs, **not** on the application classpath. Install those dependencies in `mods/` when not using Shuttle. `splitEnvironmentSourceSets()` adds `src/client` to the packaged JAR and to `runClient`, but not to `runServer`. `mixinExtras.set(true)` adds the MixinExtras compile helper for mods with their own Mixins. The loader includes the original MixinExtras 0.5.5 as the runtime fallback. Shuttle does not generate mappings or refmaps.

The shared cache is `$GRADLE_USER_HOME/caches/weft-shuttle/` (by default `~/.gradle/caches/weft-shuttle/`). Mojang's top-level manifest comes over HTTPS and has no published digest. Its version JSON, download sizes when provided, and published SHA-1s are checked, including the server bundle, libraries, asset index, and asset objects. The bundle indexes provide SHA-256 for the inner server and extracted libraries. For IntelliJ, the verified client and `-sources.jar` are available as `dev.weft.minecraft:client:26.1.2` in the cache's local `maven/` repository. Shuttle pins [Vineflower 1.12.0](https://repo.maven.apache.org/maven2/org/vineflower/vineflower/1.12.0/) and checks the [published JAR SHA-256](https://repo.maven.apache.org/maven2/org/vineflower/vineflower/1.12.0/vineflower-1.12.0.jar.sha256) before executing it. The sources cache also checks the generated JAR's digest. Keep these Minecraft artifacts local; they are not published with Shuttle or your mod.

After the relevant tasks and Gradle dependencies have been warmed online, use `--offline` with the same Gradle user home. This controls artifact provisioning, not Minecraft's in-game network requests.

### How loading works

- On the client, Weft reads `--gameDir PATH` or `--gameDir=PATH`, falling back to the working directory. The dedicated server always uses the working directory. Weft passes the original `String[]` to Minecraft without logging it.
- Weft finds the game JAR on `java.class.path` by its main class: `net.minecraft.client.main.Main` or `net.minecraft.server.Main`. On the server it rejects both the client JAR (which also contains server classes) and Mojang's outer server bundle. It checks `version.json` inside the game JAR, not `--version`.
- `WeftClassLoader` reads the game and active mods, applying Mixin before defining target classes. The loader, the three initializer contracts in `weft-bootstrap`, ASM and Mixin stay parent-owned. Minecraft-linked API classes are Weft-owned. The game and entrypoints run with Weft as the thread context class loader. Use one Minecraft launch per JVM.
- Shuttle passes dependency JARs via `-Dweft.dev.jars=<JAR paths>` and the development mod via `-Dweft.dev.mods=<output paths>`, separated by the platform path separator (`;` on Windows, `:` elsewhere). Exactly one output root contains `weft.mod.json`. Do not add those JARs or directories to the application classpath separately. Ordinary directories in `mods/` are not treated as mods.
- `main` runs once after the built-in registries are populated and before they freeze. `client` runs once at the end of `ClientBootstrap.bootstrap()`. If another mod moves the freeze after that hook, Fabric `client` entrypoints run after `main` and before the freeze, while native Weft `client` entrypoints wait for registry bootstrap to return. `server` runs once in dedicated `Main.main`, just after `Bootstrap.validate()` and before opening the world or listener; single-player does not run this phase. Within each dispatch, a mod's `depends` and installed `recommends` run before it; otherwise Weft keeps discovery order and each manifest's array order. A dependency cycle is logged as a warning and its members keep discovery order.
- Every crash report and system report lists the active Weft mods under **Weft Mods**, including which mod bundled a nested one. Crash reports also list **Suspected Mods**, the mods whose own classes appear in the stack trace, and **Mixins in Stacktrace**: for each class in the crash's stack trace, causes and suppressed exceptions, the Mixins applied to it with their config and mod.
- Weft reads every JAR in `mods/` and checks every requirement before failing, so one launch reports all broken files, duplicate IDs and unmet dependencies together. Well-known requirements (`minecraft`, `java`, Fabric API, Weft API) and mods installed only for the other side get a short hint on how to fix them.
- If the client cannot start because of a mod problem, Weft shows the same report in a window with buttons to copy the report and open the mods folder. The window is not shown on a dedicated server, without a display, or in Shuttle development runs; pass `-Dweft.errorDialog=false` to turn it off or `true` to force it.
- Weft logs before Minecraft starts its own logging, so its lines are not in `logs/latest.log`. They also go to `<gameDir>/logs/weft.log`; the previous launch's file is kept as `weft-previous.log`; share both files when reporting a problem.
- The log names how long Weft took to prepare mods and run each initialization phase, and lists mods that spent at least 250 ms in entrypoints in that phase.
- Unused nested JARs in `<gameDir>/.weft/nested/` are deleted after 30 days. Each launch refreshes the files it uses.
- With Weft API installed, `/weft mods` lists the active mods in initialization order: as a client command for the local game, and on a dedicated server for operators (permission level 2) and the console.

### Mod format

Use the complete [`example-mod/src/main/resources/weft.mod.json`](example-mod/src/main/resources/weft.mod.json) as a reference. Shuttle's `processResources` substitutes the literal `${version}` with `project.version` in the root manifest. All shown fields and all three entrypoint arrays are required; arrays and `depends` may be empty. IDs must match `[a-z0-9_-]{2,64}`. `minecraft` and `weft` are reserved dependency IDs.

`environment` may be `*`, `client`, or `server`. Opposite-side mods are checked for valid metadata and duplicate IDs, but are not added to Weft's classpath, are not counted as dependencies, and do not register Mixins. Install only JARs with `weft.mod.json` or `fabric.mod.json` at the root. If both are present, Weft uses `weft.mod.json`.

`mixins` lists Mixin JSON files by path inside the declaring JAR or development outputs, with no leading slash. Config names must be unique among active mods and the loader. Within a config, use `mixins` for shared targets, `client` for client-only targets, and `server` for dedicated-server-only targets. See [`examplemod.mixins.json`](example-mod/src/main/resources/examplemod.mixins.json). Put Mixin classes in their own package and use `remap = false`. Compile against Mixin without bundling it.

Version constraints in `depends`, `breaks` and `recommends` accept `*`, an exact version (with optional `=`), `>`, `>=`, `<`, `<=`, `^` (`^1.2.3` = `>=1.2.3 <2.0.0`, `^0.2.3` = `>=0.2.3 <0.3.0`) and `~` (`~1.4.2` = `>=1.4.2 <1.5.0`) with a dotted numeric version, or numeric wildcards such as `1.2.x`. Space-separated comparators must all match (`>=0.2.0 <0.4.0`); `||` separates alternatives. Ordered comparisons handle prereleases and ignore build metadata. Non-numeric versions can only be matched exactly.

Optional manifest fields:

| Field | Meaning |
| --- | --- |
| `breaks` | `{ "id": "constraint" }`. Weft refuses to start when a listed mod is present in a matching version. |
| `recommends` | `{ "id": "constraint" }`. A missing or mismatched mod only logs a warning; an installed one initializes first. |
| `accessWidener` | Resource path of an access widener (`accessWidener v2 named` header, Minecraft's shipped internal names). `accessible`, `extendable` (classes, methods) and `mutable` (fields) apply at class-load time. Set `weft { accessWidener.set(file("src/main/resources/<mod>.accesswidener")) }` in Shuttle to compile against the widened game. |
| `jars` | Nested JARs such as `["META-INF/jars/lib.jar"]`. A nested Weft or Fabric manifest declares a mod; JARs with neither join the classpath as libraries. An active top-level mod wins over a bundled copy; otherwise the highest compatible reachable nested version wins. Weft extracts them to `<gameDir>/.weft/nested/`. With Shuttle, add the dependency to `weftInclude`; `validateModJson` checks that each included file is listed. |

Entrypoints are binary class names from the mod's own JAR or development outputs. Each class must be public and have a public no-argument constructor. Implement `dev.weft.api.ModInitializer` for `main`, `ClientModInitializer` for `client`, or `DedicatedServerModInitializer` for `server`. The combined API also offers `ContextualModInitializer` for `main` and `DatagenInitializer` for the optional [`entrypoints.datagen`](docs/migrate-fabric-to-weft.md#run-and-package-datagen) array. Shuttle supplies the bootstrap contracts; use `weftMod` for the API and do not bundle it. Mods execute as code in the game JVM: a `SecureClassLoader` does not sandbox them. Install only mods you trust.

## Verify the Mixin targets

The [26.1.2 selector guide](weft-api/selectors-26.1.2.md) lists a `javap -p -c -s` command before each target, the exact selectors, and why those points were chosen. Use JDK 25 and Mojang's **inner** dedicated-server JAR (not the bundle). Recheck the bytecode before changing a selector or updating Minecraft.

## Launcher deliverables and publishing

`./gradlew generateLauncherProfiles` produces the complete files below. Both lists include `weft-loader`, `weft-bootstrap`, and the resolved versions of `net.fabricmc:sponge-mixin` and ASM, **not** `weft-api`. Gson comes from the inherited Minecraft 26.1.2 libraries. The generator writes Maven coordinates, repository bases, direct artifact URLs, sizes, and SHA-1 hashes.

| Launcher | Generated file |
| --- | --- |
| Vanilla | `build/launcher/vanilla/weft-loader-0.2.0-26.1.2.json` |
| Prism / MultiMC | `build/launcher/prism/dev.weft.loader.json` |

Supply these settings through environment variables or your user-level `~/.gradle/gradle.properties`. Do not put credentials in the project's `gradle.properties`, command-line arguments, or generated JSON.

| Gradle property | Environment variable | Purpose |
| --- | --- | --- |
| `weftMavenRepoUrl` | `WEFT_MAVEN_REPO_URL` | HTTPS Maven repository that launchers can read without credentials; loopback HTTP is allowed for local testing |
| `weftMavenPublishUrl` | `WEFT_MAVEN_PUBLISH_URL` | HTTPS Maven deployment endpoint; setting this enables the `Weft` publishing repository |
| `weftMavenUsername` | `WEFT_MAVEN_USERNAME` | Publishing username, if required |
| `weftMavenPassword` | `WEFT_MAVEN_PASSWORD` | Publishing password or token, if required |

With those settings configured, publish the loader, bootstrap contracts, API, Shuttle implementation and plugin marker, and generate both profiles with:

```sh
./gradlew :weft-api:publishAllPublicationsToWeftRepository :weft-bootstrap:publishAllPublicationsToWeftRepository :weft-loader:publishAllPublicationsToWeftRepository :shuttle:publishAllPublicationsToWeftRepository generateLauncherProfiles
```

Edit `weftVersion` in `gradle.properties` to update the publications, embedded loader version, and launcher profiles together. Also update the Weft and Minecraft dependency pins in the API/test manifests and the template versions as applicable. Publish the exact build used to generate the metadata. Use a new version for changed artifacts rather than overwriting an existing public release that launchers may have cached. In Prism, remove the old Weft component before importing the new JSON; both versions use the same component UID.

## Test 1: Gradle `runClient` (no launcher)

```sh
./gradlew :example-mod:runClient --configuration-cache --warning-mode fail
./gradlew :example-mod:runClient --configuration-cache --warning-mode fail
```

The first run prepares the client, its libraries and natives, assets, and logging configuration. Allow roughly 600 MB and an internet connection on the first run. In 26.1.2 the selected native JARs stay on the classpath, and libraries can extract their binaries to `example-mod/run/natives/` as needed. The second run should print `Reusing configuration cache.` and `0 downloaded` for assets.

Shuttle loads the example from `example-mod/build/classes/` and `example-mod/build/resources/`. No mod JAR is installed in the development run. The example uses the local name `Dev`, not a real account. HTTP 401 or Realms warnings are possible and do not prevent reaching the title screen. If the one-time accessibility screen appears, dismiss it to reach the title screen and trigger the Mixin. Close the window to finish each run. For a separate smoke test of the packaged mod, `./gradlew :weft-loader:runPackagedClient` still launches from a mod JAR in `run/client/mods/` using the legacy checkout-local cache.

## Test 2: Vanilla launcher

For local tests without deploying a public Maven repository, run:

```sh
./gradlew publishLauncherTest generateLauncherProfiles -PweftMavenRepoUrl=http://127.0.0.1:8765/
jwebserver -b 127.0.0.1 -p 8765 -d "$PWD/build/maven"
```

Leave the JDK's local HTTP server running while the launcher downloads Weft. With a published HTTPS repo, use the profiles from the publishing step instead and skip the local server.

1. Start clean Vanilla **26.1.2** once. Close the launcher. Open its Minecraft data directory (`%APPDATA%\.minecraft` on Windows, `~/Library/Application Support/minecraft` on macOS, or `~/.minecraft` on Linux).
2. Copy `build/launcher/vanilla/weft-loader-0.2.0-26.1.2.json` into `versions/weft-loader-0.2.0-26.1.2/` inside that data directory. The folder name and JSON basename must match the `id`. Do not copy or rename the Minecraft client JAR there; the profile inherits the original version's JAR.
3. Reopen the launcher. Under **Installations → New installation**, choose the version `weft-loader-0.2.0-26.1.2`, name the installation `Weft`, and choose a separate game directory. Use the inherited Java runtime or explicitly select Java 25. If the version list is filtered, enable releases and modded versions.
4. Put `example-mod-1.0.0.jar` in that installation's `<gameDir>/mods/`. Play the Weft installation. Use the launcher's game output window for both early Weft logs and the entrypoint and title-screen messages. Minecraft may prefix messages from the hooks with `[STDOUT]`.

If your launcher will not download libraries from loopback HTTP, use a launcher-readable HTTPS repo or prefill its cache: merge `build/maven/dev/weft/` into `libraries/dev/weft/` in the launcher data directory without changing the Maven subdirectories. The launcher still needs network access for any missing third-party libraries.

## Test 3: Prism import

1. Make the Maven files available using the same local server or public repository as above.
2. Create a clean **26.1.2** instance. Open **Edit Instance → Version → Import Components** and select `build/launcher/prism/dev.weft.loader.json`. The list should contain Minecraft 26.1.2 and `Weft` 0.2.0. Weft must be applied after Minecraft; do not install Fabric or another loader on this instance.
3. In the instance settings select a Java 25 runtime, or let a current Prism version select it for you. Open the instance's Minecraft folder from Prism and copy `example-mod-1.0.0.jar` to its `mods/`. Launch and check the Prism console.

For a title-screen smoke test without signing in, you can accept Prism's **Play Demo** prompt when it offers demo mode. This still runs the Weft entrypoints; it does not test an authenticated launch.

MultiMC uses the same component/patch format, but its UI varies by release. If it has no component import action, add `dev.weft.loader.json` to the instance's `patches/` and use a `{"uid":"dev.weft.loader","version":"0.2.0"}` entry after Minecraft in the existing `components` array of that instance's `mmc-pack.json` (with MultiMC closed). Use a MultiMC version that supports Minecraft 26.1.2 and configure Java 25. For the API run rather than the legacy example, follow the [test mod instructions](weft-api-testmod/README.md#prism-packaged-client).

### Expected client result

The client reaches the Minecraft title screen. The console contains these startup lines (actual file paths vary):

```text
[Weft] Weft 0.2.0 / Minecraft 26.1.2 (client)
[Weft] Found mod examplemod 1.0.0 (Example Mod; example-mod-1.0.0.jar)
[Weft] Invoking net.minecraft.client.main.Main
[Weft] Calling main entrypoint examplemod -> dev.weft.examplemod.ExampleMod
[ExampleMod] Hello from Weft!
[ExampleMod] Mixin aktiv!
```

## Test 4: Dedicated server

From the repository root:

```sh
./gradlew :example-mod:runServer
```

The first run prints EULA guidance. If you accept the [Minecraft EULA](https://aka.ms/MinecraftEULA), create `example-mod/run-server/eula.txt` with `eula=true` yourself. For a local test, set `server-ip=127.0.0.1` in `example-mod/run-server/server.properties`. Rerun the task. Expect the example's common `Hello from Weft!` message before Minecraft starts the listener, but no title-screen message. Add a `server` entrypoint to exercise `DedicatedServerModInitializer`. Run from a terminal and type `stop` for a clean shutdown. For standalone server installations, `:weft-loader:stageServerRuntime` still stages Weft and its support libraries; invoke `WeftServer` with those JARs, the inner Minecraft server JAR, and the libraries listed in the bundle. For Fabric API and Lithium, see the [packaged server smoke test](docs/fabric-26.1.2.md#stage-7-evidence-dedicated-server-bootstrap).

`./gradlew check` exercises both launchers in separate JVMs with small fixture JARs and the packaged/dir-backed example. It checks phase order, once-only dispatch, argument forwarding, side isolation, and config diagnostics. It also tests the combined API JAR, event ordering and returns, pack mounting, reload listener ordering and typed payload codecs/negotiation. Shuttle tests checksum failures, bundle extraction, OS rules, and manifest validation. These checks need neither an account nor a graphical session and do not start the real game. Use the [test mod runs](weft-api-testmod/README.md) for in-game verification.

## License

Weft's own code and documentation are licensed under the [Apache License, Version 2.0](LICENSE). Bundled third-party components keep their own licenses; see the [loader's attribution notices](weft-loader/src/main/resources/META-INF/NOTICE-weft-fabric). Minecraft is not included or covered by Weft's license.
