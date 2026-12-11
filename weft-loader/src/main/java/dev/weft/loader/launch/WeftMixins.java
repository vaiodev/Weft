package dev.weft.loader.launch;

import com.google.gson.JsonParser;
import dev.weft.loader.WeftException;
import dev.weft.loader.WeftLog;
import dev.weft.loader.mod.ModMetadata;
import dev.weft.loader.mod.ModRequirement;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.version.VersionInterval;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.launch.MixinInitialisationError;
import org.spongepowered.asm.mixin.FabricUtil;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigSource;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.service.MixinService;

import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class WeftMixins {
    private static final String LOADER_CONFIG = "weft.mixins.json";
    private static final String MIXIN_SERVICE_PROPERTY = "mixin.service";

    private WeftMixins() {}

    static IMixinTransformer initialize(WeftClassLoader loader, LaunchSide side, List<ModMetadata> mods) throws IOException {
        var configs = collectConfigs(loader, side, mods);
        WeftMixinService.bind(loader, Map.copyOf(configs.resources()), Map.copyOf(configs.overrides()));
        var service = selectService();
        MixinBootstrap.init();
        service.enterGamePhase();
        var environment = MixinEnvironment.getDefaultEnvironment();
        environment.setSide(side == LaunchSide.CLIENT ? MixinEnvironment.Side.CLIENT : MixinEnvironment.Side.SERVER);
        MixinBootstrap.getPlatform().inject();

        for (var entry : configs.sources().entrySet()) {
            String name = entry.getKey();
            var source = entry.getValue();
            try {
                Mixins.addConfiguration(name, source);
            } catch (MixinInitialisationError | RuntimeException e) {
                throw new WeftException(configLabel(source, name) + ": could not be loaded [mod '" + source.id + "']", e);
            }
            // Mixin logs some config parse failures instead of throwing them to the launcher.
            var config = Mixins.getConfigs().stream().filter(candidate -> candidate.getName().equals(name)).findFirst()
                    .orElseThrow(() -> invalid(source, name, "Mixin did not register the configuration; see its preceding diagnostics")).getConfig();
            config.decorate(FabricUtil.KEY_MOD_ID, source.id);
            config.decorate(FabricUtil.KEY_COMPATIBILITY, source.compatibility);
        }
        var transformer = service.createTransformer();
        initializeMixinExtras(loader);
        return transformer;
    }

    /** Reads the configs from their owning mods without bootstrapping Mixin or defining mod classes. */
    static void checkConfigs(LaunchSide side, List<ModMetadata> mods) throws IOException {
        var roots = mods.stream().flatMap(mod -> mod.source().roots().stream()).toList();
        try (var resources = new WeftClassLoader(WeftMixins.class.getClassLoader(), roots)) {
            collectConfigs(resources, side, mods);
        }
    }

    private static ConfigPlan collectConfigs(WeftClassLoader loader, LaunchSide side, List<ModMetadata> mods) {
        var resources = new LinkedHashMap<String, URL>();
        var configsWithRefmaps = new LinkedHashMap<String, byte[]>();
        var sources = new LinkedHashMap<String, ConfigSource>();
        var ownConfig = WeftMixins.class.getResource("/" + LOADER_CONFIG);
        if (ownConfig == null) {
            throw new WeftException("Missing loader Mixin configuration " + LOADER_CONFIG);
        }
        resources.put(LOADER_CONFIG, ownConfig);
        sources.put(LOADER_CONFIG, new ConfigSource("weft", "Weft loader", FabricUtil.COMPATIBILITY_LATEST));
        for (var mod : mods) {
            var source = new ConfigSource(mod.id(), mod.source().label(), mixinCompatibility(mod));
            for (String name : mod.mixins(side)) {
                var previous = sources.putIfAbsent(name, source);
                if (previous != null) {
                    throw invalid(source, name, "already declared by " + previous.getDescription() + " [mod '" + previous.id + "']");
                }
                URL config = loader.findConfig(mod.source().roots(), name);
                if (config == null) {
                    throw invalid(source, name, "expected a configuration file in this " + mod.source().kind());
                }
                if (name.startsWith(WeftMixinService.SCOPED_REFMAPS)) {
                    throw invalid(source, name, "configuration path uses a reserved refmap prefix");
                }
                resources.put(name, config);
                scopeRefmap(loader, mod, name, config, source, resources, configsWithRefmaps);
            }
        }

        return new ConfigPlan(resources, configsWithRefmaps, sources);
    }

    private static void scopeRefmap(WeftClassLoader loader, ModMetadata mod, String name, URL configUrl,
                                    ConfigSource source, Map<String, URL> resources, Map<String, byte[]> overrides) {
        try (var reader = new InputStreamReader(configUrl.openStream(), StandardCharsets.UTF_8)) {
            var config = JsonParser.parseReader(reader).getAsJsonObject();
            var value = config.get("refmap");
            if (value == null || value.isJsonNull()) return;
            String refmap = value.getAsString();
            if (refmap.isBlank()) return;
            String scoped = WeftMixinService.SCOPED_REFMAPS + mod.id() + "/" + refmap;
            URL file = loader.findConfig(mod.source().roots(), refmap);
            if (file != null) resources.put(scoped, file);
            else WeftLog.warn(configLabel(source, name) + ": refmap '" + refmap + "' is missing from mod '" + mod.id() + "'");
            config.addProperty("refmap", scoped);
            overrides.put(name, config.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            throw new WeftException(configLabel(source, name) + ": could not be loaded [mod '" + mod.id() + "']", e);
        }
    }

    private static void initializeMixinExtras(WeftClassLoader loader) {
        // Extras is optional. Load it with the game libraries, but let it share the parent-owned Mixin/ASM.
        try {
            var bootstrap = Class.forName("com.llamalad7.mixinextras.MixinExtrasBootstrap", false, loader);
            bootstrap.getMethod("init").invoke(null);
            WeftLog.info("Initialized MixinExtras");
        } catch (ClassNotFoundException absent) {
            // No Extras runtime was provided.
        } catch (InvocationTargetException e) {
            throw new WeftException("Could not initialize MixinExtras", e.getCause());
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new WeftException("Could not initialize MixinExtras", e);
        }
    }

    private static WeftMixinService selectService() {
        // The pinned Mixin JAR also advertises legacy launch services. Their linkage must not depend on JAR order.
        String previous = System.setProperty(MIXIN_SERVICE_PROPERTY, WeftMixinService.class.getName());
        try {
            if (MixinService.getService() instanceof WeftMixinService service) {
                return service;
            }
            throw new WeftException("Mixin selected a different launch service instead of Weft");
        } finally {
            if (previous == null) {
                System.clearProperty(MIXIN_SERVICE_PROPERTY);
            } else {
                System.setProperty(MIXIN_SERVICE_PROPERTY, previous);
            }
        }
    }

    private static WeftException invalid(ConfigSource source, String config, String message) {
        return new WeftException(configLabel(source, config) + ": " + message + " [mod '" + source.id + "']");
    }

    private static int mixinCompatibility(ModMetadata mod) {
        if (mod.fabric() == null) return FabricUtil.COMPATIBILITY_LATEST;
        var ranges = List.of(VersionInterval.INFINITE);
        for (var requirement : mod.requirements()) {
            if (!requirement.id().equals("fabricloader")) continue;
            var alternatives = requirement.versionIntervals();
            switch (requirement.kind()) {
                case DEPENDS -> ranges = VersionInterval.and(ranges, alternatives);
                case BREAKS -> ranges = VersionInterval.and(ranges, VersionInterval.not(alternatives));
                default -> { }
            }
        }
        var min = ranges.isEmpty() ? null : ranges.getFirst().getMin();
        if (min == null) return FabricUtil.COMPATIBILITY_0_9_2;
        if (since(min, "0.19.0")) return FabricUtil.COMPATIBILITY_0_17_1;
        if (since(min, "0.18.4")) return FabricUtil.COMPATIBILITY_0_17_0;
        if (since(min, "0.17.3")) return FabricUtil.COMPATIBILITY_0_16_5;
        if (since(min, "0.16.0")) return FabricUtil.COMPATIBILITY_0_14_0;
        return since(min, "0.12.0-") ? FabricUtil.COMPATIBILITY_0_10_0 : FabricUtil.COMPATIBILITY_0_9_2;
    }

    private static boolean since(Version min, String version) {
        return min.compareTo(ModRequirement.parseVersion(version)) >= 0;
    }

    private static String configLabel(ConfigSource source, String config) {
        return source.getDescription() + ": Mixin config '" + config + "'";
    }

    private record ConfigPlan(Map<String, URL> resources, Map<String, byte[]> overrides, Map<String, ConfigSource> sources) {}

    private record ConfigSource(String id, String description, int compatibility) implements IMixinConfigSource {
        @Override public String getId() { return id; }
        @Override public String getDescription() { return description; }
    }
}
