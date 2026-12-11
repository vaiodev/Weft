"""Run pinned upstream Fabric mods individually with Fabric API (Windows x64)."""

import argparse
import json
from pathlib import Path
import subprocess
import sys

from smoke_support import artifact


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run_dir", type=Path, help="new directory for isolated games and results.json")
    parser.add_argument("--java", type=Path, required=True)
    parser.add_argument("--world", type=Path, required=True, help="a 26.1.2 save; copied for every world run")
    parser.add_argument("--artifacts", type=Path, help="JAR cache (default: run_dir/artifacts)")
    parser.add_argument("--offline", action="store_true", help="only use already downloaded JARs")
    parser.add_argument("--only", action="append", help="select a mod by slug; may be repeated")
    parser.add_argument("--timeout", type=int, default=100, help="seconds per milestone")
    args = parser.parse_args()
    if not (args.world / "level.dat").is_file():
        parser.error("--world must be a saved world directory with level.dat")
    tools = Path(__file__).resolve().parent
    pins = json.loads((tools / "fabric-matrix-26.1.2.json").read_text(encoding="utf-8"))
    available = {pin["slug"]: pin for pin in pins["mods"]}
    if unknown := set(args.only or []) - available.keys():
        parser.error(f"unknown mod(s): {', '.join(sorted(unknown))}")
    root = args.run_dir.resolve()
    root.mkdir(parents=True, exist_ok=False)
    cache = args.artifacts or root / "artifacts"
    cache.mkdir(parents=True, exist_ok=True)
    api = artifact(cache, pins["api"], args.offline)
    mods = {slug: artifact(cache, available[slug], args.offline) for slug in dict.fromkeys(args.only or available)}
    results = {"api": pins["api"]["sha256"], "mods": {}}
    report = root / "results.json"
    for slug, mod in mods.items():
        result = {"sha256": available[slug]["sha256"]}
        results["mods"][slug] = result
        for mode in ("title", "world"):
            directory = root / f"{slug}-{mode}"
            command = [sys.executable, tools / "smoke-client.py", directory, "--java", args.java,
                       "--mod", api, "--mod", mod, "--timeout", str(args.timeout)]
            if mode == "world":
                command.extend(["--world", args.world])
            print(f"=== {slug} / {mode} ===", flush=True)
            code = subprocess.run(command, check=False).returncode
            result[mode] = {"passed": code == 0, "smokeExit": code, "log": f"{directory.name}/client.log"}
            report.write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")
    print(f"Results: {report}", flush=True)
    return int(not all(mod[mode]["passed"] for mod in results["mods"].values() for mode in ("title", "world")))


if __name__ == "__main__":
    raise SystemExit(main())
