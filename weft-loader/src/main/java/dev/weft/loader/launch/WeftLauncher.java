package dev.weft.loader.launch;

import dev.weft.loader.WeftException;
import dev.weft.loader.WeftLog;
import dev.weft.loader.access.AccessWidener;
import dev.weft.loader.fabric.FabricLaunch;
import dev.weft.loader.mod.ModDiscovery;
import dev.weft.loader.mod.ModMetadata;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Properties;

final class WeftLauncher {
    /** Set just before Minecraft's main method runs; later failures belong to the game's own crash handling. */
    private static volatile boolean gameStarted;

    private WeftLauncher() {}

    static void launch(LaunchSide side, String[] args) throws Throwable {
        launch(side, args, null);
    }

    static void launchDatagen(Path destination) throws Throwable {
        launch(LaunchSide.CLIENT, new String[0], destination);
    }

    private static void launch(LaunchSide side, String[] args, Path datagenDestination) throws Throwable {
        try {
            launchGame(side, args, datagenDestination);
        } catch (WeftException e) {
            WeftLog.error(e.getMessage());
            if (datagenDestination == null && !gameStarted) {
                ErrorDialog.show(side, versionForDialog(), e.getMessage(), modsDirForDialog(side, args));
            }
            throw e;
        } catch (IOException e) {
            WeftLog.error(e.toString());
            if (datagenDestination == null && !gameStarted) {
                ErrorDialog.show(side, versionForDialog(), e.getMessage(), modsDirForDialog(side, args));
            }
            throw e;
        }
    }

    private static void launchGame(LaunchSide side, String[] args, Path datagenDestination) throws Throwable {
        long started = System.nanoTime();
        Path gameDir = side == LaunchSide.CLIENT ? WeftClient.gameDirectory(args) : Path.of("").toAbsolutePath();
        if (datagenDestination == null) {
            WeftLog.openFile(gameDir.resolve("logs").resolve("weft.log"));
        }
        Properties build = buildInfo();
        String weftVersion = build.getProperty("weftVersion");
        String minecraftVersion = build.getProperty("minecraftVersion");
        var startup = datagenDestination == null ? StartupReport.open(gameDir, side, weftVersion, minecraftVersion)
                : StartupReport.DISABLED;
        var game = GameLocator.locate(System.getProperty("java.class.path"), minecraftVersion, side);
        WeftLog.info("Weft " + weftVersion + " / Minecraft " + game.minecraftVersion() + " ("
                + (datagenDestination == null ? side.id() : "datagen") + ")");
        WeftLog.info("Minecraft " + side.id() + ": " + game.gameJar());
        Path weftRoot = loaderRoot();
        var mods = ModDiscovery.discover(gameDir, game.minecraftVersion(), weftVersion, side, weftRoot);

        var classpath = new LinkedHashSet<Path>();
        classpath.add(game.gameJar());
        // The selected Extras provider must win over any compile-helper copy on a dev classpath.
        mods.stream().filter(mod -> mod.id().equals("mixinextras")).forEach(mod -> classpath.addAll(mod.source().roots()));
        classpath.addAll(game.classpath());
        for (var mod : mods) {
            classpath.addAll(mod.classpath());
        }
        var thread = Thread.currentThread();
        var previous = thread.getContextClassLoader();
        var loader = new WeftClassLoader(WeftLauncher.class.getClassLoader(), classpath.stream().toList());
        boolean handedOff = false;
        try {
            thread.setContextClassLoader(loader);
            var fabric = new FabricLaunch(loader, side, gameDir, game.gameJar(), weftRoot,
                    game.minecraftVersion(), weftVersion, args, mods);
            loader.initialize(side, mods, gameDir, accessWideners(mods), fabric, datagenDestination != null, startup);
            try (var timing = startup.phase("preLaunch")) {
                fabric.invokePreLaunch(timing);
            }
            if (datagenDestination != null) {
                generate(loader, datagenDestination);
                return;
            }
            var main = Class.forName(side.mainClass(), false, loader).getMethod("main", String[].class);
            WeftLog.info("Prepared " + mods.size() + " mod(s) in " + (System.nanoTime() - started) / 1_000_000 + " ms");
            WeftLog.info("Invoking " + side.mainClass());
            gameStarted = true;
            main.invoke(null, (Object) args);
            handedOff = true;
        } catch (InvocationTargetException e) {
            throw e.getCause();
        } finally {
            thread.setContextClassLoader(previous);
            // Game shutdown hooks and threads may still need resources after main returns.
            if (!handedOff) {
                try {
                    loader.close();
                } catch (IOException e) {
                    WeftLog.warn(e.toString());
                }
            }
        }
    }

