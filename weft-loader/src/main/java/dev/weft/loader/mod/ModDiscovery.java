package dev.weft.loader.mod;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import dev.weft.loader.WeftException;
import dev.weft.loader.WeftLog;
import dev.weft.loader.launch.LaunchSide;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

public final class ModDiscovery {
    private static final String DEV_MODS = "weft.dev.mods";
    private static final String DEV_JARS = "weft.dev.jars";
    private static final String MANIFEST = "weft.mod.json";
    private static final String BUNDLED_EXTRAS = "META-INF/jars/mixinextras-fabric-0.5.5.jar";
    /** Compatibility baseline matching the Mixin version shipped by Weft. */
    public static final String FABRIC_COMPATIBILITY_VERSION = "0.19.2";
    static final Set<String> BUILTIN_IDS = Set.of("minecraft", "weft", "fabricloader", "java");
    private static final List<String> PHASES = List.of("main", "client", "server");
    static final Pattern ID = Pattern.compile("[a-z0-9_-]{2,64}");
    private static final String IDENTIFIER = "\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*";
    private static final Pattern BINARY_NAME = Pattern.compile(IDENTIFIER + "(?:\\." + IDENTIFIER + ")*");
    private static final Gson GSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();

    private ModDiscovery() {}

    public static List<ModMetadata> discover(Path gameDir, String minecraftVersion, String weftVersion,
                                            LaunchSide side) throws IOException {
        return discover(gameDir, minecraftVersion, weftVersion, side, null);
    }

    public static List<ModMetadata> discover(Path gameDir, String minecraftVersion, String weftVersion,
                                             LaunchSide side, Path weftRoot) throws IOException {
        Path modsDir = gameDir.resolve("mods");
        Files.createDirectories(modsDir);
        var nested = new NestedJars(gameDir.resolve(".weft").resolve("nested"));
        var ordered = scan(listInstalled(modsDir), minecraftVersion, weftVersion, side, weftRoot, nested, true);
        nested.prune(); // After every nested JAR of this launch was extracted or refreshed.
        return ordered;
    }

    /** Resolves only installed JARs, using a private temporary cache instead of the profile's .weft directory. */
    public static List<ModMetadata> inspect(InstalledMods installed, Path scratch, String minecraftVersion, String weftVersion,
                                           LaunchSide side, Path weftRoot) throws IOException {
        return scan(installed, minecraftVersion, weftVersion, side, weftRoot, new NestedJars(scratch), false);
    }

    /** The install inventory shared by discovery and the modpack lock. No recursive search or dev inputs. */
    public static InstalledMods listInstalled(Path modsDir) throws IOException {
        try (var files = Files.list(modsDir)) {
            var regular = files.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
            return new InstalledMods(modsDir, regular.stream().filter(ModDiscovery::isJar).toList(),
                    regular.stream().filter(path -> !isJar(path)).toList());
        }
    }

    public record InstalledMods(Path directory, List<Path> jars, List<Path> ignored) {}

