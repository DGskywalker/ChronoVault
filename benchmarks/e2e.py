"""End-to-end benchmark: ChronoVault vs DuckDB, SQLite and pandas on SYNTHETIC ticks.

    python benchmarks/e2e.py --profile small      # 1M trades + 2M quotes
    python benchmarks/e2e.py --profile full       # 5M trades + 10M quotes

All engines load the same numpy-generated data (SYNTHETIC, seed fixed). The same six
workloads run everywhere, 1 warm-up plus N timed runs, and the median is reported. Results are
cross-checked between engines, and any disagreement is recorded in the output. ChronoVault is timed
end to end through its HTTP API (wall clock, JSON encoding included). The server-side execution time
is recorded too.

Writes benchmarks/results/e2e_<profile>.json.
"""

from __future__ import annotations

import argparse
import json
import math
import socket
import sqlite3
import statistics
import sys
import tempfile
import time
from pathlib import Path

import duckdb
import numpy as np
import pandas as pd

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "clients" / "python"))
sys.path.insert(0, str(ROOT / "datasets"))
sys.path.insert(0, str(ROOT / "benchmarks"))

from chronovault import ChronoVault  # noqa: E402
from machine import info  # noqa: E402
from server import running_server  # noqa: E402

SEC = 1_000_000_000
BASE = 1_709_303_400 * SEC  # 2024-03-01T14:30Z
DAY = 86_400 * SEC
PROFILES = {"tiny": (100_000, 200_000), "small": (1_000_000, 2_000_000), "full": (5_000_000, 10_000_000)}
SYMBOLS = 100


def gen(n_trades: int, n_quotes: int, seed: int = 11):
    rng = np.random.default_rng(seed)

    def times(n):
        half = n // 2
        a = BASE + np.sort(rng.integers(0, 23_400 * SEC, half))
        b = BASE + DAY + np.sort(rng.integers(0, 23_400 * SEC, n - half))
        return np.concatenate([a, b]).astype(np.int64)

    base_px = rng.uniform(20, 400, SYMBOLS)
    tq = times(n_quotes)
    sq = rng.integers(0, SYMBOLS, n_quotes)
    mid = base_px[sq] * np.exp(rng.normal(0, 0.0004, n_quotes).cumsum() / np.sqrt(n_quotes / SYMBOLS) )
    mid = np.round(mid, 2)
    quotes = pd.DataFrame({"symbol": np.array([f"S{i:03d}" for i in range(SYMBOLS)])[sq], "bid": mid - 0.01, "ask": mid + 0.01,
                           "bid_size": rng.integers(1, 40, n_quotes) * 100.0, "ask_size": rng.integers(1, 40, n_quotes) * 100.0, "ts": tq})
    tt = times(n_trades)
    st = rng.integers(0, SYMBOLS, n_trades)
    trades = pd.DataFrame({"symbol": np.array([f"S{i:03d}" for i in range(SYMBOLS)])[st], "trade_id": np.arange(n_trades, dtype=np.int64),
                           "price": np.round(base_px[st] * (1 + rng.normal(0, 0.002, n_trades)), 2),
                           "size": rng.integers(1, 500, n_trades).astype(float), "ts": tt})
    return trades, quotes


def lp_bytes(table: str, df: pd.DataFrame, kind: str) -> bytes:
    if kind == "trades":
        s = (table + ",symbol=" + df["symbol"] + " trade_id=" + df["trade_id"].astype(str) + "i,price=" + df["price"].astype(str)
             + ",size=" + df["size"].astype(str) + " " + df["ts"].astype(str))
    else:
        s = (table + ",symbol=" + df["symbol"] + " bid=" + df["bid"].round(2).astype(str) + ",ask=" + df["ask"].round(2).astype(str)
             + ",bid_size=" + df["bid_size"].astype(str) + ",ask_size=" + df["ask_size"].astype(str) + " " + df["ts"].astype(str))
    return ("\n".join(s.tolist()) + "\n").encode()


def timed(fn, runs: int):
    fn()  # warm-up
    xs = []
    out = None
    for _ in range(runs):
        t0 = time.perf_counter()
        out = fn()
        xs.append(time.perf_counter() - t0)
    return out, {"median_ms": round(statistics.median(xs) * 1e3, 3), "min_ms": round(min(xs) * 1e3, 3), "runs": runs}


