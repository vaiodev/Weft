package dev.weft.loader.mod;

import dev.weft.loader.WeftException;
import dev.weft.loader.launch.LaunchSide;
import net.fabricmc.loader.api.metadata.ModDependency.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ModDiscoveryTest {
    @TempDir Path gameDir;

    @Test
    void readsClientModsAndResolvesDependenciesAcrossJars() throws IOException {
        jar("b.jar", manifest("helper", "client", "{}"));
        jar("a.jar", manifest("example", "*", """
                {"minecraft":"26.1.2", "weft":">=0.1.0", "helper":"1.0.0"}
                """));
        jar("server.jar", manifest("dedicated", "server", "{\"serverlib\":\"*\"}"));
        var result = discover();
        // "example" depends on "helper", so helper initializes first.
        assertEquals(List.of("helper", "example"), result.stream().map(ModMetadata::id).toList());
        assertEquals(List.of("sample.Initializer"), result.getFirst().entrypoints().get("main"));
    }

    @Test
    void reportsBothFilesForADuplicateId() throws IOException {
        jar("a.jar", manifest("example", "*", "{}"));
        jar("b.jar", manifest("example", "server", "{}"));
        String error = assertThrows(WeftException.class, this::discover).getMessage();
        assertTrue(error.contains("duplicate mod id 'example'"));
        assertTrue(error.contains("a.jar") && error.contains("b.jar"));
    }

    @Test
    void reportsEveryBrokenModFileAtOnce() throws IOException {
        jar("a.jar", manifest("example", "*", "{}"));
        jar("b.jar", manifest("example", "*", "{}"));
        jar("broken.jar", (String) null);
        jar("malformed.jar", "{schemaVersion:1}");
        String error = assertThrows(WeftException.class, this::discover).getMessage();
        assertTrue(error.startsWith("3 mod file problems:\n - broken.jar: missing weft.mod.json"), error);
        assertTrue(error.contains("\n - malformed.jar: invalid weft.mod.json:"), error);
        assertTrue(error.contains("\n - b.jar: duplicate mod id 'example' 1.0.0 (also in a.jar, version 1.0.0); keep only one"), error);
    }

    @Test
    void saysWhyFilesInTheModsFolderAreIgnored() throws IOException {
        jar("a.jar", manifest("alpha", "*", "{}"));
        Files.writeString(gameDir.resolve("mods/old.jar.disabled"), "x");
        Files.writeString(gameDir.resolve("mods/pack.zip"), "x");
        Files.writeString(gameDir.resolve("mods/readme.txt"), "x");
        var previous = System.out;
        var captured = new java.io.ByteArrayOutputStream();
        System.setOut(new java.io.PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            assertEquals(List.of("alpha"), discover().stream().map(ModMetadata::id).toList());
        } finally {
            System.setOut(previous);
        }
        String log = captured.toString(StandardCharsets.UTF_8);
        assertTrue(log.contains("Ignoring old.jar.disabled in mods (disabled)"), log);
        assertTrue(log.contains("Ignoring pack.zip in mods (not a JAR; resource packs belong in resourcepacks/)"), log);
        assertTrue(log.contains("Ignoring readme.txt in mods (not a JAR)"), log);
    }

    @Test
    void explainsModsForOtherPlatformsAndLoaderJars() throws IOException {
        jar("forge.jar", Map.of("META-INF/mods.toml", new byte[]{1}));
        jar("neo.jar", Map.of("META-INF/neoforge.mods.toml", new byte[]{1}));
        jar("quilt.jar", Map.of("quilt.mod.json", new byte[]{1}));
        jar("fabric-loader.jar", Map.of("fabric.mod.json", """
                {"schemaVersion":1, "id":"fabricloader", "version":"0.19.2"}
                """.getBytes(StandardCharsets.UTF_8)));
        String error = assertThrows(WeftException.class, this::discover).getMessage();
        assertTrue(error.startsWith("4 mod file problems:"), error);
        assertTrue(error.contains("fabric-loader.jar!/fabric.mod.json (mod 'fabricloader'): this is Fabric Loader itself; Weft replaces it"), error);
        assertTrue(error.contains("forge.jar: this is a Forge mod; Weft loads Weft and Fabric mods only"), error);
        assertTrue(error.contains("neo.jar: this is a NeoForge mod;"), error);
        assertTrue(error.contains("quilt.jar: this is a Quilt mod;"), error);
    }

    @Test
    void reportsTheMissingManifestAndFieldWithFilename() throws IOException {
        Path broken = jar("broken.jar", (String) null);
        String missing = assertThrows(WeftException.class, this::discover).getMessage();
        assertEquals("broken.jar: missing weft.mod.json or fabric.mod.json at the JAR root", missing);
        Files.delete(broken);
        jar("incomplete.jar", "{\"schemaVersion\":1,\"id\":\"example\",\"version\":\"1.0.0\"}");
        assertEquals("incomplete.jar: missing required field 'name'",
                assertThrows(WeftException.class, this::discover).getMessage());
    }

    @Test
    void rejectsAMalformedManifest() throws IOException {
        jar("malformed.jar", "{schemaVersion:1}");
        assertTrue(assertThrows(WeftException.class, this::discover).getMessage()
                .startsWith("malformed.jar: invalid weft.mod.json:"));
    }

    @Test
    void reportsWrongDependencyVersionWithFilename() throws IOException {
        jar("future.jar", manifest("future", "*", "{\"weft\":\">=0.2.0\"}"));
        assertEquals("future.jar: mod 'future' requires weft >=0.2.0 (found 0.1.0); "
                        + "install the Weft loader version this mod asks for in the launcher profile",
                assertThrows(WeftException.class, this::discover).getMessage());
    }

    @Test
    void reportsAllDependencyProblemsAtOnce() throws IOException {
        jar("a.jar", manifest("alpha", "*", "{\"missing\":\"*\"}"));
        jar("b.jar", extend(manifest("beta", "*", "{\"weft\":\">=0.2.0\"}"), "\"breaks\":{\"alpha\":\"*\"}"));
        assertEquals("""
                3 mod dependency problems:
                 - a.jar: mod 'alpha' requires missing * (not present on the client)
                 - b.jar: mod 'beta' requires weft >=0.2.0 (found 0.1.0); install the Weft loader version this mod asks for in the launcher profile
                 - b.jar: mod 'beta' is incompatible with alpha * (found 1.0.0); remove one of them""",
                assertThrows(WeftException.class, this::discover).getMessage());
    }

    @Test
    void tellsPlayersHowToFixWellKnownDependencies() throws IOException {
        jar("a.jar", manifest("alpha", "*", "{\"minecraft\":\"26.1.1\", \"weft-api\":\"*\"}"));
        String error = assertThrows(WeftException.class, this::discover).getMessage();
        assertTrue(error.contains("requires minecraft 26.1.1 (found 26.1.2); this mod is made for a different Minecraft version, "
                + "get the build for Minecraft 26.1.2"), error);
        assertTrue(error.contains("requires weft-api * (not present on the client); install the Weft API JAR in the mods folder"), error);
    }

    @Test
    void suggestsAnInstalledIdForATypo() throws IOException {
        jar("a.jar", manifest("sodium-extra", "*", "{}"));
        jar("b.jar", manifest("addon", "*", "{\"sodium-extar\":\"*\"}"));
        assertEquals("b.jar: mod 'addon' requires sodium-extar * (not present on the client; did you mean 'sodium-extra'?)",
                assertThrows(WeftException.class, this::discover).getMessage());
        assertEquals("", ModResolver.similar("zzz-unrelated", List.of("sodium-extra", "minecraft")));
    }

    @Test
    void doesNotConsiderServerModsPresentOnClient() throws IOException {
        jar("server.jar", manifest("backend", "server", "{}"));
        jar("client.jar", manifest("frontend", "client", "{\"backend\":\"*\"}"));
        assertEquals("client.jar: mod 'frontend' requires backend * (not present on the client; server.jar is server-only)",
                assertThrows(WeftException.class, this::discover).getMessage());
    }

    @Test
    void doesNotConsiderClientModsPresentOnTheDedicatedServer() throws IOException {
        jar("client.jar", manifest("frontend", "client", "{}"));
        jar("server.jar", manifest("backend", "server", "{\"frontend\":\"*\"}"));
        var error = assertThrows(WeftException.class,
                () -> ModDiscovery.discover(gameDir, "26.1.2", "0.1.0", LaunchSide.SERVER));
        assertEquals("server.jar: mod 'backend' requires frontend * (not present on the server; client.jar is client-only)", error.getMessage());
    }

    @Test
    void rejectsUnsupportedVersionRanges() throws IOException {
        jar("range.jar", manifest("future", "*", "{\"weft\":\">=0.1 snapshot\"}"));
        assertTrue(assertThrows(WeftException.class, this::discover).getMessage()
                .startsWith("range.jar: depends.weft: Unsupported version constraint '>=0.1 snapshot'"));
    }

    @Test
    void acceptsCaretRanges() throws IOException {
        jar("range.jar", manifest("future", "*", "{\"weft\":\"^0.1.0\"}"));
        assertEquals(List.of("future"), discover().stream().map(ModMetadata::id).toList());
    }

    @Test
    void ordersByDependenciesAndKeepsDiscoveryOrderOtherwise() throws IOException {
        jar("a.jar", manifest("alpha", "*", "{\"gamma\":\"*\"}"));
        jar("b.jar", manifest("beta", "*", "{}"));
        jar("c.jar", manifest("gamma", "*", "{\"delta\":\"*\"}"));
        jar("d.jar", manifest("delta", "*", "{}"));
        assertEquals(List.of("beta", "delta", "gamma", "alpha"), discover().stream().map(ModMetadata::id).toList());
    }

    @Test
    void toleratesDependencyCycles() throws IOException {
        jar("a.jar", manifest("alpha", "*", "{\"beta\":\"*\"}"));
        jar("b.jar", manifest("beta", "*", "{\"alpha\":\"*\"}"));
        assertEquals(List.of("alpha", "beta"), discover().stream().map(ModMetadata::id).toList());
    }

    @Test
    void choosesBetweenDependencyCyclesInDiscoveryOrder() throws IOException {
        jar("a.jar", extend(manifest("alpha", "*", "{\"delta\":\"*\"}"), "\"recommends\":{\"beta\":\"*\"}"));
        jar("b.jar", manifest("beta", "*", "{\"gamma\":\"*\"}"));
        jar("c.jar", manifest("gamma", "*", "{\"beta\":\"*\"}"));
        jar("d.jar", manifest("delta", "*", "{\"epsilon\":\"*\"}"));
        jar("e.jar", manifest("epsilon", "*", "{\"delta\":\"*\"}"));
        // Alpha is waiting on two cycles. Pick the first-discovered dependency, not the first requirement.
        assertEquals(List.of("beta", "gamma", "delta", "alpha", "epsilon"), discover().stream().map(ModMetadata::id).toList());
    }

    @Test
    void namesOnlyTheModsInADependencyCycle() throws IOException {
        jar("a.jar", manifest("alpha", "*", "{\"beta\":\"*\"}"));
        jar("b.jar", manifest("beta", "*", "{\"alpha\":\"*\"}"));
        jar("c.jar", manifest("gamma", "*", "{\"alpha\":\"*\"}"));
        var previous = System.err;
        var captured = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            assertEquals(List.of("alpha", "beta", "gamma"), discover().stream().map(ModMetadata::id).toList());
        } finally {
            System.setErr(previous);
        }
        String log = captured.toString(StandardCharsets.UTF_8);
        assertTrue(log.contains("Dependency cycle alpha -> beta -> alpha; initializing alpha first"), log);
        assertFalse(log.contains("gamma"), log);
    }

    @Test
    void rejectsBrokenCombinations() throws IOException {
        jar("a.jar", extend(manifest("alpha", "*", "{}"), "\"breaks\":{\"beta\":\"<2.0.0\"}"));
        jar("b.jar", manifest("beta", "*", "{}"));
        assertEquals("a.jar: mod 'alpha' is incompatible with beta <2.0.0 (found 1.0.0); remove one of them",
                assertThrows(WeftException.class, this::discover).getMessage());
    }

    @Test
    void recommendsOnlyWarnsAndOrders() throws IOException {
        jar("a.jar", extend(manifest("alpha", "*", "{}"), "\"recommends\":{\"beta\":\"*\", \"missing\":\"*\"}"));
        jar("b.jar", manifest("beta", "*", "{}"));
        assertEquals(List.of("beta", "alpha"), discover().stream().map(ModMetadata::id).toList());
    }

    @Test
    void loadsNestedModsAndLibraries() throws IOException {
        byte[] library = jarBytes(Map.of("lib/Thing.class", new byte[]{1}));
        byte[] child = jarBytes(Map.of("weft.mod.json", manifest("child", "*", "{}").getBytes(StandardCharsets.UTF_8)));
        jar("parent.jar", Map.of(
                "weft.mod.json", extend(manifest("parent", "*", "{\"child\":\"*\"}"),
                        "\"jars\":[\"META-INF/jars/child.jar\", \"META-INF/jars/lib.jar\"]").getBytes(StandardCharsets.UTF_8),
                "META-INF/jars/child.jar", child,
                "META-INF/jars/lib.jar", library));
        var result = discover();
        assertEquals(List.of("child", "parent"), result.stream().map(ModMetadata::id).toList());
        assertEquals("parent", result.getFirst().parent());
        assertEquals(1, result.get(1).libraries().size());
        assertTrue(Files.isRegularFile(result.get(1).libraries().getFirst()));
        assertEquals(2, result.get(1).classpath().size());
    }

    @Test
    void topLevelModWinsOverBundledCopy() throws IOException {
        byte[] child = jarBytes(Map.of("weft.mod.json", manifest("child", "*", "{}").replace("1.0.0", "9.0.0")
                .getBytes(StandardCharsets.UTF_8)));
        jar("parent.jar", Map.of(
                "weft.mod.json", extend(manifest("parent", "*", "{}"), "\"jars\":[\"META-INF/jars/child.jar\"]")
                        .getBytes(StandardCharsets.UTF_8),
                "META-INF/jars/child.jar", child));
        jar("child.jar", manifest("child", "*", "{}"));
        var result = discover();
        assertEquals("1.0.0", result.stream().filter(mod -> mod.id().equals("child")).findFirst().orElseThrow().version());
    }

    @Test
    void reportsMissingNestedJar() throws IOException {
        jar("parent.jar", extend(manifest("parent", "*", "{}"), "\"jars\":[\"META-INF/jars/gone.jar\"]"));
        assertEquals("parent.jar: declared nested JAR 'META-INF/jars/gone.jar' does not exist in the mod",
                assertThrows(WeftException.class, this::discover).getMessage());
    }

    @Test
    void readsFabricSchemaOneAndOrdersBothDirectionsThroughAliases() throws IOException {
        jar("a-weft.jar", manifest("downstream", "*", "{\"bridge\":\">=1.2.3\"}"));
        jar("b-fabric.jar", fabric("""
                {"schemaVersion": 1, "id": "fabric_helper", "version": "1.2.3+local", "provides": ["bridge"],
                 "depends": {"upstream": [">=2 <3", "=1.0"], "minecraft": "~26.1-", "java": ">=25"},
                 "recommends": {"not_installed": ">=1"}, "conflicts": {"upstream": "*"}, "suggests": {"other": "*"},
                 "entrypoints": {"main": ["sample.Main"], "integration": [{"adapter":"default", "value":"sample.Hooks::provider"}]},
                 "jars": [], "mixins": ["common.json", {"config":"client.json", "environment":"client"},
                            {"config":"server.json", "environment":"server"}], "classTweaker": "test.classtweaker",
                 "authors": [{"name": "Example", "contact":{"email":"example@example.com"}}],
                 "contributors": ["Helper"], "license": ["Apache-2.0"], "contact": {"sources":"https://example.com"},
                 "icon": {"16":"small.png", "64":"large.png"}, "custom": {"setting": [true, null, 7]}}
                """));
        jar("c-weft.jar", manifest("upstream", "*", "{}"));
        var mods = discover();
        assertEquals(List.of("upstream", "fabric_helper", "downstream"), mods.stream().map(ModMetadata::id).toList());
        var helper = mods.get(1);
        assertEquals("fabric_helper", helper.name());
        assertEquals("test.classtweaker", helper.accessWidener());
        assertEquals(List.of("common.json", "client.json"), helper.mixins(LaunchSide.CLIENT));
        assertEquals(List.of("common.json", "server.json"), helper.mixins(LaunchSide.SERVER));
        var data = helper.fabric();
        assertEquals("sample.Hooks::provider", data.entrypoints().get("integration").getFirst().value());
        assertEquals("example@example.com", data.authors().getFirst().contact().get("email"));
        assertEquals("large.png", data.icons().ceilingEntry(32).getValue());
        assertEquals(7, data.custom().getAsJsonArray("setting").get(2).getAsInt());
        assertTrue(data.requirements().stream().anyMatch(requirement -> requirement.kind() == Kind.CONFLICTS));
    }

    @Test
    void readsImplicitSchemaZeroWithItsOriginalMeaning() throws IOException {
        jar("legacy.jar", fabric("""
                {"id":"legacy", "version":"text build", "side":"client", "initializers":["sample.Legacy"],
                 "requires":{"minecraft":["26.1.2", "unknown"]}, "conflicts":{"missing":"*"}, "recommends":{"optional":"*"},
                 "mixins":{"common":"common.json", "client":["legacy.json"], "server":"server.json"},
                 "links":"https://example.com", "authors":["Jane Doe <jane@example.com> (https://example.com)"]}
                """));
        var legacy = discover().getFirst();
        assertEquals(0, legacy.fabric().schema());
        assertEquals("sample.Legacy", legacy.fabric().entrypoints().get("legacy").getFirst().value());
        assertEquals(List.of("common.json", "legacy.json"), legacy.mixins(LaunchSide.CLIENT));
        assertEquals(List.of(Kind.DEPENDS, Kind.BREAKS, Kind.SUGGESTS), legacy.requirements().stream().map(ModRequirement::kind).toList());
        assertEquals("Jane Doe", legacy.fabric().authors().getFirst().name());
        assertEquals("jane@example.com", legacy.fabric().authors().getFirst().contact().get("email"));
        assertTrue(ModDiscovery.discover(gameDir, "26.1.2", "0.1.0", LaunchSide.SERVER).isEmpty());
    }

    @Test
    void fallsBackToCompatibleNestedVersionAndDiscardsItsOtherVersionsChildren() throws IOException {
        byte[] extra = jarBytes(fabric("{\"schemaVersion\":1,\"id\":\"ghost\",\"version\":\"1\"}"));
        byte[] older = jarBytes(fabric("{\"schemaVersion\":1,\"id\":\"shared\",\"version\":\"1.2\"}"));
        byte[] newer = jarBytes(Map.of("fabric.mod.json", """
                {"schemaVersion":1,"id":"shared","version":"2","jars":[{"file":"ghost.jar"}]}
                """.getBytes(StandardCharsets.UTF_8), "ghost.jar", extra));
        jar("parent.jar", Map.of("fabric.mod.json", """
                {"schemaVersion":1,"id":"parent","version":"1","jars":[{"file":"old.jar"},{"file":"new.jar"}]}
                """.getBytes(StandardCharsets.UTF_8), "old.jar", older, "new.jar", newer));
        jar("consumer.jar", manifest("consumer", "*", "{\"shared\":\"<2\"}"));
        var mods = discover();
        assertFalse(mods.stream().anyMatch(mod -> mod.id().equals("ghost")));
        var shared = mods.stream().filter(mod -> mod.id().equals("shared")).findFirst().orElseThrow();
        assertEquals("1.2", shared.version());
        assertEquals("old.jar", shared.nestedPath());
        assertEquals("parent", shared.parent());
    }

    @Test
    void rejectsAliasCollisionAndReportsBothProviders() throws IOException {
        jar("native.jar", manifest("shared", "*", "{}"));
        jar("bridge.jar", fabric("{\"schemaVersion\":1,\"id\":\"bridge\",\"version\":\"1\",\"provides\":[\"shared\"]}"));
        var error = assertThrows(WeftException.class, this::discover).getMessage();
        assertTrue(error.contains("bridge.jar") && error.contains("native.jar") && error.contains("'shared'"), error);
    }

    @Test
    void checksFabricBreaksAgainstWeftAndDoesNotReadChildrenOfAnInactiveParent() throws IOException {
        jar("native.jar", manifest("native_mod", "*", "{}"));
        jar("side.jar", fabric("""
                {"schemaVersion":1,"id":"side_mod","version":"1","environment":"server",
                 "jars":[{"file":"not_on_client.jar"}]}
                """));
        assertEquals(List.of("native_mod"), discover().stream().map(ModMetadata::id).toList());
        jar("breaker.jar", fabric("""
                {"schemaVersion":1,"id":"breaker","version":"1","breaks":{"native_mod":["2", "1"]}}
                """));
        assertTrue(assertThrows(WeftException.class, this::discover).getMessage().contains("'breaker' is incompatible with native_mod"));
    }

    private static Map<String, byte[]> fabric(String manifest) {
        return Map.of("fabric.mod.json", manifest.getBytes(StandardCharsets.UTF_8));
    }

    private static String extend(String manifest, String fields) {
        int end = manifest.lastIndexOf('}');
        return manifest.substring(0, end) + ", " + fields + manifest.substring(end);
    }

    private Path jar(String name, Map<String, byte[]> entries) throws IOException {
        Path path = Files.createDirectories(gameDir.resolve("mods")).resolve(name);
        Files.write(path, jarBytes(entries));
        return path;
    }

    private static byte[] jarBytes(Map<String, byte[]> entries) throws IOException {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var out = new JarOutputStream(bytes)) {
            for (var entry : new java.util.TreeMap<>(entries).entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    @Test
    void acceptsTheSameModIdBoundariesAsShuttle() throws IOException {
        String longest = "a".repeat(64);
        jar("a.jar", manifest("0_", "*", "{}"));
        jar("b.jar", manifest(longest, "*", "{\"0_\":\"*\"}"));
        assertEquals(List.of("0_", longest), discover().stream().map(ModMetadata::id).toList());
        jar("too-long.jar", manifest(longest + "x", "*", "{}"));
        assertTrue(assertThrows(WeftException.class, this::discover).getMessage().startsWith("too-long.jar: invalid or reserved mod id"));
    }

    private List<ModMetadata> discover() throws IOException {
        return ModDiscovery.discover(gameDir, "26.1.2", "0.1.0", LaunchSide.CLIENT);
    }

    private Path jar(String name, String manifest) throws IOException {
        Path path = Files.createDirectories(gameDir.resolve("mods")).resolve(name);
        try (var out = new JarOutputStream(Files.newOutputStream(path))) {
            if (manifest != null) {
                out.putNextEntry(new JarEntry("weft.mod.json"));
                out.write(manifest.getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return path;
    }

    private static String manifest(String id, String environment, String depends) {
        return """
                {"schemaVersion":1, "id":"%s", "version":"1.0.0", "name":"Test mod", "environment":"%s",
                 "entrypoints":{"main":["sample.Initializer"], "client":[], "server":[]},
                 "mixins":[], "depends":%s}
                """.formatted(id, environment, depends);
    }
}
