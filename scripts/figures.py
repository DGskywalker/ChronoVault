"""Renders docs/figures/*.png from benchmarks/results/*.json (never from hard-coded numbers)."""

from __future__ import annotations

import json
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "benchmarks" / "results"
OUT = ROOT / "docs" / "figures"
INK, MUTED, GRID = "#1f2933", "#616e7c", "#e4e7eb"
PALETTE = {"chronovault": "#2563eb", "duckdb": "#d97706", "sqlite": "#059669", "pandas": "#7c3aed"}


def style(ax, title: str, ylabel: str = ""):
    ax.set_title(title, loc="left", fontsize=12, color=INK, pad=10, fontweight="bold")
    ax.set_ylabel(ylabel, color=MUTED)
    ax.spines[["top", "right"]].set_visible(False)
    ax.spines[["left", "bottom"]].set_color(GRID)
    ax.tick_params(colors=MUTED)
    ax.yaxis.grid(True, color=GRID, linewidth=0.8)
    ax.set_axisbelow(True)


def stamp(fig, text: str):
    fig.text(0.99, 0.01, text, ha="right", va="bottom", fontsize=7, color=MUTED)


def load(name: str):
    p = RES / name
    return json.loads(p.read_text()) if p.exists() else None


def e2e_latency(rep: dict):
    qs = ["q1_filter_agg", "q2_group_by", "q3_ohlc_1m", "q4_latest_by_symbol", "q5_asof_join", "q6_time_range"]
    labels = ["filter+agg", "group by", "OHLC 1m", "latest/symbol", "ASOF join", "time range"]
    engines = [e for e in ("chronovault", "duckdb", "sqlite", "pandas") if e in rep["results"]]
    fig, ax = plt.subplots(figsize=(10, 4.4), dpi=150)
    w = 0.8 / len(engines)
    for i, e in enumerate(engines):
        vals = [rep["results"][e].get(q, {}).get("median_ms") for q in qs]
        xs = [k + (i - (len(engines) - 1) / 2) * w for k in range(len(qs))]
        ax.bar([x for x, v in zip(xs, vals) if v], [v for v in vals if v], w * 0.92, label=e, color=PALETTE[e])
    ax.set_yscale("log")
    ax.set_xticks(range(len(qs)), labels)
    style(ax, f"Query latency, median of {rep['runs']} runs ({rep['trades']:,} trades, {rep['quotes']:,} quotes)", "milliseconds (log)")
    ax.legend(frameon=False, ncol=4, loc="upper left", fontsize=9)
    stamp(fig, f"SYNTHETIC data · {rep['machine'].get('cpu', '')} · ChronoVault timed over HTTP incl. JSON")
    fig.tight_layout()
    fig.savefig(OUT / "e2e_latency.png")
    plt.close(fig)


def jmh_speedups(jmh: list):
    def score(bench: str, **params):
        for r in jmh:
            if r["benchmark"].endswith(bench) and all(r.get("params", {}).get(k) == v for k, v in params.items()):
                return r["primaryMetric"]["score"]
        return None

    pairs = [
        ("SIMD sum/min/max", score("ScanBench.sumCount", simd="false"), score("ScanBench.sumCount", simd="true")),
        ("SIMD filter count", score("ScanBench.filterCount", simd="false"), score("ScanBench.filterCount", simd="true")),
        ("JIT filter", score("PlannerBench.jitFilter", feature="off"), score("PlannerBench.jitFilter", feature="on")),
        ("symbol index", score("PlannerBench.symbolIndex", feature="off"), score("PlannerBench.symbolIndex", feature="on")),
        ("ASOF merge vs keyed", score("AsofBench.asofJoinAgg", algorithm="keyed"), score("AsofBench.asofJoinAgg", algorithm="merge")),
        ("Vector API sum (4k)", score("KernelBench.sumScalar"), score("KernelBench.sumVector")),
        ("Vector API filter (4k)", score("KernelBench.filterScalar"), score("KernelBench.filterVector")),
        ("C++ radix sort (1M)", score("KernelBench.radixSortJava1M"), score("KernelBench.radixSortNative1M")),
        ("C++ BLAKE3 (1 MiB)", score("KernelBench.blake3Java1M"), score("KernelBench.blake3Native1M")),
    ]
    pairs = [(n, b / f) for n, b, f in pairs if b and f]
    fig, ax = plt.subplots(figsize=(9, 4.4), dpi=150)
    names = [p[0] for p in pairs][::-1]
    vals = [p[1] for p in pairs][::-1]
    ax.barh(names, vals, color=["#2563eb" if v >= 1 else "#dc2626" for v in vals])
    ax.set_xscale("log")
    ax.axvline(1, color=MUTED, linewidth=1)
    for y, v in enumerate(vals):
        ax.text(v, y, f" {v:.2f}x", va="center", fontsize=8, color=INK)
    style(ax, "Speedup of each optimisation (baseline time / optimised time, JMH)")
    ax.xaxis.grid(True, color=GRID)
    ax.yaxis.grid(False)
    stamp(fig, "JMH 1.37 · SYNTHETIC data · log scale · >1 means faster, red bars are slowdowns")
    fig.tight_layout()
    fig.savefig(OUT / "jmh_speedups.png")
    plt.close(fig)


