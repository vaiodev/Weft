package dev.weft.loader.launch;

import dev.weft.loader.WeftException;
import dev.weft.loader.WeftLog;
import dev.weft.loader.mod.ModDiscovery;
import dev.weft.loader.mod.ModMetadata;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Checks installed mods without starting the game or executing mod code. */
public final class WeftCheck {
    private static final String USAGE = """
            Usage: weft-check [--side client|server|both] [--write-lock FILE | --verify-lock FILE] <mods-directory>
            Checks an existing mods folder for this Weft build. Default side: client.
            --write-lock    Save a new lock with SHA-256 JAR fingerprints after a successful check.
            --verify-lock   Check for drift and repeat the same side checks saved in the lock.
            Does not start Minecraft or modify the mods directory. Use the same Java as the game.
            Exit codes: 0 passed, 1 check failed, 2 invalid arguments.
            """;

    private WeftCheck() {}

    public static void main(String[] args) {
        if (args.length == 1 && (args[0].equals("--help") || args[0].equals("-h"))) {
            System.out.print(USAGE);
            return;
        }
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            WeftLog.error(e.getMessage());
            System.err.print(USAGE);
            System.exit(2);
            return;
        }
        try {
            if (!check(options)) System.exit(1);
        } catch (IOException | WeftException e) {
            WeftLog.error(e.getMessage());
            System.exit(1);
        }
    }

    private static boolean check(Options options) throws IOException {
        var build = WeftLauncher.buildInfo();
        var minecraft = build.getProperty("minecraftVersion");
        var weft = build.getProperty("weftVersion");
        var loaderRoot = WeftLauncher.loaderRoot();
        WeftLog.info("Modpack check: Weft " + weft + " / Minecraft " + minecraft + " / Java " + Runtime.version().feature()
                + " (Fabric Loader compatibility " + ModDiscovery.FABRIC_COMPATIBILITY_VERSION + ")");

        var lock = options.lock();
        var expected = lock != null && !lock.write() ? ModpackLock.read(lock.path()) : null;
        var sides = options.sides();
        if (expected != null) {
            var lockedSides = expected.sides();
            if (sides != null && !sides.equals(lockedSides)) {
                throw new WeftException("--side does not match the sides in " + lock.path()
                        + "; omit --side to use the sides saved in the lock");
            }
            sides = lockedSides;
        } else if (sides == null) {
            sides = List.of(LaunchSide.CLIENT);
        }

        var installed = ModDiscovery.listInstalled(options.modsDir());
        var platform = ModDiscovery.builtins(minecraft, weft);
        var hashes = lock == null ? Map.<String, String>of() : ModpackLock.fingerprint(installed.jars());
        if (expected != null) expected.verifyInputs(platform, hashes);
        var resolved = new LinkedHashMap<String, List<ModpackLock.ResolvedMod>>();
        // Jar-in-Jar resolution still needs real files, but must not create or prune the game's cache.
        Path scratch = Files.createTempDirectory("weft-check-");
        try {
            boolean passed = true;
            for (LaunchSide side : sides) {
                WeftLog.info("Checking " + side.id() + " modpack");
                try {
                    var mods = ModDiscovery.inspect(installed, scratch, minecraft, weft, side, loaderRoot);
                    checkResources(side, mods);
                    if (lock != null) resolved.put(side.id(), mods.stream().map(ModpackLock.ResolvedMod::of).toList());
                    WeftLog.info("PASS [" + side.id() + "]: " + mods.size() + " active mod(s), including bundled mods");
                } catch (WeftException | IOException e) {
                    WeftLog.error("FAIL [" + side.id() + "]:\n" + e.getMessage());
                    passed = false;
                }
            }
            if (!passed) return false;
        } finally {
            try {
                try (var files = Files.newDirectoryStream(scratch)) {
                    for (Path file : files) Files.deleteIfExists(file);
                }
                Files.deleteIfExists(scratch);
            } catch (IOException e) {
                WeftLog.warn("Could not clean temporary modpack check files in " + scratch + ": " + e.getMessage());
            }
        }
        if (expected != null) {
            expected.verifyResolution(resolved);
            WeftLog.info("PASS [lock]: " + hashes.size() + " JAR(s) and resolved mod lists match " + lock.path());
        } else if (lock != null) {
            ModpackLock.write(lock.path(), options.modsDir(), platform, hashes, resolved);
            WeftLog.info("Wrote modpack lock: " + lock.path());
        }
        return true;
    }

    private static void checkResources(LaunchSide side, List<ModMetadata> mods) throws IOException {
        var problems = new ArrayList<String>();
        try {
            WeftLauncher.accessWideners(mods);
        } catch (WeftException e) {
            problems.add(e.getMessage());
        }
        try {
            WeftMixins.checkConfigs(side, mods);
        } catch (WeftException e) {
            problems.add(e.getMessage());
        }
        WeftException.throwIfAny(problems, "mod resource problems");
    }

    private record LockOption(Path path, boolean write) {}

    private record Options(Path modsDir, List<LaunchSide> sides, LockOption lock) {
        static Options parse(String[] args) {
            Path directory = null;
            List<LaunchSide> sides = null;
            LockOption lock = null;
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if (arg.equals("--side")) {
                    if (sides != null || ++i == args.length) {
                        throw new IllegalArgumentException("Pass --side once with client, server or both");
                    }
                    sides = switch (args[i]) {
                        case "client" -> List.of(LaunchSide.CLIENT);
                        case "server" -> List.of(LaunchSide.SERVER);
                        case "both" -> List.of(LaunchSide.CLIENT, LaunchSide.SERVER);
                        default -> throw new IllegalArgumentException("Unknown side '" + args[i] + "'; expected client, server or both");
                    };
                } else if (arg.equals("--write-lock") || arg.equals("--verify-lock")) {
                    if (lock != null || ++i == args.length || args[i].startsWith("-") || args[i].isBlank()) {
                        throw new IllegalArgumentException("Pass either --write-lock FILE or --verify-lock FILE once");
                    }
                    lock = new LockOption(Path.of(args[i]).toAbsolutePath().normalize(), arg.equals("--write-lock"));
                } else if (directory != null || arg.startsWith("-") || arg.isBlank()) {
                    throw new IllegalArgumentException("Unexpected argument '" + arg + "'");
                } else {
                    directory = Path.of(arg).toAbsolutePath().normalize();
                }
            }
            if (directory == null || !Files.isDirectory(directory)) {
                throw new IllegalArgumentException("Pass an existing mods directory" + (directory == null ? "" : ": " + directory));
            }
            return new Options(directory, sides, lock);
        }
    }
}
