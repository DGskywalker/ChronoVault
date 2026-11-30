"""Differential test corpus: ChronoVault SQL vs DuckDB.

Generates a deterministic dataset (SYNTHETIC) and a set of queries, each written in ChronoVault's
dialect and translated to DuckDB SQL, then records DuckDB's answers as the expected results. The
JUnit runner `DifferentialTest` loads the same CSVs into ChronoVault and compares.

    python tests/differential/gen_corpus.py   # rewrites engine/src/test/resources/differential/
"""

from __future__ import annotations

import csv
import json
import math
import random
from pathlib import Path

import duckdb

OUT = Path(__file__).resolve().parents[2] / "engine" / "src" / "test" / "resources" / "differential"
SEED = 20240301
BASE = 1_709_251_200_000_000_000  # 2024-03-01T00:00:00Z in ns
SEC = 1_000_000_000
MIN = 60 * SEC
HOUR = 60 * MIN
SYMS = ["AAPL", "MSFT", "NVDA", "TSLA", "AMZN", "META"]


def make_data(rng: random.Random):
    trades, quotes = [], []
    used = set()

    def uniq_ts(lo, hi):
        while True:
            t = rng.randrange(lo, hi)
            if t not in used:
                used.add(t)
                return t

    px = {s: 100.0 + 50 * i for i, s in enumerate(SYMS)}
    for i in range(1, 2401):
        s = rng.choice(SYMS)
        day = rng.randrange(3)
        ts = uniq_ts(BASE + day * 24 * HOUR + 13 * HOUR, BASE + day * 24 * HOUR + 21 * HOUR)
        px[s] = max(1.0, px[s] * (1 + rng.gauss(0, 0.002)))
        price = None if rng.random() < 0.03 else round(px[s], 4)
        size = float(rng.choice([1, 5, 10, 25, 50, 100, 200, 500])) * (1 if rng.random() > 0.1 else 0.5)
        side = None if rng.random() < 0.05 else rng.choice(["buy", "sell"])
        trades.append((s, i, price, size, side, ts))
    for s in SYMS:
        p = px[s]
        for day in range(3):
            for _ in range(420):
                ts = uniq_ts(BASE + day * 24 * HOUR + 13 * HOUR, BASE + day * 24 * HOUR + 21 * HOUR)
                p = max(1.0, p * (1 + rng.gauss(0, 0.001)))
                spread = round(rng.uniform(0.01, 0.2), 4)
                bid = round(p - spread / 2, 4)
                ask = round(p + spread / 2, 4)
                quotes.append((s, bid, ask, float(rng.randrange(1, 40) * 100), float(rng.randrange(1, 40) * 100), ts))
    rng.shuffle(trades)  # arrive out of order: exercises the O3 path
    rng.shuffle(quotes)
    return trades, quotes


class Q:
    def __init__(self):
        self.items: list[dict] = []

    def add(self, cat: str, cv: str, duck: str | None = None, ordered: bool = False):
        self.items.append({"category": cat, "sql": cv, "duck": duck or cv, "ordered": ordered})