def close(a, b, tol=1e-6) -> bool:
    if isinstance(a, (list, tuple)) and isinstance(b, (list, tuple)):
        return len(a) == len(b) and all(close(x, y, tol) for x, y in zip(a, b))
    if a is None or b is None:
        return a is None and b is None
    if isinstance(a, (int, float, np.floating, np.integer)) and isinstance(b, (int, float, np.floating, np.integer)):
        a, b = float(a), float(b)
        return a == b or abs(a - b) <= tol * max(1.0, abs(a), abs(b))
    return a == b


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--profile", choices=PROFILES, default="small")
    ap.add_argument("--runs", type=int, default=5)
    ap.add_argument("--skip-sqlite-asof", action="store_true")
    a = ap.parse_args()
    nt, nq = PROFILES[a.profile]
    trades, quotes = gen(nt, nq)
    sym = "S042"
    threshold = 200.0
    lo, hi = BASE + DAY + 3600 * SEC, BASE + DAY + 7200 * SEC
    results: dict = {}
    answers: dict = {}

    # ------------------------------------------------------------------ ChronoVault
    with tempfile.TemporaryDirectory(prefix="cv-e2e-") as tmp, running_server(data_dir=str(Path(tmp) / "db")) as srv:
        db = ChronoVault(srv["url"], timeout=3600)
        db.query("CREATE TABLE trades (symbol SYMBOL, trade_id LONG, price DOUBLE, size DOUBLE)")
        db.query("CREATE TABLE quotes (symbol SYMBOL, bid DOUBLE, ask DOUBLE, bid_size DOUBLE, ask_size DOUBLE)")
        payload = {"trades": lp_bytes("trades", trades, "trades"), "quotes": lp_bytes("quotes", quotes, "quotes")}
        ingest = {}
        for t, n in (("trades", nt), ("quotes", nq)):
            t0 = time.perf_counter()
            with socket.create_connection(("127.0.0.1", srv["ilp"])) as s:
                s.sendall(payload[t])
                s.shutdown(socket.SHUT_WR)
                while s.recv(65536):
                    pass
            while db.query(f"SELECT count(*) FROM {t}").scalar() < n:
                time.sleep(0.01)
            dt = time.perf_counter() - t0
            ingest[t] = {"rows": n, "seconds": round(dt, 3), "rows_per_sec": round(n / dt), "bytes": len(payload[t])}
        cv_q = {
            "q1_filter_agg": f"SELECT count(*), sum(size) FROM trades WHERE price > {threshold}",
            "q2_group_by": "SELECT symbol, avg(price), sum(size) FROM trades GROUP BY symbol ORDER BY symbol",
            "q3_ohlc_1m": f"SELECT valid_ts, first(price), max(price), min(price), last(price), sum(size) FROM trades WHERE symbol = '{sym}' SAMPLE BY 1m",
            "q4_latest_by_symbol": "SELECT symbol, price, valid_ts FROM trades LATEST ON valid_ts PARTITION BY symbol",
            "q5_asof_join": "SELECT avg(t.price - mid(q.bid, q.ask)) FROM trades t ASOF JOIN quotes q ON (symbol)",
            "q6_time_range": f"SELECT count(*), avg(price) FROM trades WHERE valid_ts >= {lo} AND valid_ts < {hi}",
        }
        res = {}
        for k, sql in cv_q.items():
            r, tm = timed(lambda sql=sql: db.query(sql), a.runs)
            tm["server_ms"] = round(r.elapsed_ms, 3)
            res[k] = tm
            answers.setdefault(k, {})["chronovault"] = r.rows
        # hot vs cold: evict day 1 to the cold tier (local object store) and time the first query back
        day1 = f"SELECT count(*), avg(price) FROM trades WHERE valid_ts >= {BASE} AND valid_ts < {BASE + 3600 * SEC}"
        _, hot = timed(lambda: db.query(day1), a.runs)
        db.query("SEAL trades OLDER THAN 1 DAYS")
        ex = db.query("EXPORT COLD trades PARTITION '2024-03-01' EVICT").result
        t0 = time.perf_counter()
        first = db.query(day1)
        cold_first = (time.perf_counter() - t0) * 1e3
        _, rehot = timed(lambda: db.query(day1), a.runs)
        res["cold_tier"] = {"partition_rows": ex["partitions"][0]["rows"], "parquet_bytes": ex["partitions"][0]["bytes"],
                            "export_ms": ex["partitions"][0]["export_ms"], "hot_median_ms": hot["median_ms"],
                            "cold_first_query_ms": round(cold_first, 3), "after_restore_median_ms": rehot["median_ms"],
                            "store": ex["store"].split("://")[0]}
        res["ingest"] = ingest
        results["chronovault"] = res

    # ------------------------------------------------------------------ DuckDB
    con = duckdb.connect()
    t0 = time.perf_counter()
    con.execute("CREATE TABLE trades AS SELECT * FROM trades")
    con.execute("CREATE TABLE quotes AS SELECT * FROM quotes")
    duck_load = time.perf_counter() - t0
    dq = {
        "q1_filter_agg": f"SELECT count(*), sum(size) FROM trades WHERE price > {threshold}",
        "q2_group_by": "SELECT symbol, avg(price), sum(size) FROM trades GROUP BY symbol ORDER BY symbol",
        "q3_ohlc_1m": f"SELECT (ts // 60000000000) * 60000000000 AS b, first(price ORDER BY ts), max(price), min(price), last(price ORDER BY ts), sum(size) "
                      f"FROM trades WHERE symbol = '{sym}' GROUP BY b ORDER BY b",
        "q4_latest_by_symbol": "SELECT symbol, price, ts FROM trades QUALIFY row_number() OVER (PARTITION BY symbol ORDER BY ts DESC) = 1 ORDER BY symbol",
        "q5_asof_join": "SELECT avg(t.price - (q.bid + q.ask) / 2) FROM trades t ASOF LEFT JOIN quotes q ON t.symbol = q.symbol AND t.ts >= q.ts",
        "q6_time_range": f"SELECT count(*), avg(price) FROM trades WHERE ts >= {lo} AND ts < {hi}",
    }
    res = {"load_from_dataframe_s": round(duck_load, 3), "threads": con.execute("SELECT current_setting('threads')").fetchone()[0]}
    for k, sql in dq.items():
        r, tm = timed(lambda sql=sql: con.execute(sql).fetchall(), a.runs)
        res[k] = tm
        answers.setdefault(k, {})["duckdb"] = [list(x) for x in r]
    results["duckdb"] = res

    # ------------------------------------------------------------------ SQLite
    sl = sqlite3.connect(":memory:")
    t0 = time.perf_counter()
    trades.to_sql("trades", sl, index=False)
    quotes.to_sql("quotes", sl, index=False)
    sl.execute("CREATE INDEX t_ts ON trades(ts)")
    sl.execute("CREATE INDEX t_sym_ts ON trades(symbol, ts)")
    sl.execute("CREATE INDEX q_sym_ts ON quotes(symbol, ts)")
    sqlite_load = time.perf_counter() - t0
    sq = dict(dq)
    sq["q3_ohlc_1m"] = (f"WITH b AS (SELECT (ts / 60000000000) * 60000000000 AS b, ts, price, size FROM trades WHERE symbol = '{sym}') "
                        "SELECT b, (SELECT price FROM b b2 WHERE b2.b = b.b ORDER BY ts LIMIT 1), max(price), min(price), "
                        "(SELECT price FROM b b2 WHERE b2.b = b.b ORDER BY ts DESC LIMIT 1), sum(size) FROM b GROUP BY b ORDER BY b")
    sq["q4_latest_by_symbol"] = ("SELECT symbol, price, ts FROM (SELECT symbol, price, ts, row_number() OVER (PARTITION BY symbol ORDER BY ts DESC) rn FROM trades) "
                                 "WHERE rn = 1 ORDER BY symbol")
    sq["q5_asof_join"] = ("SELECT avg(t.price - (SELECT (q.bid + q.ask) / 2 FROM quotes q WHERE q.symbol = t.symbol AND q.ts <= t.ts ORDER BY q.ts DESC LIMIT 1)) FROM trades t")
    res = {"load_and_index_s": round(sqlite_load, 3), "indexes": ["trades(ts)", "trades(symbol, ts)", "quotes(symbol, ts)"]}
    for k, sql in sq.items():
        if k == "q5_asof_join" and a.skip_sqlite_asof:
            continue
        r, tm = timed(lambda sql=sql: sl.execute(sql).fetchall(), 1 if k == "q5_asof_join" else a.runs)
        res[k] = tm
        answers.setdefault(k, {})["sqlite"] = [list(x) for x in r]
    results["sqlite"] = res

    # ------------------------------------------------------------------ pandas
    def p1():
        m = trades["price"] > threshold
        return [[int(m.sum()), float(trades.loc[m, "size"].sum())]]

    def p2():
        g = trades.groupby("symbol").agg(avg=("price", "mean"), s=("size", "sum")).sort_index()
        return [[i, r.avg, r.s] for i, r in g.iterrows()]

    def p3():
        d = trades[trades["symbol"] == sym]
        b = (d["ts"] // (60 * SEC)) * 60 * SEC
        g = d.groupby(b).agg(o=("price", "first"), h=("price", "max"), l=("price", "min"), c=("price", "last"), v=("size", "sum"))
        return [[int(i), r.o, r.h, r.l, r.c, r.v] for i, r in g.iterrows()]

    def p4():
        d = trades.loc[trades.groupby("symbol")["ts"].idxmax()].sort_values("symbol")
        return [[r.symbol, r.price, int(r.ts)] for r in d.itertuples()]

    def p5():
        m = pd.merge_asof(trades.sort_values("ts"), quotes.sort_values("ts"), on="ts", by="symbol", direction="backward")
        return [[float((m["price"] - (m["bid"] + m["ask"]) / 2).mean())]]

    def p6():
        d = trades[(trades["ts"] >= lo) & (trades["ts"] < hi)]
        return [[int(len(d)), float(d["price"].mean())]]

    res = {}
    for k, fn in {"q1_filter_agg": p1, "q2_group_by": p2, "q3_ohlc_1m": p3, "q4_latest_by_symbol": p4, "q5_asof_join": p5, "q6_time_range": p6}.items():
        r, tm = timed(fn, a.runs)
        res[k] = tm
        answers.setdefault(k, {})["pandas"] = r
    results["pandas"] = res

    # ------------------------------------------------------------------ cross-check answers
    agreement = {}
    for k, per in answers.items():
        ref = per.get("duckdb")
        agreement[k] = {}
        for eng, rows in per.items():
            if eng == "duckdb":
                continue
            norm = rows
            if eng == "chronovault" and k == "q4_latest_by_symbol":
                norm = sorted(rows, key=lambda r: r[0])
            if eng == "chronovault" and k in ("q3_ohlc_1m", "q4_latest_by_symbol"):
                # ChronoVault JSON renders timestamps as ISO strings; compare the other columns
                norm = [[c for c in r if not (isinstance(c, str) and c.endswith("Z"))] for r in norm]
                refc = [[c for j, c in enumerate(r) if not (k == "q3_ohlc_1m" and j == 0) and not (k == "q4_latest_by_symbol" and j == 2)] for r in ref]
            else:
                refc = ref
            agreement[k][eng] = close(norm, refc, 1e-6)
    report = {"label": "SYNTHETIC", "profile": a.profile, "trades": nt, "quotes": nq, "symbols": SYMBOLS, "runs": a.runs,
              "machine": info(), "results": results, "agreement_vs_duckdb": agreement,
              "notes": ["ChronoVault times are HTTP wall-clock from Python (JSON encode/decode included); server_ms is engine time.",
                        "DuckDB, SQLite and pandas run in-process on data already in memory.",
                        "SQLite ASOF uses a correlated subquery with a (symbol, ts) index and is run once."]}
    out = ROOT / "benchmarks" / "results" / f"e2e_{a.profile}.json"
    out.write_text(json.dumps(report, indent=2, default=lambda o: o.item() if hasattr(o, "item") else str(o)))
    print(json.dumps({e: {k: v.get("median_ms") for k, v in r.items() if isinstance(v, dict) and "median_ms" in v} for e, r in results.items()}, indent=1))
    print("ingest", results["chronovault"]["ingest"])
    print("cold", results["chronovault"]["cold_tier"])
    print("agreement", agreement)
    print("wrote", out)


if __name__ == "__main__":
    main()