    private static void generate(WeftClassLoader loader, Path destination) throws ReflectiveOperationException {
        Class<?> runner;
        try {
            runner = Class.forName("dev.weft.impl.datagen.DatagenRunner", false, loader);
        } catch (ClassNotFoundException e) {
            throw new WeftException("runDatagen needs the combined Weft API as a weftMod dependency", e);
        }
        // VERIFY: javap -p -c -s net.minecraft.SharedConstants net.minecraft.server.Bootstrap (26.1.2 client).
        // Bootstrap.bootStrap()V calls the existing Weft registry hooks without starting Client or Server Main.
        loader.loadClass("net.minecraft.SharedConstants").getMethod("tryDetectVersion").invoke(null);
        loader.loadClass("net.minecraft.server.Bootstrap").getMethod("bootStrap").invoke(null);
        runner.getMethod("run", Path.class).invoke(null, destination);
    }

    /** Reads every mod's access widener before failing, so all broken files are reported together. */
    static AccessWidener accessWideners(java.util.List<ModMetadata> mods) {
        var combined = new AccessWidener();
        var problems = new java.util.ArrayList<String>();
        for (ModMetadata mod : mods) {
            if (mod.accessWidener() == null) {
                continue;
            }
            try {
                byte[] bytes = mod.source().readResource(mod.accessWidener());
                if (bytes == null) {
                    problems.add(mod.source().label() + ": access widener '" + mod.accessWidener() + "' does not exist");
                    continue;
                }
                var widener = new AccessWidener();
                widener.read(new java.io.InputStreamReader(new java.io.ByteArrayInputStream(bytes),
                        java.nio.charset.StandardCharsets.UTF_8), "Mod '" + mod.id() + "' (" + mod.source().label() + "!/" + mod.accessWidener() + ")");
                WeftLog.info("Access widener of " + mod.id() + " targets " + widener.targets().size() + " class(es)");
                combined.addAll(widener);
            } catch (IOException | IllegalArgumentException e) {
                problems.add(e.getMessage());
            }
        }
        WeftException.throwIfAny(problems, "access widener problems");
        return combined;
    }

    private static java.nio.file.Path modsDirForDialog(LaunchSide side, String[] args) {
        try {
            return (side == LaunchSide.CLIENT ? WeftClient.gameDirectory(args) : Path.of("").toAbsolutePath()).resolve("mods");
        } catch (RuntimeException e) {
            return null; // A bad --gameDir is itself the error being shown.
        }
    }

    private static String versionForDialog() {
        try {
            return buildInfo().getProperty("weftVersion");
        } catch (IOException | RuntimeException e) {
            return "(unknown version)";
        }
    }

    static Path loaderRoot() throws IOException {
        try {
            return Path.of(WeftLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException e) {
            throw new IOException("Cannot locate the Weft loader", e);
        }
    }

    static Properties buildInfo() throws IOException {
        try (var in = WeftLauncher.class.getResourceAsStream("/dev/weft/loader/build.properties")) {
            if (in == null) {
                throw new WeftException("Missing Weft build metadata; build the loader JAR with Gradle");
            }
            var props = new Properties();
            props.load(in);
            if (props.getProperty("weftVersion") == null || props.getProperty("minecraftVersion") == null) {
                throw new WeftException("Incomplete Weft build metadata");
            }
            return props;
        }
    }
}