def pred(rng: random.Random, depth: int = 0) -> tuple[str, str]:
    """Random boolean predicate over trades; returns (cv, duck)."""
    if depth < 2 and rng.random() < 0.35:
        a, b = pred(rng, depth + 1), pred(rng, depth + 1)
        op = rng.choice(["AND", "OR"])
        if rng.random() < 0.2:
            return f"NOT ({a[0]} {op} {b[0]})", f"NOT ({a[1]} {op} {b[1]})"
        return f"({a[0]} {op} {b[0]})", f"({a[1]} {op} {b[1]})"
    k = rng.randrange(11)
    if k == 0:
        v = round(rng.uniform(90, 400), 2)
        o = rng.choice(["<", "<=", ">", ">=", "=", "!="])
        s = f"price {o} {v}"
        return s, s
    if k == 1:
        v = rng.choice([1, 5, 10, 25, 50, 100, 200, 500])
        o = rng.choice(["<", ">", ">=", "="])
        s = f"size {o} {v}"
        return s, s
    if k == 2:
        s = f"symbol = '{rng.choice(SYMS)}'"
        return s, s
    if k == 3:
        xs = ", ".join(f"'{x}'" for x in rng.sample(SYMS, rng.randrange(1, 4)))
        n = "NOT " if rng.random() < 0.3 else ""
        s = f"symbol {n}IN ({xs})"
        return s, s
    if k == 4:
        s = rng.choice(["side IS NULL", "side IS NOT NULL", "price IS NULL", "price IS NOT NULL"])
        return s, s
    if k == 5:
        s = f"side = '{rng.choice(['buy', 'sell'])}'"
        return s, s
    if k == 6:
        lo = rng.randrange(1, 2000)
        s = f"trade_id BETWEEN {lo} AND {lo + rng.randrange(10, 600)}"
        return s, s
    if k == 7:
        d = rng.randrange(3)
        lo = BASE + d * 24 * HOUR + rng.randrange(13, 20) * HOUR
        hi = lo + rng.randrange(1, 6) * HOUR
        s = f"valid_ts >= {lo} AND valid_ts < {hi}"
        return s, s
    if k == 8:
        m = rng.randrange(2, 7)
        s = f"trade_id % {m} = {rng.randrange(m)}"
        return s, s
    if k == 9:
        pat = rng.choice(["A%", "%A", "%S%", "M_FT", "%E_", "N%A"])
        s = f"symbol LIKE '{pat}'"
        return s, s
    v = round(rng.uniform(500, 20000), 1)
    s = f"price * size > {v}"
    return s, s


