package dev.weft.loader.fabric;

import dev.weft.loader.WeftException;
import dev.weft.loader.WeftLog;
import dev.weft.loader.launch.LaunchSide;
import dev.weft.loader.launch.StartupReport;
import dev.weft.loader.mod.FabricMetadata;
import dev.weft.loader.mod.ModDiscovery;
import dev.weft.loader.mod.ModMetadata;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.EntrypointException;
import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.LanguageAdapterException;
import net.fabricmc.loader.api.MappingResolver;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.ObjectShare;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/** Fabric-facing view of one Weft launch. Does not define or initialize the game itself. */
public final class FabricLaunch implements AutoCloseable {
    private static final Set<String> SENSITIVE = Set.of("accesstoken", "clientid", "profileproperties", "proxypass",
            "proxyuser", "username", "userproperties", "uuid", "xuid");
    private static final Set<String> LEGACY_KEYS = Set.of("main", "client", "server");
    private static final MappingResolver IDENTITY = new IdentityMappings();
    private final ClassLoader loader;
    private final EnvType environment;
    private final Path gameDir;
    private final String gameVersion;
    private final String[] arguments;
    private final boolean development;
    private final Map<String, ModContainer> byId = new LinkedHashMap<>();
    private final Map<String, List<ModContainer>> children = new HashMap<>();
    private final List<ModContainer> all;
    private final Map<String, List<Entry>> entrypoints = new HashMap<>();
    private final Map<String, Adapter> adapters = new HashMap<>();
    private final Map<Path, FileSystem> filesystems = new HashMap<>();
    private final ObjectShare objectShare = new FabricObjectShare();
    private volatile Object gameInstance;

    public FabricLaunch(ClassLoader loader, LaunchSide side, Path gameDir, Path gameJar, Path weftJar,
                        String gameVersion, String weftVersion, String[] arguments, List<ModMetadata> mods) {
        this.loader = loader;
        this.environment = side == LaunchSide.CLIENT ? EnvType.CLIENT : EnvType.SERVER;
        this.gameDir = gameDir;
        this.gameVersion = gameVersion;
        this.arguments = arguments.clone();
        this.development = System.getProperty("weft.dev.mods") != null || System.getProperty("weft.dev.jars") != null;
        var versions = ModDiscovery.builtins(gameVersion, weftVersion);
        builtin("minecraft", "Minecraft", versions, gameJar);
        builtin("java", "Java", versions, Path.of(System.getProperty("java.home")));
        builtin("weft", "Weft", versions, weftJar);
        builtin("fabricloader", "Fabric Loader compatibility (Weft)", versions, weftJar);
        for (ModMetadata mod : mods) {
            var container = new FabricModContainer(this, new FabricModMetadata(mod), mod.source().roots(), mod.parent(), mod.nestedPath());
            byId.put(mod.id(), container);
            if (mod.parent() != null) {
                children.computeIfAbsent(mod.parent(), ignored -> new ArrayList<>()).add(container);
            }
        }
        all = List.copyOf(byId.values());
        for (ModMetadata mod : mods) {
            ModContainer provider = byId.get(mod.id());
            for (String alias : mod.provides()) byId.putIfAbsent(alias, provider);
            if (mod.fabric() != null) register(mod, provider);
        }
        entrypoints.values().stream().flatMap(Collection::stream).forEach(entry -> {
            String name = entry.definition.adapter();
            if (!name.equals("default") && !adapters.containsKey(name)) {
                throw new WeftException("Mod '" + entry.id() + "' needs language adapter '" + name
                        + "' for " + entry.definition.value() + "; install the mod providing that adapter");
            }
        });
    }

    private void builtin(String id, String name, Map<String, String> versions, Path root) {
        byId.put(id, new FabricModContainer(this, new FabricModMetadata(id, name, versions.get(id)), List.of(root), null, null));
    }

    private void register(ModMetadata mod, ModContainer provider) {
        var metadata = mod.fabric();
        metadata.languageAdapters().forEach((name, value) -> {
            var previous = adapters.putIfAbsent(name, new Adapter(mod.id(), value));
            if (name.equals("default") || previous != null) {
                throw new WeftException("Mod '" + mod.id() + "' declares language adapter '" + name
                        + "' already provided by " + (previous == null ? "Weft" : "'" + previous.modId + "'"));
            }
        });
        if (metadata.schema() == 0) {
            for (var definition : metadata.entrypoints().getOrDefault("legacy", List.of())) {
                var entry = new Entry(provider, definition, true);
                LEGACY_KEYS.forEach(key -> add(key, entry));
            }
        } else {
            metadata.entrypoints().forEach((key, definitions) -> definitions.forEach(definition -> add(key, new Entry(provider, definition, false))));
        }
    }

