"""Reproducible backtest demo (SYNTHETIC data).

Story: a quant runs a backtest on the day's trades. Later the vendor busts some trades and
restates others. A naive store silently changes history, so the same backtest code gives a
different answer. ChronoVault keeps both histories: re-running `AS OF KNOWLEDGE <K>` reproduces
the original result exactly, and the snapshot taken at K verifies cryptographically.

    python demos/reproducible_backtest.py [--data data/synthetic/small]

Writes benchmarks/results/backtest_demo.json. Every number comes from this run.
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "clients" / "python"))
sys.path.insert(0, str(ROOT / "datasets"))

from chronovault import ChronoVault, verify_proof  # noqa: E402
from server import running_server  # noqa: E402

BARS = "SELECT valid_ts, symbol, last(price) AS close, sum(size) AS vol FROM syn_trades{asof} SAMPLE BY 1m"


def backtest(db: ChronoVault, asof: int | None) -> dict:
    """1-minute momentum: hold +1 unit for the next bar if the bar closed up, -1 if down."""
    sql = BARS.format(asof=f" AS OF KNOWLEDGE {asof}" if asof is not None else "")
    rows = db.query(sql).rows
    rows.sort(key=lambda r: (r[1], r[0]))
    pnl, trades, last = 0.0, 0, {}
    for ts, sym, close, _vol in rows:
        if close is None:
            continue
        prev = last.get(sym)
        if prev is not None:
            pos, pclose = prev
            pnl += pos * (close - pclose)
            new_pos = 1 if close > pclose else -1 if close < pclose else pos
            trades += int(new_pos != pos)
            last[sym] = (new_pos, close)
        else:
            last[sym] = (0, close)
    digest = hashlib.sha256(json.dumps(rows, separators=(",", ":")).encode()).hexdigest()
    return {"bars": len(rows), "pnl": round(pnl, 6), "position_changes": trades, "bars_sha256": digest}


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", type=Path, default=ROOT / "data" / "synthetic" / "small")
    a = ap.parse_args()
    manifest = json.loads((a.data / "manifest.json").read_text())
    assert manifest["label"] == "SYNTHETIC"
    labels = {}
    with open(a.data / "labels.csv") as f:
        for r in csv.DictReader(f):
            if r["table"] == "syn_trades":
                labels[int(r["row_id"])] = r["injection"]
    with running_server() as srv:
        db = ChronoVault(srv["url"], timeout=600)
        db.query("CREATE TABLE syn_trades (symbol SYMBOL, trade_id LONG, price DOUBLE, size DOUBLE, side VARCHAR, row_id LONG) KEY(symbol, trade_id)")
        lines = [ln for ln in (a.data / "syn_trades.lp").read_text().splitlines() if ln]
        for i in range(0, len(lines), 20_000):
            db.write(lines[i:i + 20_000])
        snap = db.snapshot("before_restatement")
        k1 = snap["k"]
        run1 = backtest(db, None)

        # --- the vendor restates history -------------------------------------------------------
        rows = db.query("SELECT symbol, trade_id, price, size, side, valid_ts, row_id FROM syn_trades ORDER BY symbol, valid_ts").rows
        prev_price: dict[tuple, float] = {}
        busted, restated = [], []
        last_by_sym: dict[str, float] = {}
        for sym, tid, price, size, side, ts, rid in rows:
            inj = labels.get(rid)
            if inj in ("fat_finger", "burst_dup", "non_positive_t"):
                busted.append((sym, tid))
            elif inj == "off_nbbo" and sym in last_by_sym:
                restated.append((sym, tid, last_by_sym[sym], size, side, ts, rid))
            if inj is None and price is not None and price > 0:
                last_by_sym[sym] = price
        if busted:
            keys = ", ".join(f"('{s}', {t})" for s, t in busted)
            db.query(f"RETRACT FROM syn_trades KEY {keys} REASON BUSTED_TRADE 'vendor busted erroneous prints'")
        if restated:
            # default column order: user columns, then valid_ts
            vals = ", ".join(f"('{s}', {t}, {p!r}, {z!r}, '{sd}', {rid}, '{ts}')" for s, t, p, z, sd, ts, rid in restated)
            db.query(f"INSERT INTO syn_trades CORRECTION VENDOR_RESTATEMENT 'reprinted at prevailing price' VALUES {vals}")
        run_latest = backtest(db, None)
        run_asof = backtest(db, k1)

        verify = db.verify_snapshot(snap["hash"])
        sample_key = restated[0][:2] if restated else busted[0]
        proof_then = db.prove_row("syn_trades", list(sample_key), as_of=k1)
        proof_check = verify_proof(proof_then, trusted_snapshot_hash=snap["hash"])
        corrections = db.query("SELECT kind, reason_code, sum(rows) FROM corrections_log GROUP BY kind, reason_code").rows
        versions = db.query(f"SELECT trade_id, price, known_from, known_to, _op FROM syn_trades VERSIONS BETWEEN 0 AND 9223372036854775806 "
                            f"WHERE symbol = '{sample_key[0]}' AND trade_id = {sample_key[1]} ORDER BY known_from").rows

    report = {
        "label": "SYNTHETIC",
        "dataset": {k: manifest[k] for k in ("profile", "seed", "symbols", "trades")},
        "snapshot": {"name": "before_restatement", "k": k1, "hash": snap["hash"], "verify_status": verify["status"]},
        "restatement": {"busted": len(busted), "restated": len(restated), "corrections_log": corrections},
        "backtest_original": run1,
        "backtest_latest_after_restatement": run_latest,
        "backtest_as_of_original_knowledge": run_asof,
        "reproduced_exactly": run_asof == run1,
        "history_changed": run_latest != run1,
        "sample_row": {"key": list(sample_key), "versions": versions, "proof_at_k1": {"status": proof_check["status"], "values": proof_check["values"]}},
    }
    out = ROOT / "benchmarks" / "results" / "backtest_demo.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(report, indent=2))
    print(json.dumps({k: report[k] for k in ("backtest_original", "backtest_latest_after_restatement", "backtest_as_of_original_knowledge", "reproduced_exactly", "history_changed")}, indent=2))
    print("snapshot verify:", verify["status"], "| proof at K1:", proof_check["status"], "| wrote", out)
    if not report["reproduced_exactly"]:
        sys.exit("AS OF KNOWLEDGE backtest did not reproduce the original run")


if __name__ == "__main__":
    main()