    private static List<ModMetadata> scan(InstalledMods installed, String minecraftVersion, String weftVersion,
                                          LaunchSide side, Path weftRoot, NestedJars nested, boolean includeDevelopment)
            throws IOException {
        WeftLog.info("Scanning mods in " + installed.directory());
        // Players often drop resource packs or disabled mods here; say why they do not load.
        for (Path file : installed.ignored()) {
            String name = file.getFileName().toString();
            String lower = name.toLowerCase(Locale.ROOT);
            String reason = lower.endsWith(".disabled") ? "disabled"
                    : lower.endsWith(".zip") ? "not a JAR; resource packs belong in resourcepacks/"
                    : "not a JAR";
            WeftLog.info("Ignoring " + name + " in mods (" + reason + ")");
        }
        if (installed.jars().isEmpty()) {
            WeftLog.info("No mod JARs in " + installed.directory());
        }

        // Read every JAR before failing, so one launch reports all broken files instead of the first.
        // Large packs spend most of discovery opening JARs, so read them in parallel; results keep file order.
        var problems = new ArrayList<String>();
        var candidates = new ArrayList<ModMetadata>();
        record Read(ModMetadata mod, String problem) {}
        List<Read> reads = installed.jars().parallelStream().map(jar -> {
            try {
                return new Read(readJar(jar, jar.getFileName().toString(), false), null);
            } catch (WeftException e) {
                return new Read(null, e.getMessage());
            }
        }).toList();
        for (Read read : reads) {
            if (read.mod() != null) candidates.add(read.mod());
            else problems.add(read.problem());
        }
        if (includeDevelopment) {
            readDevelopmentCandidates(candidates);
        }

        var discovered = new LinkedHashMap<String, ModMetadata>();
        for (ModMetadata mod : candidates) {
            ModMetadata previous = discovered.putIfAbsent(mod.id(), mod);
            if (previous != null) {
                problems.add(mod.source().label() + ": duplicate mod id '" + mod.id() + "' " + mod.version()
                        + " (also in " + previous.source().label() + ", version " + previous.version() + "); keep only one");
            }
        }
        throwIfAny(problems, "mod file problems");

        var rootIds = new LinkedHashSet<String>();
        var otherSide = new LinkedHashMap<String, String>();
        for (ModMetadata mod : discovered.values()) {
            if (activeOn(mod, side)) {
                rootIds.add(mod.id());
            } else {
                otherSide.put(mod.id(), mod.source().label() + " is " + mod.environment() + "-only");
            }
        }
        var roots = new ArrayList<ModResolver.Candidate>();
        for (String id : rootIds) {
            roots.add(readTree(discovered.get(id), side, nested, rootIds, 0));
        }
        if (weftRoot != null && !rootIds.contains("mixinextras")) {
            var source = new ModSource("Weft loader", List.of(weftRoot), false);
            Path jar = nested.extract(source, BUNDLED_EXTRAS);
            var extras = readJar(jar, source.label() + "!/" + BUNDLED_EXTRAS, false);
            roots.add(readTree(extras.withNested(List.of(), "fabricloader", BUNDLED_EXTRAS), side, nested, rootIds, 0));
        }
        List<ModMetadata> ordered = ModResolver.resolve(roots, builtins(minecraftVersion, weftVersion), side, otherSide);
        for (ModMetadata mod : ordered) {
            String location = (mod.source().development() ? "development output: " : "") + mod.source().label();
            String bundled = mod.parent() == null ? "" : "; bundled by " + mod.parent();
            WeftLog.info("Found mod " + mod.id() + " " + mod.version() + " (" + mod.name() + "; " + location + bundled + ")");
        }
        WeftLog.info("Found " + ordered.size() + " active mod(s)");
        return List.copyOf(ordered);
    }

    private static void readDevelopmentCandidates(List<ModMetadata> candidates) throws IOException {
        String developmentJars = System.getProperty(DEV_JARS);
        if (developmentJars != null) {
            for (String entry : developmentJars.split(Pattern.quote(File.pathSeparator), -1)) {
                if (entry.isBlank() || !Files.isRegularFile(Path.of(entry)) || !entry.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                    throw invalid(DEV_JARS, "expected a mod JAR file, got '" + entry + "'");
                }
                Path jar = Path.of(entry);
                candidates.add(readJar(jar, jar.getFileName().toString(), false));
            }
        }
        String developmentRoots = System.getProperty(DEV_MODS);
        if (developmentRoots != null) {
            candidates.add(readDevelopment(developmentRoots));
        }
    }

    public static Map<String, String> builtins(String minecraftVersion, String weftVersion) {
        return Map.of("minecraft", minecraftVersion, "weft", weftVersion, "fabricloader", FABRIC_COMPATIBILITY_VERSION,
                "java", Integer.toString(Runtime.version().feature()));
    }

    private static boolean activeOn(ModMetadata mod, LaunchSide side) {
        if (mod.loadsOn(side)) {
            return true;
        }
        WeftLog.info("Skipping " + mod.environment() + "-only mod " + mod.id() + " (" + mod.source().label() + ")");
        return false;
    }

    private static ModResolver.Candidate readTree(ModMetadata mod, LaunchSide side, NestedJars nested,
                                                  Set<String> rootIds, int depth) {
        if (depth > 32) {
            throw invalid(mod.source().label(), "Jar-in-Jar nesting exceeds 32 levels");
        }
        var children = new ArrayList<ModResolver.Candidate>();
        var libraries = new ArrayList<Path>();
        for (String path : mod.jars()) {
            Path extracted = nested.extract(mod.source(), path);
            if (extracted != null) {
                ModMetadata child = readJar(extracted, mod.source().label() + "!/" + path, true);
                if (child == null) {
                    libraries.add(extracted);
                } else if (!rootIds.contains(child.id()) && activeOn(child, side)) {
                    children.add(readTree(child.withNested(List.of(), mod.id(), path), side, nested, rootIds, depth + 1));
                }
            }
        }
        return new ModResolver.Candidate(mod.withNested(libraries, mod.parent(), mod.nestedPath()), List.copyOf(children));
    }

    private static boolean isJar(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar");
    }

