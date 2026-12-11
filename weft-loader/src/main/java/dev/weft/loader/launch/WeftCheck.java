package dev.weft.loader.launch;

import dev.weft.loader.WeftException;
import dev.weft.loader.WeftLog;
import dev.weft.loader.mod.ModDiscovery;
import dev.weft.loader.mod.ModMetadata;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Checks installed mods without starting the game or executing mod code. */
public final class WeftCheck {
    private static final String USAGE = """
            Usage: weft-check [--side client|server|both] <mods-directory>
            Checks an existing mods folder for this Weft build. Default side: client.
            Does not start Minecraft or write to the profile. Use the same Java as the game.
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
        // Jar-in-Jar resolution still needs real files, but must not create or prune the game's cache.
        Path scratch = Files.createTempDirectory("weft-check-");
        try {
            boolean passed = true;
            for (LaunchSide side : options.sides()) {
                WeftLog.info("Checking " + side.id() + " modpack");
                try {
                    var mods = ModDiscovery.inspect(options.modsDir(), scratch, minecraft, weft, side, loaderRoot);
                    checkResources(side, mods);
                    WeftLog.info("PASS [" + side.id() + "]: " + mods.size() + " active mod(s), including bundled mods");
                } catch (WeftException | IOException e) {
                    WeftLog.error("FAIL [" + side.id() + "]:\n" + e.getMessage());
                    passed = false;
                }
            }
            return passed;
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

    private record Options(Path modsDir, List<LaunchSide> sides) {
        static Options parse(String[] args) {
            Path directory = null;
            List<LaunchSide> sides = null;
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
                } else if (directory != null || arg.startsWith("-") || arg.isBlank()) {
                    throw new IllegalArgumentException("Unexpected argument '" + arg + "'");
                } else {
                    directory = Path.of(arg).toAbsolutePath().normalize();
                }
            }
            if (directory == null || !Files.isDirectory(directory)) {
                throw new IllegalArgumentException("Pass an existing mods directory" + (directory == null ? "" : ": " + directory));
            }
            return new Options(directory, sides == null ? List.of(LaunchSide.CLIENT) : sides);
        }
    }
}