    private void add(String key, Entry entry) {
        entrypoints.computeIfAbsent(key, ignored -> new ArrayList<>()).add(entry);
    }

    public ClassLoader targetLoader() { return loader; }
    public EnvType environment() { return environment; }
    public Path gameDir() { return gameDir; }
    public String gameVersion() { return gameVersion; }
    public boolean development() { return development; }
    public List<ModContainer> allMods() { return all; }
    public ObjectShare objectShare() { return objectShare; }
    public MappingResolver mappings() { return IDENTITY; }
    public Object gameInstance() { return gameInstance; }
    public void setGameInstance(Object instance) { gameInstance = instance; }

    public void invokePreLaunch(StartupReport.Phase timing) {
        invoke("preLaunch", PreLaunchEntrypoint.class, null, PreLaunchEntrypoint::onPreLaunch, timing);
    }

    public void invokeMain(String id, StartupReport.Phase timing) {
        invoke("main", ModInitializer.class, id, ModInitializer::onInitialize, timing);
    }

    public void invokeSide(String id, StartupReport.Phase timing) {
        if (environment == EnvType.CLIENT) {
            invoke("client", ClientModInitializer.class, id, ClientModInitializer::onInitializeClient, timing);
        } else {
            invoke("server", DedicatedServerModInitializer.class, id, DedicatedServerModInitializer::onInitializeServer, timing);
        }
    }

    public Optional<ModContainer> container(String id) { return Optional.ofNullable(byId.get(id)); }
    Collection<ModContainer> containedMods(String parent) { return List.copyOf(children.getOrDefault(parent, List.of())); }

    public Path configDir() {
        try {
            return Files.createDirectories(gameDir.resolve("config"));
        } catch (IOException e) {
            throw new WeftException("Cannot create the config directory in " + gameDir, e);
        }
    }

    public String[] launchArguments(boolean sanitize) {
        if (!sanitize) return arguments.clone();
        var safe = new ArrayList<String>();
        for (int i = 0; i < arguments.length; i++) {
            String arg = arguments[i];
            int equals = arg.indexOf('=');
            String option = equals < 0 ? arg : arg.substring(0, equals);
            if (option.startsWith("--") && SENSITIVE.contains(option.substring(2).toLowerCase(Locale.ROOT))) {
                if (equals < 0 && i + 1 < arguments.length && !arguments[i + 1].startsWith("--")) i++;
            } else {
                safe.add(arg);
            }
        }
        return safe.toArray(String[]::new);
    }

    public <T> List<EntrypointContainer<T>> entrypointContainers(String key, Class<T> type) {
        var containers = new ArrayList<EntrypointContainer<T>>();
        for (Entry entry : entrypoints.getOrDefault(key, List.of())) {
            var container = new Container<>(entry, key, type);
            if (!entry.legacy || container.getEntrypoint() != null) containers.add(container);
        }
        return List.copyOf(containers);
    }

    public <T> void invoke(String key, Class<T> type, String modId, Consumer<? super T> action) {
        invoke(key, type, modId, action, null);
    }

    // Fabric still only offers its deprecated EntrypointException constructor; mods catch this exact type.
    @SuppressWarnings("deprecation")
    private <T> void invoke(String key, Class<T> type, String modId, Consumer<? super T> action, StartupReport.Phase timing) {
        EntrypointException failure = null;
        for (Entry entry : entrypoints.getOrDefault(key, List.of())) {
            String id = entry.id();
            if (modId != null && !modId.equals(id)) continue;
            long started = timing == null ? 0 : System.nanoTime();
            boolean skipped = false;
            boolean succeeded = false;
            try {
                T instance = entry.get(key, type);
                if (instance == null) {
                    skipped = true; // A schema-0 initializer may implement just one of the contracts.
                    continue;
                }
                WeftLog.info("Calling " + key + " entrypoint " + id + " -> " + entry.definition.value());
                action.accept(instance);
                succeeded = true;
            } catch (RuntimeException | LinkageError | AssertionError e) {
                var problem = e instanceof EntrypointException ee ? ee : new EntrypointException(key, id, e);
                if (failure == null) failure = problem;
                else failure.addSuppressed(problem);
            } finally {
                if (timing != null && !skipped) timing.record(id, started, succeeded);
            }
        }
        if (failure != null) throw failure;
    }

