"""Check Fabric API and Lithium on an isolated 26.1.2 Weft dedicated server."""

import argparse
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import time
from zipfile import BadZipFile, ZipFile

from smoke_support import SMOKE_USER, artifact, quote


VERSION = "26.1.2"
TOOLS = Path(__file__).resolve().parent
READY = "Done ("
SERVER_MARKERS = (
    "fabric fixture: preLaunch contracts OK",
    "fabric fixture: main class",
    "fabric fixture: server method",
    "Calling main entrypoint fabric-networking-api-v1 ->",
    "Calling main entrypoint lithium ->",
)


def game_jars(cache):
    # Shuttle verifies the bundle and extracts these exact entries in runServer --prepare-only.
    version_dir = cache / "versions" / VERSION
    paths = []
    with ZipFile(version_dir / f"{VERSION}-server-bundle.jar") as bundle:
        for folder in ("versions", "libraries"):
            base = (version_dir / "server" / folder).resolve()
            entries = bundle.read(f"META-INF/{folder}.list").decode().splitlines()
            for line in filter(str.strip, entries):
                _, identity, relative = line.split("\t")
                if folder == "versions" and identity != VERSION:
                    continue
                path = (base / relative).resolve()
                if not path.is_relative_to(base) or path.suffix != ".jar":
                    raise ValueError(f"invalid server bundle entry: {relative}")
                if not path.is_file():
                    raise FileNotFoundError(path)
                paths.append(path)
            if folder == "versions" and len(paths) != 1:
                raise ValueError(f"expected one inner server JAR for {VERSION}")
    return paths


def ready(process, log, timeout):
    deadline = time.monotonic() + timeout
    while process.poll() is None and time.monotonic() < deadline:
        if READY in log.read_text(encoding="utf-8", errors="replace"):
            return True
        time.sleep(0.25)
    return False


def stop(process, init_only):
    if process.poll() is None and not init_only:
        try:
            process.stdin.write(b"stop\n")
            process.stdin.flush()
            process.wait(timeout=25)
        except (BrokenPipeError, subprocess.TimeoutExpired):
            pass
    if process.poll() is None:
        process.kill()
        process.wait()