def build(rng: random.Random) -> Q:
    q = Q()
    # ---------------------------------------------------------------- filters + projections
    projs = [
        ("trade_id, symbol, price", "trade_id, symbol, price"),
        ("trade_id, price * size AS notional", "trade_id, price * size AS notional"),
        ("trade_id, price / size AS r", "trade_id, price / size AS r"),
        ("trade_id, size / (trade_id % 3) AS d", "trade_id, size / nullif(trade_id % 3, 0) AS d"),
        ("trade_id, -price, abs(price - 200)", "trade_id, -price, abs(price - 200)"),
        ("trade_id, side, upper(side), lower(symbol)", "trade_id, side, upper(side), lower(symbol)"),
        ("trade_id, coalesce(side, 'n/a') AS s", "trade_id, coalesce(side, 'n/a') AS s"),
        ("trade_id, symbol || '-' || side AS k", "trade_id, symbol || '-' || side AS k"),
        ("trade_id, CASE WHEN size >= 100 THEN 'block' WHEN size >= 10 THEN 'lot' ELSE 'odd' END",
         "trade_id, CASE WHEN size >= 100 THEN 'block' WHEN size >= 10 THEN 'lot' ELSE 'odd' END"),
        ("trade_id, trade_id % 7, trade_id * 3 - 1", "trade_id, trade_id % 7, trade_id * 3 - 1"),
        ("trade_id, floor(price), ceil(price), round(price, 1)", "trade_id, floor(price), ceil(price), round(price, 1)"),
        ("trade_id, sqrt(size), ln(size), exp(size / 500)", "trade_id, sqrt(size), ln(size), exp(size / 500)"),
        ("trade_id, length(symbol), length(side)", "trade_id, length(symbol), length(side)"),
        ("trade_id, greatest(price, 200), least(price, 200)", "trade_id, greatest(price, 200), least(price, 200)"),
        ("trade_id, nullif(side, 'buy')", "trade_id, nullif(side, 'buy')"),
        ("trade_id, valid_ts, valid_ts + 1000", "trade_id, valid_ts, valid_ts + 1000"),
        ("trade_id, CASE symbol WHEN 'AAPL' THEN 1 WHEN 'MSFT' THEN 2 ELSE 0 END",
         "trade_id, CASE symbol WHEN 'AAPL' THEN 1 WHEN 'MSFT' THEN 2 ELSE 0 END"),
        ("trade_id, power(size, 2), sign(price - 250)", "trade_id, power(size, 2), sign(price - 250)"),
    ]
    for i in range(120):
        pc, pd = projs[i % len(projs)]
        w = pred(rng)
        q.add("filter", f"SELECT {pc} FROM trades WHERE {w[0]} ORDER BY trade_id",
              f"SELECT {pd} FROM trades WHERE {w[1]} ORDER BY trade_id", True)
    for i in range(12):
        w = pred(rng)
        n = rng.randrange(1, 40)
        d = rng.choice(["ASC", "DESC"])
        q.add("limit", f"SELECT trade_id, price FROM trades WHERE {w[0]} ORDER BY trade_id {d} LIMIT {n}",
              f"SELECT trade_id, price FROM trades WHERE {w[1]} ORDER BY trade_id {d} LIMIT {n}", True)
    for col in ["price", "side", "size"]:
        for d in ["ASC", "DESC"]:
            q.add("order", f"SELECT trade_id, {col} FROM trades WHERE symbol = 'NVDA' ORDER BY {col} {d}, trade_id",
                  ordered=True)
    # ---------------------------------------------------------------- aggregates
    aggs = [
        ("count(*)", "count(*)"), ("count(price)", "count(price)"), ("count(side)", "count(side)"),
        ("sum(size)", "sum(size)"), ("sum(trade_id)", "sum(trade_id)"), ("avg(price)", "avg(price)"),
        ("min(price)", "min(price)"), ("max(price)", "max(price)"), ("min(trade_id)", "min(trade_id)"),
        ("max(valid_ts)", "max(valid_ts)"), ("stddev_samp(price)", "stddev_samp(price)"),
        ("var_pop(size)", "var_pop(size)"), ("stddev_pop(price)", "stddev_pop(price)"),
        ("vwap(price, size)", "sum(price * size) FILTER (WHERE price IS NOT NULL AND size IS NOT NULL) / sum(size) FILTER (WHERE price IS NOT NULL AND size IS NOT NULL)"),
        ("count(DISTINCT side)", "count(DISTINCT side)"), ("count(DISTINCT symbol)", "count(DISTINCT symbol)"),
        ("first(size)", "first(size ORDER BY valid_ts)"), ("last(trade_id)", "last(trade_id ORDER BY valid_ts)"),
        ("sum(price * size)", "sum(price * size)"), ("avg(size / 10)", "avg(size / 10)"),
        ("max(side)", "max(side)"), ("min(symbol)", "min(symbol)"),
    ]
    keys = [("symbol", "symbol"), ("side", "side"), ("symbol, side", "symbol, side"), ("trade_id % 4", "trade_id % 4")]
    for i in range(70):
        a1 = aggs[i % len(aggs)]
        a2 = aggs[(i * 7 + 3) % len(aggs)]
        k = keys[i % len(keys)]
        w = pred(rng) if i % 3 else None
        wc = f" WHERE {w[0]}" if w else ""
        wd = f" WHERE {w[1]}" if w else ""
        q.add("group", f"SELECT {k[0]}, {a1[0]}, {a2[0]} FROM trades{wc} GROUP BY {k[0]}",
              f"SELECT {k[1]}, {a1[1]}, {a2[1]} FROM trades{wd} GROUP BY {k[1]}")
    for i in range(10):
        a1 = aggs[(i * 5) % len(aggs)]
        q.add("implicit_group", f"SELECT symbol, {a1[0]} FROM trades", f"SELECT symbol, {a1[1]} FROM trades GROUP BY ALL")
    for i in range(40):
        a1 = aggs[i % len(aggs)]
        a2 = aggs[(i * 3 + 1) % len(aggs)]
        w = pred(rng)
        q.add("agg", f"SELECT {a1[0]}, {a2[0]} FROM trades WHERE {w[0]}", f"SELECT {a1[1]}, {a2[1]} FROM trades WHERE {w[1]}")
    for i in range(6):
        q.add("group_order", f"SELECT symbol, sum(size) AS v FROM trades GROUP BY symbol ORDER BY v DESC LIMIT {i + 1}",
              f"SELECT symbol, sum(size) AS v FROM trades GROUP BY symbol ORDER BY v DESC LIMIT {i + 1}", True)
    q.add("distinct", "SELECT DISTINCT symbol FROM trades")
    q.add("distinct", "SELECT DISTINCT symbol, side FROM trades")
    q.add("distinct", "SELECT DISTINCT side FROM trades WHERE price > 250")
    # ---------------------------------------------------------------- SAMPLE BY -> bucket GROUP BY
    for unit, ns in [("1m", MIN), ("5m", 5 * MIN), ("15m", 15 * MIN), ("1h", HOUR), ("1d", 24 * HOUR)]:
        b = f"(valid_ts // {ns}) * {ns}"
        q.add("sample_by", f"SELECT valid_ts, count(*), sum(size) FROM trades SAMPLE BY {unit}",
              f"SELECT {b} AS b, count(*), sum(size) FROM trades GROUP BY b")
        q.add("sample_by", f"SELECT valid_ts, symbol, first(size), last(size), min(price), max(price) FROM trades SAMPLE BY {unit}",
              f"SELECT {b} AS b, symbol, first(size ORDER BY valid_ts), last(size ORDER BY valid_ts), min(price), max(price) FROM trades GROUP BY b, symbol")
        q.add("sample_by", f"SELECT valid_ts, avg(bid), avg(ask) FROM quotes WHERE symbol = 'TSLA' SAMPLE BY {unit}",
              f"SELECT {b} AS b, avg(bid), avg(ask) FROM quotes WHERE symbol = 'TSLA' GROUP BY b")
        q.add("sample_by", f"SELECT valid_ts, vwap(price, size) FROM trades WHERE symbol = 'AAPL' SAMPLE BY {unit}",
              f"SELECT {b} AS b, sum(price * size) FILTER (WHERE price IS NOT NULL) / sum(size) FILTER (WHERE price IS NOT NULL) FROM trades WHERE symbol = 'AAPL' GROUP BY b")
        q.add("sample_by", f"SELECT valid_ts, side, count(*) FROM trades WHERE size >= 50 SAMPLE BY {unit}",
              f"SELECT {b} AS b, side, count(*) FROM trades WHERE size >= 50 GROUP BY b, side")
    # ---------------------------------------------------------------- LATEST ON
    for tbl, cols in [("trades", "symbol, trade_id, price, size, side, valid_ts"), ("quotes", "symbol, bid, ask, bid_size, ask_size, valid_ts")]:
        q.add("latest_on", f"SELECT {cols} FROM {tbl} LATEST ON valid_ts PARTITION BY symbol",
              f"SELECT {cols} FROM {tbl} QUALIFY row_number() OVER (PARTITION BY symbol ORDER BY valid_ts DESC) = 1")
        for _ in range(5):
            d = rng.randrange(3)
            hi = BASE + d * 24 * HOUR + rng.randrange(14, 21) * HOUR
            q.add("latest_on", f"SELECT {cols} FROM {tbl} WHERE valid_ts < {hi} LATEST ON valid_ts PARTITION BY symbol",
                  f"SELECT {cols} FROM {tbl} WHERE valid_ts < {hi} QUALIFY row_number() OVER (PARTITION BY symbol ORDER BY valid_ts DESC) = 1")
    q.add("latest_on", "SELECT symbol, side, trade_id FROM trades WHERE side IS NOT NULL LATEST ON valid_ts PARTITION BY symbol, side",
          "SELECT symbol, side, trade_id FROM trades WHERE side IS NOT NULL QUALIFY row_number() OVER (PARTITION BY symbol, side ORDER BY valid_ts DESC) = 1")
    # ---------------------------------------------------------------- window functions
    wins = [
        ("lag(price) OVER (PARTITION BY symbol ORDER BY valid_ts)", "lag(price) OVER (PARTITION BY symbol ORDER BY valid_ts)"),
        ("lead(size) OVER (PARTITION BY symbol ORDER BY valid_ts)", "lead(size) OVER (PARTITION BY symbol ORDER BY valid_ts)"),
        ("lag(price, 2) OVER (PARTITION BY symbol ORDER BY valid_ts)", "lag(price, 2) OVER (PARTITION BY symbol ORDER BY valid_ts)"),
        ("row_number() OVER (PARTITION BY symbol ORDER BY valid_ts)", "row_number() OVER (PARTITION BY symbol ORDER BY valid_ts)"),
        ("rank() OVER (PARTITION BY symbol ORDER BY size)", "rank() OVER (PARTITION BY symbol ORDER BY size)"),
        ("dense_rank() OVER (PARTITION BY side ORDER BY size DESC)", "dense_rank() OVER (PARTITION BY side ORDER BY size DESC)"),
        ("sum(size) OVER (PARTITION BY symbol ORDER BY valid_ts)", "sum(size) OVER (PARTITION BY symbol ORDER BY valid_ts)"),
        ("avg(price) OVER (PARTITION BY symbol ORDER BY valid_ts ROWS BETWEEN 4 PRECEDING AND CURRENT ROW)",
         "avg(price) OVER (PARTITION BY symbol ORDER BY valid_ts ROWS BETWEEN 4 PRECEDING AND CURRENT ROW)"),
        ("max(price) OVER (PARTITION BY symbol ORDER BY valid_ts ROWS BETWEEN 9 PRECEDING AND CURRENT ROW)",
         "max(price) OVER (PARTITION BY symbol ORDER BY valid_ts ROWS BETWEEN 9 PRECEDING AND CURRENT ROW)"),
        ("count(*) OVER (PARTITION BY symbol)", "count(*) OVER (PARTITION BY symbol)"),
        ("min(size) OVER (PARTITION BY symbol, side)", "min(size) OVER (PARTITION BY symbol, side)"),
        ("sum(trade_id) OVER (ORDER BY valid_ts ROWS BETWEEN 2 PRECEDING AND CURRENT ROW)",
         "sum(trade_id) OVER (ORDER BY valid_ts ROWS BETWEEN 2 PRECEDING AND CURRENT ROW)"),
        ("count(price) OVER (PARTITION BY symbol ORDER BY valid_ts RANGE BETWEEN 5m PRECEDING AND CURRENT ROW)",
         f"count(price) OVER (PARTITION BY symbol ORDER BY valid_ts RANGE BETWEEN {5 * MIN} PRECEDING AND CURRENT ROW)"),
        ("sum(size) OVER (PARTITION BY symbol ORDER BY valid_ts RANGE BETWEEN 1h PRECEDING AND CURRENT ROW)",
         f"sum(size) OVER (PARTITION BY symbol ORDER BY valid_ts RANGE BETWEEN {HOUR} PRECEDING AND CURRENT ROW)"),
        ("lag(side, 1, 'none') OVER (PARTITION BY symbol ORDER BY valid_ts)", "lag(side, 1, 'none') OVER (PARTITION BY symbol ORDER BY valid_ts)"),
        ("sum(size) OVER (PARTITION BY symbol ORDER BY size)", "sum(size) OVER (PARTITION BY symbol ORDER BY size)"),
    ]
    for i in range(48):
        wc, wd = wins[i % len(wins)]
        w = pred(rng) if i >= len(wins) else None
        q.add("window", f"SELECT trade_id, {wc} AS w FROM trades{' WHERE ' + w[0] if w else ''} ORDER BY trade_id",
              f"SELECT trade_id, {wd} AS w FROM trades{' WHERE ' + w[1] if w else ''} ORDER BY trade_id", True)
    # ---------------------------------------------------------------- ASOF JOIN
    rcols = [("q.bid, q.ask", "q.bid, q.ask"), ("q.bid_size", "q.bid_size"),
             ("mid(q.bid, q.ask)", "(q.bid + q.ask) / 2"), ("spread(q.bid, q.ask)", "q.ask - q.bid"),
             ("q.valid_ts", "q.valid_ts"), ("t.price - q.bid", "t.price - q.bid"),
             ("weighted_mid(q.bid, q.bid_size, q.ask, q.ask_size)", "(q.bid * q.bid_size + q.ask * q.ask_size) / (q.bid_size + q.ask_size)"),
             ("microprice(q.bid, q.bid_size, q.ask, q.ask_size)", "(q.bid * q.ask_size + q.ask * q.bid_size) / (q.bid_size + q.ask_size)")]
    for i in range(24):
        rc, rd = rcols[i % len(rcols)]
        w = pred(rng) if i % 2 else None
        wc = f" WHERE {w[0].replace('symbol', 't.symbol').replace('trade_id', 't.trade_id').replace('valid_ts', 't.valid_ts')}" if w else ""
        wd = f" WHERE {w[1].replace('symbol', 't.symbol').replace('trade_id', 't.trade_id').replace('valid_ts', 't.valid_ts')}" if w else ""
        for col in ["price", "size", "side"]:
            wc = wc.replace(f" {col} ", f" t.{col} ").replace(f"({col} ", f"(t.{col} ")
            wd = wd.replace(f" {col} ", f" t.{col} ").replace(f"({col} ", f"(t.{col} ")
        if wc and (" price" in wc or " size" in wc or " side" in wc or "(price" in wc):
            wc, wd = "", ""
        q.add("asof", f"SELECT t.trade_id, {rc} FROM trades t ASOF JOIN quotes q ON (symbol){wc} ORDER BY t.trade_id",
              f"SELECT t.trade_id, {rd} FROM trades t ASOF LEFT JOIN quotes q ON t.symbol = q.symbol AND t.valid_ts >= q.valid_ts{wd} ORDER BY t.trade_id", True)
    for tol, ns in [("1s", SEC), ("10s", 10 * SEC), ("30s", 30 * SEC), ("2m", 2 * MIN), ("10m", 10 * MIN)]:
        q.add("asof_tolerance", f"SELECT t.trade_id, q.bid, q.ask FROM trades t ASOF JOIN quotes q ON (symbol) TOLERANCE {tol} ORDER BY t.trade_id",
              f"SELECT t.trade_id, CASE WHEN t.valid_ts - q.valid_ts <= {ns} THEN q.bid END, CASE WHEN t.valid_ts - q.valid_ts <= {ns} THEN q.ask END "
              f"FROM trades t ASOF LEFT JOIN quotes q ON t.symbol = q.symbol AND t.valid_ts >= q.valid_ts ORDER BY t.trade_id", True)
    q.add("asof_agg", "SELECT t.symbol, avg(t.price - q.bid), count(*) FROM trades t ASOF JOIN quotes q ON (symbol) GROUP BY t.symbol",
          "SELECT t.symbol, avg(t.price - q.bid), count(*) FROM trades t ASOF LEFT JOIN quotes q ON t.symbol = q.symbol AND t.valid_ts >= q.valid_ts GROUP BY t.symbol")
    q.add("asof_agg", "SELECT t.side, sum(t.size * mid(q.bid, q.ask)) FROM trades t ASOF JOIN quotes q ON (symbol) GROUP BY t.side",
          "SELECT t.side, sum(t.size * (q.bid + q.ask) / 2) FROM trades t ASOF LEFT JOIN quotes q ON t.symbol = q.symbol AND t.valid_ts >= q.valid_ts GROUP BY t.side")
    # ---------------------------------------------------------------- WINDOW JOIN
    for lo, hi, lns, hns in [("1m", "1m", MIN, MIN), ("5m", "0s", 5 * MIN, 0), ("0s", "2m", 0, 2 * MIN), ("30s", "30s", 30 * SEC, 30 * SEC), ("10m", "10m", 10 * MIN, 10 * MIN)]:
        for agg_c, agg_d in [("avg(q.bid)", "avg(q.bid)"), ("count(*)", "count(q.bid)"), ("max(q.ask) AS m, min(q.bid)", "max(q.ask) AS m, min(q.bid)")]:
            q.add("window_join",
                  f"SELECT t.trade_id, {agg_c} FROM trades t WINDOW JOIN quotes q ON (symbol) RANGE BETWEEN {lo} PRECEDING AND {hi} FOLLOWING ORDER BY t.trade_id",
                  f"SELECT t.trade_id, {agg_d} FROM trades t LEFT JOIN quotes q ON t.symbol = q.symbol AND q.valid_ts BETWEEN t.valid_ts - {lns} AND t.valid_ts + {hns} GROUP BY t.trade_id ORDER BY t.trade_id", True)
    # ---------------------------------------------------------------- finance scalars
    fin = [("mid(bid, ask)", "(bid + ask) / 2"), ("spread(bid, ask)", "ask - bid"), ("spread_bps(bid, ask)", "(ask - bid) / ((bid + ask) / 2) * 10000"),
           ("weighted_mid(bid, bid_size, ask, ask_size)", "(bid * bid_size + ask * ask_size) / (bid_size + ask_size)"),
           ("microprice(bid, bid_size, ask, ask_size)", "(bid * ask_size + ask * bid_size) / (bid_size + ask_size)")]
    for i, (fc, fd) in enumerate(fin):
        for s in SYMS[:3]:
            q.add("finance", f"SELECT valid_ts, {fc} FROM quotes WHERE symbol = '{s}' AND bid_size > {500 * (i + 1)} ORDER BY valid_ts",
                  f"SELECT valid_ts, {fd} FROM quotes WHERE symbol = '{s}' AND bid_size > {500 * (i + 1)} ORDER BY valid_ts", True)
        q.add("finance", f"SELECT symbol, avg({fc}), max({fc}) FROM quotes GROUP BY symbol", f"SELECT symbol, avg({fd}), max({fd}) FROM quotes GROUP BY symbol")
    return q


