"""Copies real result artifacts into dashboard/public/data/ (the dashboard is static; it renders only these files)."""

from __future__ import annotations

import json
import shutil
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "benchmarks" / "results"
DST = ROOT / "dashboard" / "public" / "data"


def main() -> None:
    DST.mkdir(parents=True, exist_ok=True)
    files = sorted(p.name for p in RES.glob("*.json"))
    for name in files:
        shutil.copy2(RES / name, DST / name)
    diff = ROOT / "engine" / "target" / "differential-report.json"
    if diff.exists():
        shutil.copy2(diff, DST / "differential.json")
        files.append("differential.json")
    index = {"generated_at": datetime.now(timezone.utc).isoformat(timespec="seconds"), "files": files,
             "note": "Every number shown on the dashboard is read from these files, produced by real runs. Data is SYNTHETIC unless stated."}
    (DST / "index.json").write_text(json.dumps(index, indent=1))
    print(f"exported {len(files)} files to {DST.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
