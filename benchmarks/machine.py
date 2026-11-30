"""Prints machine/toolchain facts as JSON for benchmark provenance."""

import json
import os
import platform
import subprocess


def sh(cmd: list[str]) -> str:
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=10).stdout.strip()
    except Exception:
        return ""


def info() -> dict:
    d = {"platform": platform.platform(), "machine": platform.machine(), "python": platform.python_version(), "cpus": os.cpu_count()}
    if platform.system() == "Darwin":
        d["cpu"] = sh(["sysctl", "-n", "machdep.cpu.brand_string"])
        mem = sh(["sysctl", "-n", "hw.memsize"])
        d["memory_gb"] = round(int(mem) / 2**30, 1) if mem.isdigit() else None
        d["perf_cores"] = sh(["sysctl", "-n", "hw.perflevel0.physicalcpu"])
        d["eff_cores"] = sh(["sysctl", "-n", "hw.perflevel1.physicalcpu"])
    else:
        d["cpu"] = sh(["sh", "-c", "grep -m1 'model name' /proc/cpuinfo | cut -d: -f2"]).strip()
        mem = sh(["sh", "-c", "grep MemTotal /proc/meminfo | awk '{print $2}'"])
        d["memory_gb"] = round(int(mem) / 2**20, 1) if mem.isdigit() else None
    jv = subprocess.run(["java", "-version"], capture_output=True, text=True).stderr.splitlines()
    d["java"] = jv[0] if jv else ""
    try:
        import duckdb
        d["duckdb"] = duckdb.__version__
    except ImportError:
        pass
    try:
        import pandas
        d["pandas"] = pandas.__version__
    except ImportError:
        pass
    import sqlite3
    d["sqlite"] = sqlite3.sqlite_version
    return d


if __name__ == "__main__":
    print(json.dumps(info(), indent=2))
