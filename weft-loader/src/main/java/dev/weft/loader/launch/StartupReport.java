package dev.weft.loader.launch;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.weft.loader.WeftLog;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** Internal startup diagnostics shared by Weft and Fabric entrypoint dispatch. */
public final class StartupReport {
    static final StartupReport DISABLED = new StartupReport(null, null);
    private static final int SLOW_MILLIS = 250;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Report report;
    private Path file;

    private StartupReport(Path file, Report report) {
        this.file = file;
        this.report = report;
    }

    static StartupReport open(Path gameDir, LaunchSide side, String weftVersion, String minecraftVersion) {
        if (!Boolean.getBoolean("weft.startupReport")) return DISABLED;
        Path file = gameDir.resolve("logs").resolve("weft-startup.json");
        var startup = new StartupReport(file, new Report(1, side.id(), weftVersion, minecraftVersion,
                Runtime.version().toString(), Instant.now().toString(), new ArrayList<>()));
        startup.save(); // Replace the old run even if discovery fails before we reach an entrypoint.
        if (startup.file != null) WeftLog.info("Writing startup report to " + file);
        return startup;
    }

    Phase phase(String name) {
        return new Phase(name);
    }

    private synchronized void append(PhaseResult phase) {
        if (file == null) return;
        report.phases().add(phase);
        save();
    }

    private void save() {
        try {
            Path pending = Files.createTempFile(file.getParent(), "weft-startup-", ".tmp");
            try {
                Files.writeString(pending, GSON.toJson(report) + "\n");
                try {
                    Files.move(pending, file, ATOMIC_MOVE, REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(pending, file, REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(pending);
            }
        } catch (IOException | RuntimeException e) {
            WeftLog.warn("Could not save startup report to " + file + ": " + e);
            file = null; // Diagnostics must not block startup, or obscure an initializer's failure.
        }
    }

    /** One lifecycle dispatch. A failed attempt counts; a legacy initializer skipped on this side does not. */
    public final class Phase implements AutoCloseable {
        private final String name;
        private final long started = System.nanoTime();
        private final HashMap<String, ModTime> byMod = new HashMap<>();

        private Phase(String name) {
            this.name = name;
        }

        public void record(String id, long attemptStarted, boolean succeeded) {
            long nanos = System.nanoTime() - attemptStarted;
            var time = byMod.computeIfAbsent(id, ignored -> new ModTime(id));
            time.nanos += nanos;
            time.entrypoints++;
            if (!succeeded) time.failedEntrypoints++;
        }

        @Override
        public void close() {
            long nanos = System.nanoTime() - started;
            var mods = byMod.values().stream()
                    .sorted(Comparator.comparingLong((ModTime time) -> time.nanos).reversed().thenComparing(time -> time.id))
                    .map(time -> new ModResult(time.id, millis(time.nanos), time.entrypoints, time.failedEntrypoints))
                    .toList();
            var slow = mods.stream().filter(mod -> mod.durationMillis() >= SLOW_MILLIS)
                    .map(mod -> mod.id() + " " + (long) mod.durationMillis() + " ms").toList();
            int failures = mods.stream().mapToInt(ModResult::failedEntrypoints).sum();
            WeftLog.info("Initialized " + mods.size() + " mod(s) for " + name + " in " + nanos / 1_000_000 + " ms"
                    + (slow.isEmpty() ? "" : "; slowest: " + String.join(", ", slow))
                    + (failures == 0 ? "" : "; failed entrypoints: " + failures));
            append(new PhaseResult(name, millis(nanos), mods));
        }
    }

    private static double millis(long nanos) {
        return nanos / 1_000 / 1_000.0; // Keep microsecond resolution without very long fractions.
    }

    private static final class ModTime {
        final String id;
        long nanos;
        int entrypoints;
        int failedEntrypoints;

        ModTime(String id) {
            this.id = id;
        }
    }

    private record ModResult(String id, double durationMillis, int entrypoints, int failedEntrypoints) {}
    private record PhaseResult(String phase, double durationMillis, List<ModResult> mods) {}
    private record Report(int schemaVersion, String side, String weftVersion, String minecraftVersion,
                          String javaVersion, String startedAt, List<PhaseResult> phases) {}
}
