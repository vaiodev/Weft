"""Start a cached 26.1.2 client in a new directory and check the title, a world or a local server (Windows)."""

import argparse
import ctypes
from ctypes import wintypes
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import uuid

from smoke_support import SMOKE_USER, quote


def close_window(pid):
    user32 = ctypes.WinDLL("user32", use_last_error=True)
    callback = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    user32.IsWindowVisible.argtypes = [wintypes.HWND]
    user32.PostMessageW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
    user32.EnumWindows.argtypes = [callback, wintypes.LPARAM]

    @callback
    def close(hwnd, _):
        owner = wintypes.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(owner))
        if owner.value == pid and user32.IsWindowVisible(hwnd):
            user32.PostMessageW(hwnd, 0x0010, 0, 0)  # WM_CLOSE, only to this test's JVM
        return True

    user32.EnumWindows(close, 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("game_dir", type=Path, help="must not already exist")
    parser.add_argument("--java", type=Path, required=True, help="JDK 25 java.exe")
    parser.add_argument("--cache", type=Path, default=Path.home() / ".gradle/caches/weft-shuttle")
    parser.add_argument("--mod", action="append", type=Path, default=[], help="an unchanged mod JAR to copy")
    target = parser.add_mutually_exclusive_group()
    target.add_argument("--world", type=Path, help="copy this existing 26.1.2 save and join it instead of testing title")
    target.add_argument("--server-port", type=int, help="join a dedicated server on 127.0.0.1")
    parser.add_argument("--server-log", type=Path, help="verify the join using this dedicated server's log")
    parser.add_argument("--expect", action="append", default=[], help="require an additional literal client.log marker (repeatable)")
    parser.add_argument("--timeout", type=int, default=100, help="seconds to reach the requested milestone")
    options = parser.parse_args()
    if os.name != "nt":
        parser.error("this smoke driver expects a Windows x64 desktop")
    if options.world and not (options.world / "level.dat").is_file():
        parser.error("--world must be a saved world directory with level.dat")
    if (options.server_port is None) != (options.server_log is None):
        parser.error("--server-port and --server-log must be used together")
    if options.server_port is not None and (not 1 <= options.server_port <= 65535 or not options.server_log.is_file()):
        parser.error("server join requires a valid port and an existing server log")
    join_marker = f"{SMOKE_USER} joined the game"
    if options.server_log and join_marker in options.server_log.read_text(encoding="utf-8", errors="replace"):
        parser.error("server log already contains the join marker; start a fresh server smoke run")
    root = Path(__file__).resolve().parent.parent
    version = "26.1.2"
    cache = options.cache.resolve(strict=True)
    game_dir = options.game_dir.resolve()
    java = options.java.resolve(strict=True)
    version_json = cache / f"versions/{version}/{version}.json"
    metadata = json.loads(version_json.read_text(encoding="utf-8"))
    loader = sorted((root / "weft-loader/build/server-runtime").glob("*.jar"))
    if not loader:
        parser.error("run :weft-loader:stageServerRuntime first")
    example = next((root / "example-mod/build/libs").glob("example-mod-*.jar"))
    classpath = [*loader, cache / f"maven/dev/weft/minecraft/client/{version}/client-{version}.jar"]
    for library in metadata["libraries"]:
        rules = library.get("rules")
        if rules:
            allow = False
            for rule in rules:
                if rule.get("os", {}).get("name") == "windows" and "-arm64" not in library["name"] and "-x86" not in library["name"]:
                    allow = rule["action"] == "allow"
            if not allow:
                continue
        classpath.append(cache / "libraries" / library["downloads"]["artifact"]["path"])
    for path in classpath:
        if not path.is_file():
            parser.error(f"missing cached JAR {path}; prepare the Shuttle client first")
    log = metadata["logging"]["client"]
    log_config = cache / "log_configs" / log["file"]["id"]
    mods = game_dir / "mods"
    game_dir.mkdir(parents=True, exist_ok=False)
    mods.mkdir()
    shutil.copyfile(example, mods / example.name)
    for mod in options.mod:
        target = mods / mod.name
        if target.exists():
            parser.error(f"duplicate mod filename {mod.name}")
        shutil.copyfile(mod, target)
        print(f"{mod.name}  {hashlib.sha256(target.read_bytes()).hexdigest()}", flush=True)
    (game_dir / "options.txt").write_text("onboardAccessibility:false\nrenderDistance:6\nsimulationDistance:5\nmaxFps:45\n", encoding="utf-8")
    username = SMOKE_USER
    player_id = uuid.UUID(bytes=hashlib.md5(f"OfflinePlayer:{username}".encode()).digest(), version=3)
    args = ["-Xmx2G", "-Dweft.errorDialog=false", "--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow",
            log["argument"].replace("${path}", str(log_config)), "-cp", os.pathsep.join(map(str, classpath)),
            "dev.weft.loader.launch.WeftClient", "--gameDir", game_dir, "--assetsDir", cache / "assets",
            "--assetIndex", metadata["assetIndex"]["id"], "--version", version, "--username", username,
            "--accessToken", "0", "--uuid", player_id, "--versionType", "Weft", "--width", "854", "--height", "480"]
    if options.world:
        shutil.copytree(options.world, game_dir / "saves/SmokeWorld", ignore=shutil.ignore_patterns("session.lock"))
        args.extend(["--quickPlayPath", "quickplay/smoke.json", "--quickPlaySingleplayer", "SmokeWorld"])
    elif options.server_port is not None:
        args.extend(["--quickPlayPath", "quickplay/smoke.json", "--quickPlayMultiplayer", f"127.0.0.1:{options.server_port}"])
    argfile = game_dir / "client.args"
    argfile.write_text("\n".join(map(quote, args)), encoding="utf-8")
    output = game_dir / "client.log"
    evidence = options.server_log or output
    marker = join_marker if options.world or options.server_log else "[ExampleMod] Mixin aktiv!"

    def missing_markers():
        log_contents = output.read_text(encoding="utf-8", errors="replace")
        join_log = log_contents if evidence == output else evidence.read_text(encoding="utf-8", errors="replace")
        missing = [text for text in options.expect if text not in log_contents]
        if marker not in join_log:
            missing.append(marker)
        return missing

    with output.open("wb") as out:
        with subprocess.Popen([java, "@" + str(argfile)], cwd=game_dir, stdout=out, stderr=subprocess.STDOUT) as process:
            deadline = time.monotonic() + options.timeout
            reached = False
            try:
                while process.poll() is None and time.monotonic() < deadline:
                    if not missing_markers():
                        reached = True
                        time.sleep(3)
                        break
                    time.sleep(0.25)
                if process.poll() is None:
                    close_window(process.pid)
                    process.wait(timeout=25)
            finally:
                if process.poll() is None:
                    process.kill()
    crashes = list((game_dir / "crash-reports").glob("*.txt"))
    if not reached or process.returncode != 0 or crashes:
        print(f"FAILED: missing markers {missing_markers()!r}; exit={process.returncode}; {output}")
        return 1
    print(f"PASS: {marker!r}; clean shutdown; {output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
