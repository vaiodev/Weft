package dev.weft.loader.launch;

import dev.weft.api.ClientModInitializer;
import dev.weft.api.DedicatedServerModInitializer;
import dev.weft.api.ModInitializer;
import dev.weft.loader.WeftException;
import dev.weft.loader.WeftLog;
import dev.weft.loader.fabric.FabricLaunch;
import dev.weft.loader.mod.ModMetadata;

import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class Entrypoints {
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();
    private final LaunchSide side;
    private final List<ModMetadata> mods;
    private final Path gameDir;
    private final FabricLaunch fabric;
    private final boolean dataGeneration;
    private final AtomicBoolean commonStarted = new AtomicBoolean();
    private final AtomicBoolean sideStarted = new AtomicBoolean();
    private volatile boolean commonComplete;
    private volatile boolean registryComplete;
    private volatile boolean sideRequested;
    private volatile boolean fabricClientRanBeforeFreeze;

    Entrypoints(LaunchSide side, List<ModMetadata> mods) {
        this(side, mods, Path.of("").toAbsolutePath(), null);
    }

    Entrypoints(LaunchSide side, List<ModMetadata> mods, Path gameDir, FabricLaunch fabric) {
        this(side, mods, gameDir, fabric, false);
    }

    Entrypoints(LaunchSide side, List<ModMetadata> mods, Path gameDir, FabricLaunch fabric, boolean dataGeneration) {
        this.side = side;
        this.mods = List.copyOf(mods);
        this.gameDir = gameDir;
        this.fabric = fabric;
        this.dataGeneration = dataGeneration;
    }

    // Resolve the launch from the transformed anchor, not from the calling thread.
    public static void startCommon(Class<?> anchor) {
        var loader = gameLoader(anchor);
        loader.entrypoints().runCommon(loader);
    }

    public static void startSide(LaunchSide side, Class<?> anchor) {
        var loader = gameLoader(anchor);
        var entrypoints = loader.entrypoints();
        entrypoints.checkSide(side);
        if (entrypoints.dataGeneration) return;
        entrypoints.sideRequested = true;
        if (entrypoints.registryComplete) entrypoints.runSide(side, loader);
    }

    // Fabric registry sync creates entries early but defers the real bootstrap/freeze to a second hook.
    public static void completeRegistryBootstrap(Class<?> anchor) {
        var loader = gameLoader(anchor);
        var entrypoints = loader.entrypoints();
        entrypoints.registryComplete = true;
        if (entrypoints.sideRequested) entrypoints.runSide(entrypoints.side, loader);
    }

    // The client and the dedicated server publish their own instance, never an integrated server.
    public static void publishGameInstance(Object instance) {
        gameLoader(instance.getClass()).entrypoints().fabric.setGameInstance(instance);
    }

    /** Internal bridge for game-loaded modules; returns only the mods active on this physical side. */
    public static List<ModMetadata> activeMods(Class<?> anchor) {
        return gameLoader(anchor).entrypoints().mods;
    }

    /** Internal bridge: the physical side of this launch. */
    public static LaunchSide side(Class<?> anchor) {
        return gameLoader(anchor).entrypoints().side;
    }

    /** Internal bridge: the game directory ({@code --gameDir} on the client, the working directory on the server). */
    public static Path gameDirectory(Class<?> anchor) {
        return gameLoader(anchor).entrypoints().gameDir;
    }

    /** Internal bridge for the game-loaded context API. Never infers an owner from a thread's context class loader. */
    public static Context currentContext(Class<?> anchor) {
        var scope = CURRENT.get();
        if (scope == null || scope.loader() != gameLoader(anchor)) {
            throw new IllegalStateException("No Weft entrypoint is active on this thread; capture the mod context during initialization");
        }
        return scope.context();
    }

    /** Internal bridge: the native dev mod whose resources are being generated, not any of its dependencies. */
    public static String dataGenerationMod(Class<?> anchor) {
        return gameLoader(anchor).entrypoints().dataGenerationTarget().id();
    }

    /** Internal bridge: constructs and calls the selected mod's optional datagen entrypoints. */
    public static <T> void runDataGeneration(Class<?> anchor, Class<T> contract, Consumer<T> invoke) {
        var loader = gameLoader(anchor);
        var points = loader.entrypoints();
        points.run("datagen", points.dataGenerationTarget(), loader, contract, invoke);
    }

    private ModMetadata dataGenerationTarget() {
        if (!dataGeneration || !commonComplete || !registryComplete) {
            throw new WeftException("Datagen requires a headless launch with completed registry bootstrap");
        }
        return mods.stream().filter(mod -> mod.fabric() == null && mod.source().development()).findFirst()
                .orElseThrow(() -> new WeftException("runDatagen needs an active Weft mod in the main source set"));
    }

    /** One line per active mod, for crash reports. Never throws. */
    public static String describeMods(Class<?> anchor) {
        try {
            var mods = activeMods(anchor);
            var out = new StringBuilder().append(mods.size()).append(" active");
            for (ModMetadata mod : mods) {
                out.append("\n\t\t").append(mod.id()).append(' ').append(mod.version())
                        .append(" (").append(mod.source().label());
                if (mod.parent() != null) {
                    out.append(", bundled by ").append(mod.parent());
                }
                out.append(')');
            }
            return out.toString();
        } catch (RuntimeException e) {
            return "unavailable: " + e;
        }
    }

    /** Mods whose own classes appear in the crash's stack trace, for crash reports. Never throws. */
    public static String suspectedMods(Class<?> anchor, Throwable crash) {
        try {
            var loader = gameLoader(anchor);
            return suspectedMods(MixinStackTrace.classesIn(crash), activeMods(anchor),
                    (mod, file) -> loader.findConfig(mod.source().roots(), file) != null);
        } catch (RuntimeException e) {
            return "unavailable: " + e;
        }
    }

    static String suspectedMods(java.util.Set<String> classes, List<ModMetadata> mods,
                                java.util.function.BiPredicate<ModMetadata, String> contains) {
        var suspects = new java.util.LinkedHashMap<String, String>();
        for (String className : classes) {
            String file = className.replace('.', '/') + ".class";
            for (ModMetadata mod : mods) {
                if (!suspects.containsKey(mod.id()) && contains.test(mod, file)) {
                    suspects.put(mod.id(), mod.name() + " (" + mod.id() + " " + mod.version() + ", " + mod.source().label() + ")");
                    break;
                }
            }
        }
        if (suspects.isEmpty()) {
            return "None found";
        }
        var out = new StringBuilder();
        suspects.values().forEach(line -> out.append("\n\t\t").append(line));
        return out.toString();
    }

    private static WeftClassLoader gameLoader(Class<?> anchor) {
        if (!(anchor.getClassLoader() instanceof WeftClassLoader loader)) {
            throw new WeftException("Weft bootstrap hook ran outside the Weft class loader: " + anchor.getName());
        }
        return loader;
    }

    void runCommon(WeftClassLoader loader) {
        if (commonStarted.compareAndSet(false, true)) {
            var timing = new PhaseTiming("main");
            for (ModMetadata mod : mods) {
                long started = System.nanoTime();
                if (mod.fabric() != null) fabric.invokeMain(mod.id());
                else run("main", mod, loader, ModInitializer.class, ModInitializer::onInitialize);
                timing.record(mod, started);
            }
            timing.report();
            // If the client hook already ran, something (e.g. Fabric registry sync) moved the
            // freeze later. Fabric client entrypoints can still register here; Weft's stay after it.
            if (side == LaunchSide.CLIENT && sideRequested && fabric != null) {
                runFabricClientBeforeFreeze();
            }
            commonComplete = true;
        }
    }

    private void runFabricClientBeforeFreeze() {
        var timing = new PhaseTiming("client (Fabric, before registry freeze)");
        for (ModMetadata mod : mods) {
            if (mod.fabric() == null) continue;
            long started = System.nanoTime();
            fabric.invokeSide(mod.id());
            timing.record(mod, started);
        }
        fabricClientRanBeforeFreeze = true;
        timing.report();
    }

    void runSide(LaunchSide hookSide, WeftClassLoader loader) {
        checkSide(hookSide);
        if (!commonComplete) {
            throw new WeftException("The " + side.id() + " bootstrap hook ran before common initialization completed");
        }
        if (!sideStarted.compareAndSet(false, true)) {
            return;
        }
        var timing = new PhaseTiming(side.id());
        for (ModMetadata mod : mods) {
            if (mod.fabric() != null && fabricClientRanBeforeFreeze) continue;
            long started = System.nanoTime();
            if (mod.fabric() != null) {
                fabric.invokeSide(mod.id());
            } else {
                switch (side) {
                    case CLIENT -> run("client", mod, loader, ClientModInitializer.class, ClientModInitializer::onInitializeClient);
                    case SERVER -> run("server", mod, loader, DedicatedServerModInitializer.class, DedicatedServerModInitializer::onInitializeServer);
                }
            }
            timing.record(mod, started);
        }
        timing.report();
    }

    /** Logs the phase total and names mods whose initializers are slow enough for players to notice. */
    static final class PhaseTiming {
        static final long SLOW_MILLIS = 250;

        private final String phase;
        private final long started = System.nanoTime();
        private final java.util.ArrayList<String> slow = new java.util.ArrayList<>();
        private int count;

        PhaseTiming(String phase) {
            this.phase = phase;
        }

        void record(ModMetadata mod, long modStarted) {
            count++;
            long millis = (System.nanoTime() - modStarted) / 1_000_000;
            if (millis >= SLOW_MILLIS) {
                slow.add(mod.id() + " " + millis + " ms");
            }
        }

        void report() {
            long millis = (System.nanoTime() - started) / 1_000_000;
            WeftLog.info("Initialized " + count + " mod(s) for " + phase + " in " + millis + " ms"
                    + (slow.isEmpty() ? "" : "; slowest: " + String.join(", ", slow)));
        }
    }

    private void checkSide(LaunchSide hookSide) {
        if (side != hookSide) {
            throw new WeftException("The " + hookSide.id() + " lifecycle hook ran on the " + side.id());
        }
    }

    private <T> void run(String phase, ModMetadata mod, WeftClassLoader loader,
                                 Class<T> contract, Consumer<T> invoke) {
        for (String name : mod.entrypoints().getOrDefault(phase, List.of())) {
            Scope previous = CURRENT.get();
            CURRENT.set(new Scope(loader, new Context(mod, phase, dataGeneration)));
            try {
                Class<?> entry = Class.forName(name, false, loader);
                var codeSource = entry.getProtectionDomain().getCodeSource();
                if (entry.getClassLoader() != loader || codeSource == null
                        || !mod.source().roots().contains(Path.of(codeSource.getLocation().toURI()).toRealPath())) {
                    throw new IllegalArgumentException(name + " is not defined by this " + mod.source().kind());
                }
                if (!contract.isAssignableFrom(entry)) {
                    throw new IllegalArgumentException(name + " must implement " + contract.getName());
                }
                WeftLog.info("Calling " + phase + " entrypoint " + mod.id() + " -> " + name);
                T instance = entry.asSubclass(contract).getConstructor().newInstance();
                invoke.accept(instance);
            } catch (InvocationTargetException e) {
                throw failed(mod, phase, name, e.getCause());
            } catch (Exception | LinkageError | AssertionError e) {
                throw failed(mod, phase, name, e);
            } finally {
                if (previous == null) CURRENT.remove();
                else CURRENT.set(previous);
            }
        }
    }

    private static WeftException failed(ModMetadata mod, String phase, String name, Throwable cause) {
        return new WeftException(mod.source().label() + ": " + phase + " entrypoint " + name
                + " failed for mod '" + mod.id() + "': " + cause, cause);
    }

    public record Context(ModMetadata mod, String phase, boolean dataGeneration) {}

    private record Scope(WeftClassLoader loader, Context context) {}
}