    /** The mod platform a JAR without a Weft or Fabric manifest was made for, or {@code null}. */
    private static String otherPlatform(JarFile jar) {
        if (jar.getJarEntry("META-INF/neoforge.mods.toml") != null) return "NeoForge";
        if (jar.getJarEntry("META-INF/mods.toml") != null) return "Forge";
        if (jar.getJarEntry("quilt.mod.json") != null) return "Quilt";
        return null;
    }

    /** A dual-format JAR uses its native Weft manifest when run on Weft. */
    private static ModMetadata readJar(Path jarPath, String label, boolean allowLibrary) {
        try (var jar = new JarFile(jarPath.toFile(), false)) {
            var entry = jar.getJarEntry(MANIFEST);
            if (entry == null || entry.isDirectory()) {
                entry = jar.getJarEntry(FabricManifest.NAME);
            }
            if (entry == null || entry.isDirectory()) {
                if (allowLibrary) return null;
                String platform = otherPlatform(jar);
                if (platform != null) {
                    throw invalid(label, "this is a " + platform + " mod; Weft loads Weft and Fabric mods only, "
                            + "so remove it or get the Fabric version");
                }
                throw invalid(label, "missing " + MANIFEST + " or " + FabricManifest.NAME + " at the JAR root");
            }
            try (var reader = new InputStreamReader(jar.getInputStream(entry), StandardCharsets.UTF_8)) {
                return readManifest(new ModSource(label, List.of(jarPath.toRealPath()), false), reader, entry.getName());
            }
        } catch (IOException e) {
            throw new WeftException(label + ": cannot read mod JAR", e);
        }
    }

    private static ModMetadata readDevelopment(String value) throws IOException {
        var roots = new LinkedHashSet<Path>();
        for (String entry : value.split(Pattern.quote(File.pathSeparator), -1)) {
            if (entry.isBlank()) {
                throw invalid(DEV_MODS, "expected a path-separated list of output directories, not an empty path");
            }
            Path root = Path.of(entry).toAbsolutePath().normalize();
            if (!Files.isDirectory(root)) {
                throw invalid(DEV_MODS, "development mod output directory does not exist: " + root);
            }
            roots.add(root.toRealPath());
        }
        var manifests = roots.stream().map(root -> root.resolve(MANIFEST)).filter(Files::isRegularFile).toList();
        if (manifests.isEmpty()) {
            manifests = roots.stream().map(root -> root.resolve(FabricManifest.NAME)).filter(Files::isRegularFile).toList();
        }
        if (manifests.isEmpty()) {
            throw invalid(DEV_MODS, "missing " + MANIFEST + " or " + FabricManifest.NAME + " in the development mod outputs " + roots);
        }
        if (manifests.size() != 1) {
            throw invalid(DEV_MODS, "expected one manifest for the development mod, found " + manifests);
        }
        Path manifest = manifests.getFirst();
        try (var reader = Files.newBufferedReader(manifest)) {
            return readManifest(new ModSource(manifest.toString(), List.copyOf(roots), true), reader, manifest.getFileName().toString());
        } catch (IOException e) {
            throw new WeftException(manifest + ": cannot read development mod manifest", e);
        }
    }

    private static ModMetadata readManifest(ModSource source, Reader reader, String manifestName) {
        try {
            JsonObject json = GSON.fromJson(reader, JsonObject.class);
            if (json == null) {
                throw invalid(source.label(), manifestName + " must contain a JSON object");
            }
            return MANIFEST.equals(manifestName) ? parse(source, json) : FabricManifest.parse(source, json);
        } catch (JsonParseException e) {
            throw new WeftException(source.label() + ": invalid " + manifestName + ": " + e.getMessage(), e);
        }
    }