def canon(v):
    if v is None:
        return None
    if isinstance(v, bool):
        return v
    if isinstance(v, int):
        return v
    if isinstance(v, float):
        return None if math.isnan(v) else v
    if hasattr(v, "is_finite"):  # Decimal / HUGEINT
        return float(v) if v != int(v) else int(v)
    return str(v)


def main() -> None:
    rng = random.Random(SEED)
    trades, quotes = make_data(rng)
    OUT.mkdir(parents=True, exist_ok=True)
    with open(OUT / "trades.csv", "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["symbol", "trade_id", "price", "size", "side", "valid_ts"])
        w.writerows(["" if x is None else x for x in r] for r in trades)
    with open(OUT / "quotes.csv", "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["symbol", "bid", "ask", "bid_size", "ask_size", "valid_ts"])
        w.writerows(quotes)
    con = duckdb.connect()
    con.execute("SET threads = 1")  # deterministic float summation order => reproducible corpus
    con.execute("CREATE TABLE trades (symbol VARCHAR, trade_id BIGINT, price DOUBLE, size DOUBLE, side VARCHAR, valid_ts BIGINT)")
    con.execute("CREATE TABLE quotes (symbol VARCHAR, bid DOUBLE, ask DOUBLE, bid_size DOUBLE, ask_size DOUBLE, valid_ts BIGINT)")
    con.executemany("INSERT INTO trades VALUES (?, ?, ?, ?, ?, ?)", trades)
    con.executemany("INSERT INTO quotes VALUES (?, ?, ?, ?, ?, ?)", quotes)
    q = build(rng)
    corpus = []
    for i, item in enumerate(q.items):
        rows = [[canon(v) for v in r] for r in con.execute(item["duck"]).fetchall()]
        if not item["ordered"]:
            # DuckDB's parallel operators return unordered results in varying order; sort them so the
            # committed corpus is byte-for-byte reproducible
            rows.sort(key=lambda r: [(x is None, type(x).__name__, x if x is not None else 0) for x in r])
        corpus.append({"id": i, **item, "rows": rows})
    meta = {
        "label": "SYNTHETIC",
        "generator": "tests/differential/gen_corpus.py",
        "seed": SEED,
        "duckdb_version": duckdb.__version__,
        "trades": len(trades),
        "quotes": len(quotes),
        "queries": len(corpus),
    }
    (OUT / "corpus.json").write_text(json.dumps({"meta": meta, "queries": corpus}, separators=(",", ":")))
    cats: dict[str, int] = {}
    for c in corpus:
        cats[c["category"]] = cats.get(c["category"], 0) + 1
    print(json.dumps(meta), json.dumps(cats))


if __name__ == "__main__":
    main()
