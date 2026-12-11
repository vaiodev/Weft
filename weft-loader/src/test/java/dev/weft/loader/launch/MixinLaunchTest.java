package dev.weft.loader.launch;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import weft.fixture.FabricStartupFixture;
import weft.fixture.LifecycleEntrypoint;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class MixinLaunchTest {
    @TempDir Path temp;

    @Test
    void clientMixinsRunEntrypointsAfterBootstrapAndLogEachTitleOpening() throws Exception {
        Path gameDir = Files.createDirectories(temp.resolve("game directory"));
        installMods(gameDir, LaunchSide.CLIENT);
        String[] args = {"--gameDir", gameDir.toString(), "--version", "not-the-jar-version"};
        var result = launch(LaunchSide.CLIENT, args);
        assertEquals(0, result.exitCode(), result.output());
        assertEquals(List.of("fixture: arguments " + Arrays.toString(args), "fixture: registries ready",
                "[ExampleMod] Hello from Weft!", "fixture: main", "fixture: registries frozen", "fixture: client",
                "fixture: building initial screens", "[ExampleMod] Mixin aktiv!", "fixture: title opened",
                "fixture: building initial screens", "[ExampleMod] Mixin aktiv!", "fixture: title opened",
                "fixture: starting listener"), result.events());
        assertTrue(result.output().contains("Skipping server-only mod inactive"), result.output());
        assertFalse(Files.exists(gameDir.resolve("logs/weft-startup.json")));
    }

    @Test
    void serverMixinsRunOnlyCommonAndDedicatedServerEntrypointsBeforeTheListener() throws Exception {
        installMods(temp, LaunchSide.SERVER);
        Files.createDirectories(temp.resolve("logs"));
        Files.writeString(temp.resolve("logs/weft.log"), "last launch");
        String[] args = {"nogui", "--port", "0"};
        var result = launch(LaunchSide.SERVER, args);
        assertEquals(0, result.exitCode(), result.output());
        assertEquals(List.of("fixture: arguments " + Arrays.toString(args), "fixture: registries ready",
                "[ExampleMod] Hello from Weft!", "fixture: main", "fixture: registries frozen", "fixture: server",
                "fixture: starting listener", "fixture: starting listener"), result.events());
        assertTrue(result.output().contains("Skipping client-only mod inactive"), result.output());
        assertFalse(result.output().contains("TitleScreen"), result.output());
        // Weft logs before Minecraft's own logging starts, so it keeps its own file in the game directory.
        String weftLog = Files.readString(temp.resolve("logs/weft.log"));
        assertTrue(weftLog.contains("] [INFO] Skipping client-only mod inactive"), weftLog);
        assertTrue(weftLog.contains("] [INFO] Initialized "), weftLog);
        assertEquals("last launch", Files.readString(temp.resolve("logs/weft-previous.log")));
    }

    @Test
    void defersTheClientEntrypointWhenTheSideHookPrecedesTheRegistryFreeze() throws Exception {
        installMods(temp, LaunchSide.CLIENT);
        var result = launch(LaunchSide.CLIENT, "--fixture-delayed-registry-freeze");
        assertEquals(0, result.exitCode(), result.output());
        var order = List.of("fixture: registries ready", "fixture: early client hook", "fixture: main",
                "fixture: registries frozen", "fixture: client");
        assertEquals(order, result.events().stream().filter(order::contains).toList(), result.output());
    }

    @Test
    void runsFabricClientOnceBeforeADelayedFreezeButKeepsTheWeftClientAfterIt() throws Exception {
        installMods(temp, LaunchSide.CLIENT);
        installFabricFixture(temp.resolve("mods"));
        writeFabricStartupFixture("legacy.jar", """
                {"id":"legacy_fixture","version":"1.0.0","initializers":["weft.fixture.FabricStartupFixture"]}
                """);
        var result = launchWithReport(LaunchSide.CLIENT, "--fixture-delayed-registry-freeze");
        assertEquals(0, result.exitCode(), result.output());
        var order = List.of("fixture: registries ready", "fixture: early client hook", "fabric fixture: main class",
                "fabric fixture: client field", "fixture: registries frozen", "fixture: client");
        assertEquals(order, result.output().lines().filter(order::contains).toList(), result.output());
        assertEquals(1, result.output().lines().filter("legacy fixture: client"::equals).count(), result.output());
        var phases = phases(startupReport());
        assertEquals(List.of("preLaunch", "main", "client (Fabric, before registry freeze)", "client"), phaseNames(phases));
        assertEquals(List.of("examplemod", "fabric_fixture", "fixture"), timedModIds(phases.get(1)));
        assertEquals(List.of("fabric_fixture", "legacy_fixture"), timedModIds(phases.get(2)));
        assertEquals(List.of("fixture"), timedModIds(phases.get(3)));
    }

    @Test
    void clearsTheModContextAfterAnEntrypointFails() throws Exception {
        installMods(temp, LaunchSide.CLIENT);
        var result = launchWithReport(LaunchSide.CLIENT, "--fixture-failing-init");
        assertNotEquals(0, result.exitCode(), result.output());
        assertTrue(result.events().contains("fixture: context cleared on failure"), result.output());
        assertTrue(result.output().contains("deliberate entrypoint failure"), result.output());
        var phases = phases(startupReport());
        assertEquals(List.of("preLaunch", "main"), phaseNames(phases));
        assertModTime(phases.getLast(), "fixture", 1, 1);
    }

    @Test
    void profilesFailedFabricPreLaunchAttemptsWithoutChangingErrorAggregation() throws Exception {
        Files.createDirectory(temp.resolve("mods"));
        writeFabricStartupFixture("pre-launch.jar", """
                {"schemaVersion":1,"id":"pre_fixture","version":"1.0.0","entrypoints":{"preLaunch":[
                 "weft.fixture.FabricStartupFixture::fail", "weft.fixture.FabricStartupFixture::finish"]}}
                """);
        var result = launchWithReport(LaunchSide.CLIENT);
        assertNotEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("deliberate Fabric preLaunch failure"), result.output());
        assertTrue(result.output().contains("Fabric fixture: second preLaunch still called"), result.output());
        assertTrue(result.events().isEmpty(), result.output());
        var phases = phases(startupReport());
        assertEquals(List.of("preLaunch"), phaseNames(phases));
        assertModTime(phases.getFirst(), "pre_fixture", 2, 1);
    }

    @Test
    void anUnwritableStartupReportDoesNotPreventStartup() throws Exception {
        installMods(temp, LaunchSide.SERVER);
        Path blocked = Files.createDirectories(temp.resolve("logs/weft-startup.json"));
        Files.writeString(blocked.resolve("keep"), "not a report");
        var result = launchWithReport(LaunchSide.SERVER);
        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("Could not save startup report"), result.output());
        assertTrue(result.events().contains("fixture: starting listener"), result.output());
        assertEquals("not a report", Files.readString(blocked.resolve("keep")));
    }

    @Test
    void invokesRealFabricLoaderContractsOnTheClient() throws Exception {
        assertFabricLaunch(LaunchSide.CLIENT, "client field", "server method");
    }

    @Test
    void invokesRealFabricLoaderContractsOnTheDedicatedServer() throws Exception {
        assertFabricLaunch(LaunchSide.SERVER, "server method", "client field");
    }

    private void assertFabricLaunch(LaunchSide side, String expected, String opposite) throws Exception {
        Path mods = Files.createDirectories(temp.resolve("mods"));
        installExample(mods);
        installFabricFixture(mods);
        var result = launchWithReport(side, "--accessToken", "fixture-secret", "--accessToken=fixture-secret");
        assertEquals(0, result.exitCode(), result.output());
        assertEquals(List.of("fabric fixture: preLaunch contracts OK", "fabric fixture: custom adapter data",
                        "fabric fixture: main class", "fabric fixture: " + expected),
                result.output().lines().filter(line -> line.startsWith("fabric fixture: ")).toList());
        assertFalse(result.output().contains("fabric fixture: " + opposite), result.output());
        assertTrue(result.output().indexOf("[ExampleMod] Hello from Weft!") < result.output().indexOf("fabric fixture: main class"),
                result.output());
        assertTrue(result.output().indexOf("fixture: registries frozen") < result.output().indexOf("fabric fixture: " + expected),
                result.output());
        var report = startupReport();
        assertEquals(side.id(), report.get("side").getAsString());
        assertFalse(report.toString().contains("fixture-secret"));
        var phases = phases(report);
        assertEquals(List.of("preLaunch", "main", side.id()), phaseNames(phases));
        assertModTime(phases.getFirst(), "fabric_fixture", 1, 0);
        assertModTime(phases.get(1), "fabric_fixture", 1, 0);
        assertModTime(phases.getLast(), "fabric_fixture", 1, 0);
    }

    private JsonObject startupReport() throws IOException {
        return JsonParser.parseString(Files.readString(temp.resolve("logs/weft-startup.json"))).getAsJsonObject();
    }

    private static List<JsonObject> phases(JsonObject report) {
        return report.getAsJsonArray("phases").asList().stream().map(JsonElement::getAsJsonObject).toList();
    }

    private static List<String> phaseNames(List<JsonObject> phases) {
        return phases.stream().map(phase -> phase.get("phase").getAsString()).toList();
    }

    private static List<String> timedModIds(JsonObject phase) {
        return phase.getAsJsonArray("mods").asList().stream().map(row -> row.getAsJsonObject().get("id").getAsString())
                .sorted().toList();
    }

    private static void assertModTime(JsonObject phase, String id, int attempts, int failures) {
        double previous = phase.get("durationMillis").getAsDouble();
        JsonObject found = null;
        for (var row : phase.getAsJsonArray("mods")) {
            var mod = row.getAsJsonObject();
            double millis = mod.get("durationMillis").getAsDouble();
            assertTrue(millis >= 0 && millis <= previous, phase.toString());
            previous = millis;
            if (mod.get("id").getAsString().equals(id)) found = mod;
        }
        assertNotNull(found, phase.toString());
        assertEquals(attempts, found.get("entrypoints").getAsInt());
        assertEquals(failures, found.get("failedEntrypoints").getAsInt());
    }

    @Test
    void rejectsAConfigThatOnlyExistsInAnotherModJar() throws Exception {
        Path mods = Files.createDirectories(temp.resolve("mods"));
        writeMod(mods.resolve("other.jar"), "other", "*", null, false, "{}");
        writeMod(mods.resolve("wrong-owner.jar"), "wrongowner", "*", "borrowed.mixins.json", false, null);
        var result = launch(LaunchSide.SERVER);
        assertNotEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("wrong-owner.jar: Mixin config 'borrowed.mixins.json': expected a configuration file in this mod JAR"), result.output());
        assertTrue(result.events().isEmpty(), result.output());
    }

    @Test
    void rejectsTwoModsDeclaringTheSameConfigName() throws Exception {
        Path mods = Files.createDirectories(temp.resolve("mods"));
        installExample(mods);
        writeMod(mods.resolve("second.jar"), "second", "*", "examplemod.mixins.json", false, "{}");
        var result = launch(LaunchSide.SERVER);
        assertNotEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("second.jar: Mixin config 'examplemod.mixins.json': already declared by example-mod"), result.output());
        assertTrue(result.output().contains("[mod 'examplemod'] [mod 'second']"), result.output());
        assertTrue(result.events().isEmpty(), result.output());
    }

    @Test
    void readsAFabricMixinsRefmapFromItsOwnJar() throws Exception {
        Path mods = Files.createDirectories(temp.resolve("mods"));
        try (var jar = new JarOutputStream(Files.newOutputStream(mods.resolve("b-fabric.jar")))) {
            put(jar, "fabric.mod.json", """
                    {"schemaVersion":1,"id":"refmap_fixture","version":"1.0.0",
                     "mixins":[{"config":"remap.mixins.json","environment":"client"}]}
                    """.getBytes(StandardCharsets.UTF_8));
            put(jar, "remap.mixins.json", """
                    {"required":true,"minVersion":"0.8.7","package":"weft.fixture",
                     "compatibilityLevel":"JAVA_25","client":["RefmapMixin"],"refmap":"same.refmap.json"}
                    """.getBytes(StandardCharsets.UTF_8));
            put(jar, "same.refmap.json", """
                    {"mappings":{"weft/fixture/RefmapMixin":{"fixtureAlias()V":"added()V"}}}
                    """.getBytes(StandardCharsets.UTF_8));
            putClass(jar, "weft.fixture.RefmapMixin");
        }
        // The manifest of this earlier JAR doesn't claim the filename, but classpath-wide lookup would still find it first.
        try (var jar = new JarOutputStream(Files.newOutputStream(mods.resolve("a-unrelated.jar")))) {
            put(jar, "fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"other\",\"version\":\"1.0.0\"}".getBytes(StandardCharsets.UTF_8));
            put(jar, "same.refmap.json", "{}".getBytes(StandardCharsets.UTF_8));
        }
        var result = launch(LaunchSide.CLIENT);
        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.events().contains("fixture: mapped target reached"), result.output());
    }

    @Test
    void reportsAConfigThatMixinCouldNotParseBeforeInvokingMinecraft() throws Exception {
        Path mods = Files.createDirectories(temp.resolve("mods"));
        writeMod(mods.resolve("broken.jar"), "broken", "*", "broken.mixins.json", false, "not JSON");
        var result = launch(LaunchSide.SERVER);
        assertNotEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("broken.jar: Mixin config 'broken.mixins.json': could not be loaded"), result.output());
        assertTrue(result.events().isEmpty(), result.output());
    }

    @Test
    void runsTheDevelopmentModWithClassesAndResourcesInDifferentDirectories() throws Exception {
        var roots = splitExample();
        var result = launchWithRoots(LaunchSide.CLIENT, roots);
        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("Found mod examplemod 1.0.0 (Example Mod; development output:"), result.output());
        assertEquals(List.of("[ExampleMod] Hello from Weft!", "[ExampleMod] Mixin aktiv!", "[ExampleMod] Mixin aktiv!"),
                result.events().stream().filter(line -> line.startsWith("[ExampleMod] ")).toList());
    }

    @Test
    void doesNotStealAConfigFromAJarForADevelopmentMod() throws Exception {
        var roots = splitExample();
        Files.delete(roots.getLast().resolve("examplemod.mixins.json"));
        var mods = Files.createDirectories(temp.resolve("mods"));
        writeMod(mods.resolve("borrowed.jar"), "other", "*", null, false, "{}");
        var manifest = roots.getLast().resolve("weft.mod.json");
        Files.writeString(manifest, Files.readString(manifest).replace("examplemod.mixins.json", "borrowed.mixins.json"));
        var result = launchWithRoots(LaunchSide.CLIENT, roots);
        assertNotEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains(manifest.toRealPath() + ": Mixin config 'borrowed.mixins.json': expected a configuration file in this development mod"),
                result.output());
    }

    @Test
    void doesNotLoadOppositeSideDevelopmentOutputs() throws Exception {
        var roots = splitExample();
        var manifest = roots.getLast().resolve("weft.mod.json");
        Files.writeString(manifest, Files.readString(manifest).replace("\"environment\": \"*\"", "\"environment\": \"client\""));
        Files.delete(roots.getLast().resolve("examplemod.mixins.json"));
        var result = launchWithRoots(LaunchSide.SERVER, roots);
        assertEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("Skipping client-only mod examplemod"), result.output());
        assertTrue(result.output().contains("Found 1 active mod(s)"), result.output()); // bundled MixinExtras only
    }

    @Test
    void reportsAnExplicitDevelopmentModWithoutAManifest() throws Exception {
        var result = launchWithRoots(LaunchSide.CLIENT, List.of(Files.createDirectories(temp.resolve("classes"))));
        assertNotEquals(0, result.exitCode(), result.output());
        assertTrue(result.output().contains("weft.dev.mods: missing weft.mod.json"), result.output());
    }

    private List<Path> splitExample() throws IOException {
        Path classes = Files.createDirectories(temp.resolve("mod classes"));
        Path resources = Files.createDirectories(temp.resolve("mod resources"));
        try (var jar = new JarFile(System.getProperty("weft.test.exampleJar"))) {
            for (var entry : jar.stream().filter(e -> !e.isDirectory() && !e.getName().startsWith("META-INF/")).toList()) {
                Path file = (entry.getName().endsWith(".class") ? classes : resources).resolve(entry.getName());
                Files.createDirectories(file.getParent());
                try (var in = jar.getInputStream(entry)) {
                    Files.copy(in, file);
                }
            }
        }
        return List.of(classes, resources);
    }

    private void installMods(Path gameDir, LaunchSide side) throws IOException {
        Path mods = Files.createDirectories(gameDir.resolve("mods"));
        installExample(mods);
        writeMod(mods.resolve("fixture.jar"), "fixture", "*", null, true, null);
        writeMod(mods.resolve("inactive.jar"), "inactive", side == LaunchSide.CLIENT ? "server" : "client",
                "missing.mixins.json", false, null);
    }

    private static void installExample(Path mods) throws IOException {
        Path example = Path.of(System.getProperty("weft.test.exampleJar"));
        Files.copy(example, mods.resolve(example.getFileName()));
    }

    private static void installFabricFixture(Path mods) throws IOException {
        Files.copy(Path.of(System.getProperty("weft.test.fabricFixtureJar")), mods.resolve("fabric-fixture.jar"));
    }

    private void writeFabricStartupFixture(String filename, String manifest) throws IOException {
        try (var jar = new JarOutputStream(Files.newOutputStream(temp.resolve("mods").resolve(filename)))) {
            put(jar, "fabric.mod.json", manifest.getBytes(StandardCharsets.UTF_8));
            putClass(jar, FabricStartupFixture.class.getName());
        }
    }

    private static void writeMod(Path file, String id, String side, String configName,
                                 boolean hasEntrypoints, String configContents) throws IOException {
        String entries = hasEntrypoints ? "[\"" + LifecycleEntrypoint.class.getName() + "\"]" : "[]";
        String mixins = configName == null ? "[]" : "[\"" + configName + "\"]";
        try (var jar = new JarOutputStream(Files.newOutputStream(file))) {
            put(jar, "weft.mod.json", """
                    {"schemaVersion":1,"id":"%s","version":"1.0.0","name":"Fixture","environment":"%s",
                     "entrypoints":{"main":%s,"client":%s,"server":%s},"mixins":%s,"depends":{}}
                    """.formatted(id, side, entries, entries, entries, mixins).getBytes(StandardCharsets.UTF_8));
            if (hasEntrypoints) {
                putClass(jar, LifecycleEntrypoint.class.getName());
            }
            if (configContents != null) {
                put(jar, configName == null ? "borrowed.mixins.json" : configName, configContents.getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private Result launch(LaunchSide side, String... args) throws Exception {
        return launch(side, List.of(), false, args);
    }

    private Result launchWithReport(LaunchSide side, String... args) throws Exception {
        return launch(side, List.of(), true, args);
    }

    private Result launchWithRoots(LaunchSide side, List<Path> roots, String... args) throws Exception {
        return launch(side, roots, false, args);
    }

    private Result launch(LaunchSide side, List<Path> roots, boolean report, String... args) throws Exception {
        Path game = temp.resolve("fake-game.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(game))) {
            put(jar, "version.json", "{\"id\":\"26.1.2\"}".getBytes(StandardCharsets.UTF_8));
            putClass(jar, "net.minecraft.core.registries.BuiltInRegistries");
            putClass(jar, "net.minecraft.server.Bootstrap");
            putClass(jar, "net.minecraft.server.Main");
            putClass(jar, "net.minecraft.server.dedicated.DedicatedServer");
            if (side == LaunchSide.CLIENT) {
                putClass(jar, "net.minecraft.client.main.Main");
                putClass(jar, "net.minecraft.client.main.GameConfig");
                putClass(jar, "net.minecraft.client.ClientBootstrap");
                putClass(jar, "net.minecraft.client.Minecraft");
                putClass(jar, "net.minecraft.client.Minecraft$GameLoadCookie");
                putClass(jar, "net.minecraft.client.gui.screens.TitleScreen");
            }
        }
        // Mixin has JVM-wide state. Just like the real launchers, each side gets its own JVM.
        Path java = ProcessHandle.current().info().command().map(Path::of).orElseThrow();
        String classpath = System.getProperty("weft.test.launchClasspath") + File.pathSeparator + game;
        String mainClass = side == LaunchSide.CLIENT ? WeftClient.class.getName() : WeftServer.class.getName();
        var command = new ArrayList<>(List.of(java.toString(), "-Dfile.encoding=UTF-8", "-Dweft.errorDialog=false"));
        if (report) command.add("-Dweft.startupReport=true");
        if (!roots.isEmpty()) {
            command.add("-Dweft.dev.mods=" + String.join(File.pathSeparator, roots.stream().map(Path::toString).toList()));
        }
        command.addAll(List.of("-cp", classpath, mainClass));
        command.addAll(List.of(args));
        Path log = temp.resolve("game.log");
        var process = new ProcessBuilder(command).directory(temp.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), () -> "Minecraft fixture did not exit (log: " + log + ")");
            return new Result(process.exitValue(), Files.readString(log));
        } finally {
            process.destroyForcibly();
        }
    }

    private static void putClass(JarOutputStream jar, String className) throws IOException {
        String path = className.replace('.', '/') + ".class";
        try (var in = MixinLaunchTest.class.getResourceAsStream("/" + path)) {
            assertNotNull(in, path);
            put(jar, path, in.readAllBytes());
        }
    }

    private static void put(JarOutputStream jar, String name, byte[] bytes) throws IOException {
        jar.putNextEntry(new JarEntry(name));
        jar.write(bytes);
        jar.closeEntry();
    }

    private record Result(int exitCode, String output) {
        List<String> events() {
            return output.lines().filter(line -> line.startsWith("fixture: ") || line.startsWith("[ExampleMod] ")).toList();
        }
    }
}
