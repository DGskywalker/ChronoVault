"""Precision/recall of the quality engine on SYNTHETIC data with labelled corruption.

    python datasets/quality_eval.py --data data/synthetic/small

Starts a throwaway server and creates syn_quotes/syn_trades with the rule sets in
datasets/quality/. It ingests both tables over HTTP in 2-second arrival slices (quotes of a slice
before its trades, so NBBO state is realistic), then compares every rule's flags (_quality on
accepted rows, q_mask on quarantined rows) with the injected labels.

Metrics per rule:
- positives P: rows whose injection is expected to trip the rule;
- TP: predicted ∩ P; FN: P \\ predicted;
- collateral: flagged rows that carry a *different* injection (reported, not counted as FP);
- FP: flagged clean rows (natural stale quoting is "don't care" for STALE_QUOTE);
- precision = TP / (TP + FP), recall = TP / |P|.
"""

from __future__ import annotations

import argparse
import csv
import json
import platform
import sys
import time
from collections import defaultdict
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "clients" / "python"))
sys.path.insert(0, str(ROOT / "datasets"))

from chronovault import ChronoVault  # noqa: E402
from server import running_server  # noqa: E402
from synthetic import BITS  # noqa: E402

SLICE_NS = 2_000_000_000


def load_labels(path: Path):
    lab: dict[str, dict[int, tuple[str, int]]] = defaultdict(dict)
    with open(path) as f:
        for r in csv.DictReader(f):
            lab[r["table"]][int(r["row_id"])] = (r["injection"], int(r["expected_mask"]))
    return lab


def ingest(db: ChronoVault, data: Path) -> dict:
    q_lines = (data / "syn_quotes.lp").read_text().splitlines()
    t_lines = (data / "syn_trades.lp").read_text().splitlines()
    qa = np.load(data / "syn_quotes.arrival.npy")
    ta = np.load(data / "syn_trades.arrival.npy")
    start = min(qa.min(), ta.min())
    qs = ((qa - start) // SLICE_NS).astype(np.int64)
    ts = ((ta - start) // SLICE_NS).astype(np.int64)
    slices = int(max(qs.max(), ts.max())) + 1
    qi = np.searchsorted(qs, np.arange(slices + 1))
    ti = np.searchsorted(ts, np.arange(slices + 1))
    t0 = time.perf_counter()
    errors = 0
    for s in range(slices):
        for lines, idx in ((q_lines, qi), (t_lines, ti)):
            a, b = idx[s], idx[s + 1]
            if b > a:
                errors += db.write(lines[a:b])["errors"]
    return {"slices": slices, "seconds": time.perf_counter() - t0, "rows": len(q_lines) + len(t_lines), "parse_errors": errors}


def flags(db: ChronoVault, table: str) -> dict[int, int]:
    out: dict[int, int] = {}
    for rid, m in db.query(f"SELECT row_id, _quality FROM {table} WHERE _quality <> 0").rows:
        out[int(rid)] = int(m)
    try:
        for rid, m in db.query(f"SELECT row_id, q_mask FROM {table}__quarantine").rows:
            out[int(rid)] = out.get(int(rid), 0) | int(m)
    except Exception:  # no quarantine table: nothing was quarantined
        pass
    return out


def score(table: str, labels: dict[int, tuple[str, int]], pred: dict[int, int], total: int) -> dict:
    rules = {}
    for name, bit in BITS.items():
        P = {r for r, (inj, m) in labels.items() if m & bit and inj != "natural_stale"}
        dont_care = {r for r, (inj, _) in labels.items() if inj == "natural_stale"} if name == "STALE_QUOTE" else set()
        flagged = {r for r, m in pred.items() if m & bit}
        if not P and not flagged:
            continue
        tp = len(flagged & P)
        collateral = len({r for r in flagged - P if r in labels and r not in dont_care})
        fp = len({r for r in flagged - P if r not in labels})
        rules[name] = {"positives": len(P), "flagged": len(flagged), "tp": tp, "fn": len(P) - tp, "fp": fp,
                       "collateral": collateral, "dont_care_flagged": len(flagged & dont_care),
                       "precision": round(tp / (tp + fp), 4) if tp + fp else None,
                       "recall": round(tp / len(P), 4) if P else None}
    injected = {r for r, (inj, _) in labels.items() if inj != "natural_stale"}
    detected = sum(1 for r in injected if pred.get(r, 0))
    clean_flagged = sum(1 for r in pred if r not in labels)
    by_inj: dict[str, list[int]] = defaultdict(lambda: [0, 0])
    for r, (inj, m) in labels.items():
        by_inj[inj][1] += 1
        if pred.get(r, 0) & m:
            by_inj[inj][0] += 1
    return {"rows": total, "injected": len(injected), "injected_detected": detected,
            "clean_rows": total - len(labels), "clean_flagged": clean_flagged,
            "false_alarm_rate": round(clean_flagged / max(1, total - len(labels)), 6),
            "rules": rules, "by_injection": {k: {"detected": v[0], "total": v[1]} for k, v in sorted(by_inj.items())}}


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", type=Path, default=ROOT / "data" / "synthetic" / "small")
    ap.add_argument("--out", type=Path)
    a = ap.parse_args()
    manifest = json.loads((a.data / "manifest.json").read_text())
    assert manifest["label"] == "SYNTHETIC"
    labels = load_labels(a.data / "labels.csv")
    with running_server() as srv:
        db = ChronoVault(srv["url"], timeout=600)
        qy = ROOT / "datasets" / "quality" / "syn_quotes.yaml"
        ty = ROOT / "datasets" / "quality" / "syn_trades.yaml"
        db.query(f"CREATE TABLE syn_quotes (symbol SYMBOL, bid DOUBLE, ask DOUBLE, bid_size DOUBLE, ask_size DOUBLE, row_id LONG) QUALITY '{qy}'")
        db.query(f"CREATE TABLE syn_trades (symbol SYMBOL, trade_id LONG, price DOUBLE, size DOUBLE, side VARCHAR, row_id LONG) QUALITY '{ty}'")
        ing = ingest(db, a.data)
        res = {}
        for table in ("syn_quotes", "syn_trades"):
            main_rows = db.query(f"SELECT count(*) FROM {table}").scalar()
            try:
                q_rows = db.query(f"SELECT count(*) FROM {table}__quarantine").scalar()
            except Exception:
                q_rows = 0
            res[table] = score(table, labels.get(table, {}), flags(db, table), main_rows + q_rows)
            res[table]["accepted_rows"] = main_rows
            res[table]["quarantined_rows"] = q_rows
    report = {"label": "SYNTHETIC", "dataset": manifest, "ingest": ing,
              "rules_config": {"syn_quotes": qy.read_text(), "syn_trades": ty.read_text()},
              "machine": {"platform": platform.platform(), "machine": platform.machine(), "python": platform.python_version()},
              "results": res}
    out = a.out or ROOT / "benchmarks" / "results" / f"quality_eval_{manifest['profile']}.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(report, indent=2))
    for t, r in res.items():
        print(t, f"rows={r['rows']} injected={r['injected']} detected={r['injected_detected']} false_alarm_rate={r['false_alarm_rate']}")
        for name, m in r["rules"].items():
            print(f"  {name:14s} P={m['positives']:5d} flagged={m['flagged']:5d} tp={m['tp']:5d} fp={m['fp']:5d} coll={m['collateral']:4d} precision={m['precision']} recall={m['recall']}")
    print("wrote", out)


if __name__ == "__main__":
    main()
