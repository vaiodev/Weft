package dev.weft.loader.launch;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import dev.weft.loader.WeftException;
import dev.weft.loader.mod.ModMetadata;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

/** Portable snapshot of the installed bytes and the result of checking them on each selected side. */
record ModpackLock(int schemaVersion, Map<String, String> platform, Map<String, String> jars,
                   Map<String, List<ResolvedMod>> resolved) {
    private static final int SCHEMA = 1;
    private static final Gson GSON = new GsonBuilder().setStrictness(Strictness.STRICT).setPrettyPrinting().create();
    private static final Pattern SHA_256 = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> PLATFORM_IDS = Set.of("weft", "minecraft", "java", "fabricloader");

    static Map<String, String> fingerprint(List<Path> jars) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Java must provide SHA-256", e);
        }
        var hashes = new TreeMap<String, String>();
        for (Path jar : jars) {
            try (var in = new DigestInputStream(Files.newInputStream(jar), digest)) {
                in.transferTo(OutputStream.nullOutputStream());
            } catch (IOException e) {
                throw new IOException("Cannot hash " + jar + ": " + e.getMessage(), e);
            }
            hashes.put(jar.getFileName().toString(), HexFormat.of().formatHex(digest.digest()));
        }
        return hashes;
    }

    static ModpackLock read(Path path) throws IOException {
        try (var reader = Files.newBufferedReader(path)) {
            var lock = GSON.fromJson(reader, ModpackLock.class);
            if (lock == null) throw invalid(path, "expected a JSON object");
            if (lock.schemaVersion != SCHEMA) throw invalid(path, "unsupported schemaVersion " + lock.schemaVersion);
            if (lock.platform == null || !lock.platform.keySet().equals(PLATFORM_IDS)
                    || lock.platform.containsValue(null)) {
                throw invalid(path, "expected platform versions for Weft, Minecraft, Java and Fabric Loader");
            }
            if (lock.jars == null || lock.jars.entrySet().stream().anyMatch(entry -> entry.getKey().isBlank()
                    || entry.getValue() == null || !SHA_256.matcher(entry.getValue()).matches())) {
                throw invalid(path, "expected a SHA-256 hash for each JAR filename");
            }
            if (lock.resolved == null || lock.resolved.isEmpty() || lock.resolved.size() != lock.sides().size()
                    || lock.resolved.values().stream().anyMatch(mods -> mods == null || mods.stream().anyMatch(
                            mod -> mod == null || mod.id == null || mod.version == null || mod.source == null))) {
                throw invalid(path, "expected resolved mod lists for client, server or both");
            }
            return lock;
        } catch (JsonParseException e) {
            throw invalid(path, e.getMessage());
        }
    }

    static void write(Path path, Path modsDir, Map<String, String> platform, Map<String, String> jars,
                      Map<String, List<ResolvedMod>> resolved) throws IOException {
        if (path.getParent() == null || path.getParent().toRealPath().startsWith(modsDir.toRealPath())) {
            throw new WeftException("Choose a lock file outside the mods directory: " + path);
        }
        var lock = new ModpackLock(SCHEMA, new TreeMap<>(platform), jars, resolved);
        try {
            Files.writeString(path, GSON.toJson(lock) + "\n", CREATE_NEW, WRITE);
        } catch (FileAlreadyExistsException e) {
            throw new WeftException("Lock file already exists; choose a new filename to avoid overwriting it: " + path);
        }
    }

    List<LaunchSide> sides() {
        return Arrays.stream(LaunchSide.values()).filter(side -> resolved.containsKey(side.id())).toList();
    }

    void verifyInputs(Map<String, String> actualPlatform, Map<String, String> actualJars) {
        var problems = new ArrayList<String>();
        for (String id : new TreeSet<>(platform.keySet())) {
            if (!platform.get(id).equals(actualPlatform.get(id))) {
                problems.add(id + ": expected " + platform.get(id) + ", found " + actualPlatform.get(id));
            }
        }
        var filenames = new TreeSet<>(jars.keySet());
        filenames.addAll(actualJars.keySet());
        for (String name : filenames) {
            String expected = jars.get(name);
            String actual = actualJars.get(name);
            if (expected == null) problems.add("Unexpected JAR: " + name);
            else if (actual == null) problems.add("Missing JAR: " + name);
            else if (!expected.equals(actual)) problems.add("Changed JAR: " + name + " (SHA-256 " + expected + " -> " + actual + ")");
        }
        if (!problems.isEmpty()) {
            throw new WeftException("Modpack lock drift:\n - " + String.join("\n - ", problems)
                    + "\nRestore the locked pack, or check the intended update and write a new lock file.");
        }
    }

    void verifyResolution(Map<String, List<ResolvedMod>> actual) {
        var problems = new ArrayList<String>();
        for (LaunchSide side : sides()) {
            var expected = resolved.get(side.id());
            var found = actual.get(side.id());
            for (int i = 0; i < Math.max(expected.size(), found.size()); i++) {
                var before = i < expected.size() ? expected.get(i) : null;
                var after = i < found.size() ? found.get(i) : null;
                if (!Objects.equals(before, after)) {
                    problems.add("Resolved " + side.id() + " mod #" + (i + 1) + ": expected "
                            + describe(before) + ", found " + describe(after));
                    break;
                }
            }
        }
        WeftException.throwIfAny(problems, "modpack resolution differences");
    }

    private static WeftException invalid(Path path, String message) {
        return new WeftException("Invalid modpack lock " + path + ": " + message);
    }

    private static String describe(ResolvedMod mod) {
        return mod == null ? "<none>" : mod.id + " " + mod.version + " (" + mod.source + ")";
    }

    record ResolvedMod(String id, String version, String source) {
        static ResolvedMod of(ModMetadata mod) {
            return new ResolvedMod(mod.id(), mod.version(), mod.source().label());
        }
    }
}
