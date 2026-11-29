#!/usr/bin/env python3
"""Verify the four-player combat author scenarios against one candidate WAR."""
import argparse
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from zipfile import BadZipFile, ZipFile


def verify(war: Path) -> int:
    directory = Path(__file__).resolve().parent
    scenario = directory / "four-player-combat.json"
    bundles = json.loads(scenario.read_text(encoding="utf-8"))["bundles"]
    with TemporaryDirectory(prefix="dnd-four-player-rules-") as output:
        subprocess.run([sys.executable, "-B", str(directory.parent / "build-bundles.py"), "--output-dir", output,
                        *bundles], check=True)
        with ZipFile(war) as archive:
            for bundle in bundles:
                filename = f"{bundle}.zip"
                entry = f"WEB-INF/classes/storage/rules/{filename}"
                if archive.read(entry) != (Path(output) / filename).read_bytes():
                    raise ValueError(f"{entry} differs from the original ZIP rebuilt from its author source")
    print(f"Verified {len(bundles)} original rule ZIPs against {war}", flush=True)

    runner = directory.parents[2] / "tools/rule-packages/verify-module-scenario.py"
    return subprocess.run([sys.executable, "-B", str(runner), "--war", str(war), str(scenario)]).returncode


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--war", required=True, type=Path, help="candidate application WAR")
    args = parser.parse_args()
    try:
        return verify(args.war.resolve())
    except (BadZipFile, KeyError, OSError, ValueError, subprocess.CalledProcessError) as failure:
        parser.exit(1, f"Four-player rule scenario could not run: {failure}\n")


if __name__ == "__main__":
    raise SystemExit(main())