def run(options, directory, java, cache, mods, classpath):
    # Never bind the unauthenticated test server to a non-loopback interface.
    port = 25565
    if not options.init_only:
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
    with (directory / "server.properties").open("x", encoding="ascii") as settings:
        settings.write(f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\nenforce-secure-profile=false\n"
                       "enable-query=false\nenable-rcon=false\nmanagement-server-enabled=false\n"
                       "level-name=SmokeWorld\nview-distance=3\nsimulation-distance=3\n")
    args = ["-Xmx2G", "-Dweft.errorDialog=false", "--enable-native-access=ALL-UNNAMED",
            "--sun-misc-unsafe-memory-access=allow", "-cp", os.pathsep.join(map(str, classpath)),
            "dev.weft.loader.launch.WeftServer", "nogui"]
    if options.init_only:
        args.append("--initSettings")
    argfile = directory / "server.args"
    argfile.write_text("\n".join(map(quote, args)), encoding="utf-8")
    log = directory / "server.log"
    with log.open("wb") as out, subprocess.Popen([java, f"@{argfile}"], cwd=directory,
                                                  stdin=subprocess.PIPE, stdout=out, stderr=subprocess.STDOUT) as process:
        try:
            if options.init_only:
                process.wait(timeout=options.timeout)
            elif not ready(process, log, options.timeout):
                raise RuntimeError(f"server did not reach {READY!r} (exit={process.poll()}); {log}")
            elif options.join:
                command = [sys.executable, TOOLS / "smoke-client.py", directory / "client", "--java", java,
                           "--cache", cache, "--server-port", str(port), "--server-log", log,
                           "--timeout", str(options.timeout), "--expect", "fabric fixture: client field"]
                for mod in mods[1:]:  # smoke-client already installs the Weft example
                    command.extend(["--mod", mod])
                if subprocess.run(command, check=False).returncode:
                    raise RuntimeError(f"client did not join and exit cleanly; {log}")
        finally:
            stop(process, options.init_only)

    contents = log.read_text(encoding="utf-8", errors="replace")
    markers = [*SERVER_MARKERS, "Initialized '" if options.init_only else READY]
    if options.join:
        markers.append(f"{SMOKE_USER} joined the game")
    if not options.init_only:
        markers.append("Stopping server")
    missing = [marker for marker in markers if marker not in contents]
    if process.returncode or missing or "fabric fixture: client field" in contents or any((directory / "crash-reports").glob("*.txt")):
        raise RuntimeError(f"server smoke failed (exit={process.returncode}, missing markers={missing!r}); {log}")
    milestone = "initSettings (no world or listener)" if options.init_only else "dedicated world and clean shutdown"
    if options.join:
        milestone = "loopback player join and clean shutdown of both JVMs"
    print(f"PASS: {milestone}; {log}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run_dir", type=Path, help="new directory for --init-only; otherwise contains only your accepted eula.txt")
    parser.add_argument("--java", type=Path, required=True, help="Java 25 executable")
    parser.add_argument("--cache", type=Path, default=Path.home() / ".gradle/caches/weft-shuttle")
    parser.add_argument("--artifacts", type=Path, help="pinned Fabric JAR cache (default: run_dir/artifacts)")
    parser.add_argument("--offline", action="store_true", help="only use already downloaded JARs")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--init-only", action="store_true", help="initialize settings without starting a world or opening a port")
    mode.add_argument("--join", action="store_true", help="also launch a Windows x64 client and verify a real join")
    parser.add_argument("--timeout", type=int, default=120, help="seconds per startup/join milestone")
    options = parser.parse_args()
    if options.join and os.name != "nt":
        parser.error("--join uses the Windows x64 client smoke driver")
    if options.timeout <= 0:
        parser.error("--timeout must be positive")

    directory = options.run_dir.resolve()
    if options.init_only:
        if directory.exists():
            parser.error("--init-only needs a new run directory")
    else:
        eula = directory / "eula.txt"
        properties = []
        if eula.is_file() and not eula.is_symlink():
            properties = [line for line in eula.read_text(encoding="utf-8").splitlines()
                          if line.strip() and not line.lstrip().startswith(("#", "!"))]
        if properties != ["eula=true"]:
            parser.error(f"if you accept https://aka.ms/MinecraftEULA, create {eula} with eula=true yourself")
        if {entry.name for entry in directory.iterdir()} != {eula.name}:
            parser.error("use a fresh run directory with only your accepted eula.txt")

    root = TOOLS.parent
    try:
        java = options.java.resolve(strict=True)
        cache = options.cache.resolve(strict=True)
        minecraft = game_jars(cache)
        runtime = sorted((root / "weft-loader/build/server-runtime").glob("*.jar"))
        example, = (root / "example-mod/build/libs").glob("example-mod-*.jar")
        fixture, = (root / "weft-loader/build/fixtures").glob("weft-loader-*-fabric-fixture.jar")
    except (OSError, ValueError, KeyError, BadZipFile) as error:
        parser.error(f"prepare the server cache and build the fixture and example first: {error}")
    if not runtime:
        parser.error("run :weft-loader:stageServerRuntime first")

    try:
        if options.init_only:
            directory.mkdir(parents=True, exist_ok=False)
        artifacts = options.artifacts or directory / "artifacts"
        artifacts.mkdir(parents=True, exist_ok=True)
        pins = json.loads((TOOLS / "fabric-matrix-26.1.2.json").read_text(encoding="utf-8"))
        lithium = next(pin for pin in pins["mods"] if pin["slug"] == "lithium")
        mods = [example, fixture, artifact(artifacts, pins["api"], options.offline), artifact(artifacts, lithium, options.offline)]
        mod_dir = directory / "mods"
        mod_dir.mkdir()
        for mod in mods:
            shutil.copyfile(mod, mod_dir / mod.name)
    except (OSError, ValueError) as error:
        parser.error(f"could not prepare smoke run: {error}")
    try:
        run(options, directory, java, cache, mods, [*runtime, *minecraft])
    except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
        print(f"FAILED: {error}; see {directory / 'server.log'}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
