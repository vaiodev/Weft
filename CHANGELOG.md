# Changelog

## Unreleased

Changes since Weft 0.2.0. None of these change the mod manifest format.

### Players

- **`weft-check`.** Check installed Weft and Fabric mods for a client, dedicated server, or both before launching. The standalone tool uses the actual resolver, checks access wideners and Mixin config resources, and needs no Minecraft installation or EULA. It leaves the profile untouched and returns a failure status for CI.
- **Modpack locks.** `weft-check --write-lock FILE` records SHA-256 hashes and the resolved mods per side. `--verify-lock FILE` detects missing, extra and changed JARs, even if a mod's version string did not change.
- **All problems at once.** Weft reads every JAR in `mods/`, every access widener and every requirement before it stops, and lists all broken files, duplicate IDs and unmet dependencies together instead of one per launch.
- **Error window.** If the client cannot start because of a mod problem, Weft shows the report in a window. The window can open the mods folder and copy the report, and is shown in German on German systems. Turn it off with `-Dweft.errorDialog=false`.
- **Clearer messages.**
  - Missing or mismatched `minecraft`, `java`, Weft loader, Fabric API and Weft API requirements say how to fix them.
  - A requirement installed only for the other side, or a likely typo in a mod ID, is pointed out.
  - Duplicate mods show both versions.
  - Fabric Loader, Minecraft or Weft JARs in `mods/` are recognised, and so are Forge, NeoForge and Quilt mods.
  - Files in `mods/` that are not loaded (disabled mods, resource packs) are listed in the log with the reason.
- **Crash reports** list **Suspected Mods** (mods whose classes are in the stack trace), **Mixins in Stacktrace** (Mixins applied to those classes, with their mod) and the path of the Weft log.
- **`logs/weft.log`.** Weft logs before Minecraft starts its own logging, so its lines were missing from `logs/latest.log`. They are now also written to `logs/weft.log`, and the previous launch's log is kept as `logs/weft-previous.log`.
- **`/weft mods`** lists the active mods: as a client command, and on dedicated servers for operators and the console.
- **Fabric client initialization.** If Fabric API delays the registry freeze, Fabric client entrypoints run after common initialization but before the freeze. Native Weft client entrypoints still run after registry bootstrap.

### Performance and housekeeping

- The class loader indexes classpath archives by directory, so each class and resource lookup reads only the archives that can contain it.
- Mod JARs are read in parallel.
- The log shows how long Weft took to prepare mods and which mods spent at least 250 ms in a given initialization phase. `-Dweft.startupReport=true` also saves a ranked JSON breakdown of actual Weft and Fabric startup entrypoint attempts (including failures) to `logs/weft-startup.json`.
- Cached nested JARs in `.weft/nested/` that no launch used for 30 days are deleted. A cached JAR whose contents no longer match is extracted again.
- Dependency cycle warnings name only the mods in the cycle.

### Mod developers

- **Block-break events.** Veto an actual player block break or observe a successful one after Vanilla handles tools and drops. `BlockBreakEvents` provides the original state and block entity on the logical server, without a custom Mixin.
- Shuttle's `validateModJson` reports every manifest problem at once, and fails the build when an entrypoint is abstract, not public, has no public no-argument constructor or does not implement its phase's interface. These problems used to show up only when the game started.
- The loader compiles with `-Xlint:deprecation`. Its intentional implementations of deprecated Fabric APIs are marked as such.
- GitHub Actions builds and tests every push on Linux and Windows and caches Minecraft downloads. Dependabot keeps the Actions up to date.