def quality(rep: dict):
    rows = []
    for t, r in rep["results"].items():
        for rule, m in r["rules"].items():
            if m["positives"]:
                rows.append((f"{t.replace('syn_', '')}:{rule}", m["precision"] or 0, m["recall"] or 0))
    fig, ax = plt.subplots(figsize=(10, 4.4), dpi=150)
    xs = range(len(rows))
    ax.bar([x - 0.2 for x in xs], [r[1] for r in rows], 0.4, label="precision", color="#2563eb")
    ax.bar([x + 0.2 for x in xs], [r[2] for r in rows], 0.4, label="recall", color="#d97706")
    ax.set_xticks(list(xs), [r[0] for r in rows], rotation=35, ha="right", fontsize=8)
    ax.set_ylim(0, 1.08)
    style(ax, "Data-quality rules vs injected corruption (SYNTHETIC)")
    ax.legend(frameon=False, ncol=2, loc="lower left", fontsize=9)
    stamp(fig, f"profile={rep['dataset']['profile']} · {rep['dataset']['quotes']:,} quotes · {rep['dataset']['trades']:,} trades")
    fig.tight_layout()
    fig.savefig(OUT / "quality_precision_recall.png")
    plt.close(fig)


def backtest(rep: dict):
    vals = [rep["backtest_original"]["pnl"], rep["backtest_latest_after_restatement"]["pnl"], rep["backtest_as_of_original_knowledge"]["pnl"]]
    labels = ["original run", "re-run on latest\n(after restatement)", "re-run AS OF\nKNOWLEDGE K₁"]
    fig, ax = plt.subplots(figsize=(7.5, 4), dpi=150)
    ax.bar(labels, vals, color=["#2563eb", "#dc2626", "#2563eb"], width=0.55)
    for x, v in enumerate(vals):
        ax.text(x, v, f"{v:,.4f}", ha="center", va="bottom" if v >= 0 else "top", fontsize=9, color=INK)
    ax.axhline(0, color=MUTED, linewidth=0.8)
    style(ax, "Same backtest code, same day: PnL before and after the vendor restated history", "PnL (price units)")
    stamp(fig, f"SYNTHETIC · busted={rep['restatement']['busted']} restated={rep['restatement']['restated']} · bars hash identical: {rep['reproduced_exactly']}")
    fig.tight_layout()
    fig.savefig(OUT / "backtest_reproducibility.png")
    plt.close(fig)


def cold(rep: dict):
    c = rep["results"]["chronovault"]["cold_tier"]
    vals = [c["hot_median_ms"], c["cold_first_query_ms"], c["after_restore_median_ms"]]
    fig, ax = plt.subplots(figsize=(7, 3.8), dpi=150)
    ax.bar(["hot", "first query on\nevicted partition", "after restore"], vals, color=["#2563eb", "#d97706", "#2563eb"], width=0.5)
    for x, v in enumerate(vals):
        ax.text(x, v, f"{v:,.1f} ms", ha="center", va="bottom", fontsize=9, color=INK)
    style(ax, f"Cold tier: restore + Merkle re-verify of a {c['partition_rows']:,}-row partition", "milliseconds")
    stamp(fig, f"Parquet {c['parquet_bytes'] / 2**20:,.1f} MiB · store={c['store']} · SYNTHETIC")
    fig.tight_layout()
    fig.savefig(OUT / "cold_tier.png")
    plt.close(fig)


def main() -> None:
    OUT.mkdir(parents=True, exist_ok=True)
    made = []
    for prof in ("full", "small", "tiny"):
        rep = load(f"e2e_{prof}.json")
        if rep:
            e2e_latency(rep)
            cold(rep)
            made += ["e2e_latency.png", "cold_tier.png"]
            break
    jmh = load("jmh.json")
    if jmh:
        jmh_speedups(jmh)
        made.append("jmh_speedups.png")
    for prof in ("full", "small", "tiny"):
        q = load(f"quality_eval_{prof}.json")
        if q:
            quality(q)
            made.append("quality_precision_recall.png")
            break
    b = load("backtest_demo.json")
    if b:
        backtest(b)
        made.append("backtest_reproducibility.png")
    print("figures:", ", ".join(made))


if __name__ == "__main__":
    main()