    private static ModMetadata parse(ModSource source, JsonObject json) {
        String label = source.label();
        JsonElement schema = required(label, json, "schemaVersion", "schemaVersion");
        if (!(schema instanceof JsonPrimitive primitive) || !primitive.isNumber() || !primitive.getAsString().equals("1")) {
            throw invalid(label, "unsupported schemaVersion; expected the integer 1");
        }

        String id = text(label, required(label, json, "id", "id"), "id");
        if (!ID.matcher(id).matches() || BUILTIN_IDS.contains(id)) {
            throw invalid(label, "invalid or reserved mod id '" + id + "'; expected [a-z0-9_-]{2,64}");
        }
        String version = text(label, required(label, json, "version", "version"), "version");
        String name = text(label, required(label, json, "name", "name"), "name");
        String environment = text(label, required(label, json, "environment", "environment"), "environment");
        if (!Set.of("*", "client", "server").contains(environment)) {
            throw invalid(label, "environment must be '*', 'client', or 'server'");
        }

        var points = new LinkedHashMap<String, List<String>>();
        JsonObject pointObject = object(label, json, "entrypoints");
        for (String phase : PHASES) {
            points.put(phase, entrypoints(label, pointObject, phase));
        }
        if (pointObject.has("datagen")) {
            points.put("datagen", entrypoints(label, pointObject, "datagen"));
        }
        List<String> mixins = strings(label, required(label, json, "mixins", "mixins"), "mixins");
        Map<String, String> dependencies = constraints(label, object(label, json, "depends"), "depends");
        Map<String, String> breaks = optionalConstraints(label, json, "breaks");
        Map<String, String> recommends = optionalConstraints(label, json, "recommends");

        String accessWidener = null;
        if (json.has("accessWidener") && !json.get("accessWidener").isJsonNull()) {
            accessWidener = text(label, json.get("accessWidener"), "accessWidener");
            if (!validPath(accessWidener)) {
                throw invalid(label, "accessWidener must be a relative resource path, got '" + accessWidener + "'");
            }
        }
        List<String> nestedJars = json.has("jars") && !json.get("jars").isJsonNull()
                ? strings(label, json.get("jars"), "jars") : List.of();
        for (String jar : nestedJars) {
            if (!validPath(jar) || !jar.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                throw invalid(label, "jars entries must be relative .jar paths inside the mod, got '" + jar + "'");
            }
        }
        return new ModMetadata(source, id, version, name, environment, Collections.unmodifiableMap(points),
                mixins, dependencies, breaks, recommends, accessWidener, nestedJars, List.of(), null);
    }

    private static List<String> entrypoints(String label, JsonObject points, String phase) {
        String field = "entrypoints." + phase;
        List<String> classes = strings(label, required(label, points, phase, field), field);
        for (String className : classes) {
            if (!BINARY_NAME.matcher(className).matches()) {
                throw invalid(label, field + " contains an invalid binary class name '" + className + "'");
            }
        }
        return classes;
    }

    private static Map<String, String> optionalConstraints(String label, JsonObject json, String key) {
        if (!json.has(key) || json.get(key).isJsonNull()) {
            return Map.of();
        }
        return constraints(label, object(label, json, key), key);
    }

    private static Map<String, String> constraints(String label, JsonObject object, String key) {
        var result = new LinkedHashMap<String, String>();
        for (var entry : object.entrySet()) {
            String dependency = entry.getKey();
            if (!ID.matcher(dependency).matches()) {
                throw invalid(label, "invalid " + (key.equals("depends") ? "dependency" : key) + " id '" + dependency + "'");
            }
            String constraint = text(label, entry.getValue(), key + "." + dependency);
            try {
                VersionConstraint.validate(constraint);
            } catch (IllegalArgumentException e) {
                throw invalid(label, key + "." + dependency + ": " + e.getMessage());
            }
            result.put(dependency, constraint);
        }
        return Collections.unmodifiableMap(result);
    }

    static boolean validPath(String path) {
        return !path.isBlank() && !path.startsWith("/") && path.indexOf('\\') < 0 && path.indexOf(':') < 0
                && path.indexOf('\0') < 0 && !path.equals("..") && !path.startsWith("../")
                && !path.contains("/../") && !path.endsWith("/..");
    }

    private static JsonElement required(String source, JsonObject object, String key, String label) {
        JsonElement value = object.get(key);
        if (value == null || value.isJsonNull()) {
            throw invalid(source, "missing required field '" + label + "'");
        }
        return value;
    }

    private static JsonObject object(String source, JsonObject json, String key) {
        if (required(source, json, key, key) instanceof JsonObject value) {
            return value;
        }
        throw invalid(source, "'" + key + "' must be an object");
    }

    private static String text(String source, JsonElement value, String label) {
        if (value instanceof JsonPrimitive primitive && primitive.isString() && !primitive.getAsString().isBlank()) {
            return primitive.getAsString();
        }
        throw invalid(source, "'" + label + "' must be a non-blank string");
    }

    private static List<String> strings(String source, JsonElement value, String label) {
        if (!(value instanceof JsonArray array)) {
            throw invalid(source, "'" + label + "' must be an array");
        }
        var result = new ArrayList<String>();
        for (int i = 0; i < array.size(); i++) {
            result.add(text(source, array.get(i), label + "[" + i + "]"));
        }
        return List.copyOf(result);
    }

    /** One problem keeps its plain message; several become a numbered list under one heading. */
    static void throwIfAny(List<String> problems, String heading) {
        WeftException.throwIfAny(problems, heading);
    }

    static WeftException invalid(String source, String message) {
        return new WeftException(source + ": " + message);
    }
}
