package dev.weft.loader.launch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

class WeftCheckTest {
    @TempDir Path temp;
    private Path distribution;
    private Path scratch;

    @BeforeEach
    void unpackStandaloneDistribution() throws IOException {
        Path archive = Path.of(System.getProperty("weft.test.checkDistribution"));
        distribution = Files.createDirectory(temp.resolve("standalone checker"));
        scratch = Files.createDirectory(temp.resolve("tmp"));
        try (var zip = new ZipFile(archive.toFile())) {
            for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                var entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                Path file = distribution.resolve(name.substring(name.indexOf('/') + 1)).normalize();
                assertTrue(file.startsWith(distribution), name);
                Files.createDirectories(file.getParent());
                try (var contents = zip.getInputStream(entry)) {
                    Files.copy(contents, file);
                }
            }
        }
        assertTrue(Files.isRegularFile(distribution.resolve("bin/weft-check")));
        assertTrue(Files.isRegularFile(distribution.resolve("bin/weft-check.bat")));
        assertTrue(Files.isRegularFile(distribution.resolve("LICENSE")));
        assertTrue(Files.isRegularFile(distribution.resolve("THIRD-PARTY-NOTICES.txt")));
    }

    @Test
    void resolvesPackagedFabricAndWeftModsOnBothSidesWithoutTouchingTheProfile() throws Exception {
        Path profile = Files.createDirectory(temp.resolve("profile with spaces"));
        Path mods = Files.createDirectory(profile.resolve("mods"));
        Path example = Path.of(System.getProperty("weft.test.exampleJar"));
        Files.copy(example, mods.resolve(example.getFileName()));
        Files.copy(Path.of(System.getProperty("weft.test.fabricFixtureJar")), mods.resolve("fabric-fixture.jar"));
        Path cache = Files.createDirectories(profile.resolve(".weft/nested"));
        Path old = Files.writeString(cache.resolve("old.jar"), "cache from a real launch");
        Files.setLastModifiedTime(old, FileTime.from(Instant.now().minus(31, ChronoUnit.DAYS)));
        FileTime originalTime = Files.getLastModifiedTime(old);
        Path log = Files.writeString(Files.createDirectory(profile.resolve("logs")).resolve("weft.log"), "prior log");

        var result = check("--side", "both", mods.toString());
        String output = result.output();
        assertEquals(0, result.exitCode(), output);
        assertTrue(output.contains("PASS [client]"), output);
        assertTrue(output.contains("PASS [server]"), output);
        assertTrue(output.contains("Found mod examplemod"), output);
        assertTrue(output.contains("Found mod fabric_fixture"), output);
        assertTrue(output.contains("Found mod mixinextras"), output);
        assertFalse(output.contains("Calling preLaunch entrypoint"), output);
        assertFalse(output.contains("[ExampleMod] Hello from Weft!"), output);
        assertEquals("prior log", Files.readString(log));
        assertEquals(originalTime, Files.getLastModifiedTime(old));
        assertEquals(List.of("old.jar"), entries(cache));
        assertEquals(List.of(".weft", "logs", "mods"), entries(profile));
    }

    @Test
    void reportsWrongSideAndMissingDependenciesThenChecksTheOtherSide() throws Exception {
        Path mods = Files.createDirectory(temp.resolve("mods"));
        mod(mods.resolve("client-hud.jar"), "client_hud", "client", """
                "depends":{"server_lib":"*","fabric-api":"*"},"mixins":[]
                """);
        jar(mods.resolve("server-lib.jar"), "fabric.mod.json", """
                {"schemaVersion":1,"id":"server_lib","version":"1.0.0","environment":"server"}
                """);

        var result = check(mods.toString(), "--side", "both");
        String output = result.output();
        assertEquals(1, result.exitCode(), output);
        assertTrue(output.contains("FAIL [client]"), output);
        assertTrue(output.contains("2 mod dependency problems"), output);
        assertTrue(output.contains("server-lib.jar is server-only"), output);
        assertTrue(output.contains("install Fabric API for Minecraft"), output);
        assertTrue(output.contains("PASS [server]"), output);
        assertFalse(Files.exists(temp.resolve(".weft")));
    }

    @Test
    void reportsUnreadableJarsAndDuplicateIdsTogether() throws Exception {
        Path mods = Files.createDirectory(temp.resolve("mods"));
        Files.writeString(mods.resolve("damaged.jar"), "this is not a JAR");
        String fields = "\"depends\":{},\"mixins\":[]";
        mod(mods.resolve("one.jar"), "dupe", "*", fields);
        mod(mods.resolve("two.jar"), "dupe", "*", fields);

        var result = check(mods.toString());
        assertEquals(1, result.exitCode(), result.output());
        assertTrue(result.output().contains("2 mod file problems"), result.output());
        assertTrue(result.output().contains("damaged.jar: cannot read mod JAR"), result.output());
        assertTrue(result.output().contains("two.jar: duplicate mod id 'dupe'"), result.output());
        assertTrue(result.output().contains("FAIL [client]"), result.output());
        assertFalse(result.output().contains("Checking server"), result.output());
    }

    @Test
    void reportsMissingAccessWidenerAndMixinConfigWithoutStartingMixin() throws Exception {
        Path mods = Files.createDirectory(temp.resolve("mods"));
        mod(mods.resolve("broken.jar"), "broken", "server", """
                "depends":{},"accessWidener":"broken.accesswidener","mixins":["broken.mixins.json"]
                """);

        var result = check("--side", "server", mods.toString());
        assertEquals(1, result.exitCode(), result.output());
        assertTrue(result.output().contains("FAIL [server]"), result.output());
        assertTrue(result.output().contains("access widener 'broken.accesswidener' does not exist"), result.output());
        assertTrue(result.output().contains("Mixin config 'broken.mixins.json': expected a configuration file in this mod JAR"), result.output());
        assertFalse(result.output().contains("Checking client"), result.output());
    }

    @Test
    void explainsUsageAndDoesNotCreateAMissingDirectory() throws Exception {
        var help = check("--help");
        assertEquals(0, help.exitCode(), help.output());
        assertTrue(help.output().startsWith("Usage: weft-check"), help.output());
        Path missing = temp.resolve("missing");
        var invalid = check(missing.toString());
        assertEquals(2, invalid.exitCode(), invalid.output());
        assertTrue(invalid.output().contains("Pass an existing mods directory"), invalid.output());
        assertFalse(Files.exists(missing));
    }

    private static void mod(Path file, String id, String side, String fields) throws IOException {
        jar(file, "weft.mod.json", """
                {"schemaVersion":1,"id":"%s","version":"1.0.0","name":"Fixture","environment":"%s",
                 "entrypoints":{"main":[],"client":[],"server":[]},%s}
                """.formatted(id, side, fields));
    }

    private static void jar(Path file, String manifest, String contents) throws IOException {
        try (var out = new JarOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new JarEntry(manifest));
            out.write(contents.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
    }

    private Result check(String... args) throws Exception {
        String java = ProcessHandle.current().info().command().orElseThrow();
        // Use only the distribution's libraries: no Minecraft, test classes or other Gradle dependencies.
        var command = new ArrayList<>(List.of(java, "-Dfile.encoding=UTF-8", "-Djava.io.tmpdir=" + scratch,
                "-Dweft.dev.mods=ignored", "-Dweft.dev.jars=ignored", "-cp", distribution.resolve("lib") + File.separator + "*",
                WeftCheck.class.getName()));
        command.addAll(List.of(args));
        Path log = temp.resolve("check.log");
        var process = new ProcessBuilder(command).directory(temp.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), () -> "weft-check did not exit (log: " + log + ")");
            assertTrue(entries(scratch).isEmpty(), "Temporary nested JARs were not cleaned up");
            return new Result(process.exitValue(), Files.readString(log));
        } finally {
            process.destroyForcibly();
        }
    }

    private static List<String> entries(Path directory) throws IOException {
        try (var children = Files.list(directory)) {
            return children.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    private record Result(int exitCode, String output) {}
}