    synchronized List<Path> roots(List<Path> codePaths) throws IOException {
        var roots = new ArrayList<Path>();
        for (Path path : codePaths) {
            if (Files.isDirectory(path)) {
                roots.add(path);
            } else {
                FileSystem filesystem = filesystems.get(path);
                if (filesystem == null || !filesystem.isOpen()) {
                    filesystem = FileSystems.newFileSystem(path);
                    filesystems.put(path, filesystem);
                }
                roots.add(filesystem.getPath("/"));
            }
        }
        return List.copyOf(roots);
    }

    Path emptyRoot() throws IOException {
        return Files.createDirectories(gameDir.resolve(".weft").resolve("virtual-mod-root"));
    }

    @Override
    public synchronized void close() throws IOException {
        var failure = new IOException("Cannot close Fabric mod file systems");
        for (FileSystem filesystem : filesystems.values()) {
            try {
                filesystem.close();
            } catch (IOException e) {
                failure.addSuppressed(e);
            }
        }
        filesystems.clear();
        if (failure.getSuppressed().length != 0) throw failure;
    }

    private final class Adapter {
        private final String modId;
        private final String binaryName;
        private LanguageAdapter instance;

        private Adapter(String modId, String binaryName) {
            this.modId = modId;
            this.binaryName = binaryName;
        }

        synchronized LanguageAdapter get() throws LanguageAdapterException {
            if (instance == null) {
                try {
                    instance = Class.forName(binaryName, false, loader).asSubclass(LanguageAdapter.class).getConstructor().newInstance();
                } catch (ReflectiveOperationException | ClassCastException | LinkageError e) {
                    throw new LanguageAdapterException("Cannot create adapter " + binaryName + " declared by mod '" + modId + "'", e);
                }
            }
            return instance;
        }
    }

    private final class Entry {
        private final ModContainer provider;
        private final FabricMetadata.Entry definition;
        private final boolean legacy;
        private final Map<Class<?>, Object> objects = new HashMap<>();
        private Object legacyObject;

        private Entry(ModContainer provider, FabricMetadata.Entry definition, boolean legacy) {
            this.provider = provider;
            this.definition = definition;
            this.legacy = legacy;
        }

        private String id() { return provider.getMetadata().getId(); }

        @SuppressWarnings("deprecation") // Fabric's only EntrypointException constructor; see invoke.
        synchronized <T> T get(String key, Class<T> type) {
            try {
                if (legacy) {
                    if (legacyObject == null) {
                        Class<?> entry;
                        try {
                            entry = Class.forName(definition.value(), false, loader);
                        } catch (FabricEnvironment.WrongSideException inactive) {
                            return null;
                        }
                        if (!type.isAssignableFrom(entry)) return null;
                        legacyObject = entry.getConstructor().newInstance();
                    }
                    return type.isInstance(legacyObject) ? type.cast(legacyObject) : null;
                }
                var existing = objects.get(type);
                if (existing == null) {
                    var adapter = definition.adapter().equals("default") ? LanguageAdapter.getDefault() : adapters.get(definition.adapter()).get();
                    var created = adapter.create(provider, definition.value(), type);
                    if (created == null) throw new LanguageAdapterException("Adapter returned null for " + definition.value());
                    var previous = objects.putIfAbsent(type, created);
                    existing = previous == null ? created : previous;
                }
                return type.cast(existing);
            } catch (Exception | LinkageError | AssertionError e) {
                throw new EntrypointException(key, id(), new WeftException("Cannot create '" + definition.value()
                        + "' with language adapter '" + definition.adapter() + "' as " + type.getName(), e));
            }
        }
    }

    private record Container<T>(Entry entry, String key, Class<T> type) implements EntrypointContainer<T> {
        @Override public T getEntrypoint() { return entry.get(key, type); }
        @Override public ModContainer getProvider() { return entry.provider; }
        @Override public String getDefinition() { return entry.definition.value(); }
    }

    private static final class IdentityMappings implements MappingResolver {
        @Override public Collection<String> getNamespaces() { return List.of("official"); }
        @Override public String getCurrentRuntimeNamespace() { return "official"; }
        @Override public String mapClassName(String namespace, String name) { return name; }
        @Override public String unmapClassName(String namespace, String name) { return name; }
        @Override public String mapFieldName(String namespace, String owner, String name, String descriptor) { return name; }
        @Override public String mapMethodName(String namespace, String owner, String name, String descriptor) { return name; }
    }
}
