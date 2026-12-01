"""Renders README.md from README.md.j2 using only benchmarks/results/*.json and test reports.

Any number that has no artifact behind it renders as "not measured" instead of being filled in.
"""

from __future__ import annotations

import json
from pathlib import Path

from jinja2 import Environment, FileSystemLoader, StrictUndefined

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "benchmarks" / "results"


def load(p: Path):
    return json.loads(p.read_text()) if p.exists() else None


def first(*names):
    for n in names:
        v = load(RES / n)
        if v is not None:
            return v
    return None


def jmh_table(jmh):
    if not jmh:
        return []

    def find(bench, **params):
        for r in jmh:
            if r["benchmark"].endswith(bench) and all(r.get("params", {}).get(k) == v for k, v in params.items()):
                return r["primaryMetric"]
        return None

    rows = [
        ("Scan sum/min/max, 2M rows", "scalar", "Vector API", find("ScanBench.sumCount", simd="false"), find("ScanBench.sumCount", simd="true")),
        ("Filter + count, 2M rows", "scalar", "Vector API", find("ScanBench.filterCount", simd="false"), find("ScanBench.filterCount", simd="true")),
        ("GROUP BY symbol, 2M rows", "scalar", "Vector API", find("ScanBench.groupBySymbol", simd="false"), find("ScanBench.groupBySymbol", simd="true")),
        ("SAMPLE BY 1m OHLC, 2M rows", "scalar", "Vector API", find("ScanBench.ohlc1m", simd="false"), find("ScanBench.ohlc1m", simd="true")),
        ("Compound filter", "interpreted", "ASM JIT", find("PlannerBench.jitFilter", feature="off"), find("PlannerBench.jitFilter", feature="on")),
        ("Single-symbol query", "full scan", "symbol index", find("PlannerBench.symbolIndex", feature="off"), find("PlannerBench.symbolIndex", feature="on")),
        ("ASOF JOIN + agg", "keyed", "merge", find("AsofBench.asofJoinAgg", algorithm="keyed"), find("AsofBench.asofJoinAgg", algorithm="merge")),
        ("Radix sort 1M keys", "Java", "C++ (FFM)", find("KernelBench.radixSortJava1M"), find("KernelBench.radixSortNative1M")),
        ("BLAKE3 1 MiB", "Java", "C++ (FFM)", find("KernelBench.blake3Java1M"), find("KernelBench.blake3Native1M")),
    ]
    def sig(v):
        return f"{v:,.0f}" if v >= 100 else f"{v:.3g}"

    out = []
    for name, bl, ol, b, o in rows:
        if not (b and o):
            continue
        out.append({"name": name, "baseline_label": bl, "opt_label": ol,
                    "baseline": f"{sig(b['score'])} ± {sig(b['scoreError'])} {b['scoreUnit']}",
                    "opt": f"{sig(o['score'])} ± {sig(o['scoreError'])} {o['scoreUnit']}",
                    "speedup": f"{b['score'] / o['score']:.2f}x"})
    return out


def coverage():
    out = {}
    csv = ROOT / "engine" / "target" / "site" / "jacoco" / "jacoco.csv"
    if csv.exists():
        missed = covered = 0
        for line in csv.read_text().splitlines()[1:]:
            f = line.split(",")
            missed, covered = missed + int(f[7]), covered + int(f[8])
        out["java"] = round(100 * covered / (missed + covered), 1)
    py = load(RES / "coverage_python.json")
    if py:
        out["python"] = round(py["totals"]["percent_covered"], 1)
    return out


def ratios(e2e):
    """ChronoVault time relative to DuckDB and SQLite per query, from the e2e result file."""
    if not e2e:
        return None
    r = e2e["results"]
    qs = [k for k in r["chronovault"] if k.startswith("q")]
    vs_duck = [r["chronovault"][q]["median_ms"] / r["duckdb"][q]["median_ms"] for q in qs]
    vs_sqlite = [r["sqlite"][q]["median_ms"] / r["chronovault"][q]["median_ms"] for q in qs]
    return {"duck_lo": min(vs_duck), "duck_hi": max(vs_duck), "sqlite_lo": min(vs_sqlite), "sqlite_hi": max(vs_sqlite)}


def main() -> None:
    e2e = first("e2e_full.json", "e2e_small.json", "e2e_tiny.json")
    quality = first("quality_eval_full.json", "quality_eval_small.json", "quality_eval_tiny.json")
    diff = load(ROOT / "engine" / "target" / "differential-report.json") or load(RES / "differential.json")
    ctx = {
        "machine": load(RES / "machine.json") or {},
        "jmh": jmh_table(load(RES / "jmh.json")),
        "e2e": e2e,
        "quality": quality,
        "backtest": load(RES / "backtest_demo.json"),
        "diff": diff,
        "figures": sorted(p.name for p in (ROOT / "docs" / "figures").glob("*.png")),
        "coverage": coverage(),
        "ratios": ratios(e2e),
        "shots": [p.name for p in sorted((ROOT / "output" / "dashboard" / "light").glob("*.png"))],
        "tour": (ROOT / "output" / "dashboard" / "tour.gif").exists(),
        "session": (ROOT / "output" / "session" / "sql_session_bitemporal.png").exists(),
    }
    env = Environment(loader=FileSystemLoader(ROOT), undefined=StrictUndefined, trim_blocks=True, lstrip_blocks=True,
                      keep_trailing_newline=True)
    env.filters["n"] = lambda v: f"{v:,}"
    env.filters["title"] = lambda name: Path(name).stem[3:].replace("-", " ").capitalize()
    env.filters["shield"] = lambda v: str(v).replace("-", "--").replace("_", "__").replace(" ", "%20").replace("/", "%2F")
    (ROOT / "README.md").write_text(env.get_template("README.md.j2").render(**ctx))
    print("rendered README.md (e2e=%s quality=%s jmh=%d rows diff=%s)" % (
        e2e and e2e["profile"], quality and quality["dataset"]["profile"], len(ctx["jmh"]), bool(diff)))


if __name__ == "__main__":
    main()
