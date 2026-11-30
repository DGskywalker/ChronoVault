"""SYNTHETIC market-data generator with labelled corruption.

Everything this module produces is SYNTHETIC: tickers are `SYN0001`.., tables are `syn_quotes` /
`syn_trades`, and the manifest records `"label": "SYNTHETIC"`.

Model: each symbol's mid follows a geometric random walk. Quotes arrive as a Poisson process with
a per-symbol rate and a spread of 1-4 ticks. Trades arrive as a separate Poisson process and print
at the prevailing bid or ask. Corruption is then injected at known rates, and every injected row is
labelled with the quality-rule bits it is expected to trip:

| injection       | table  | expected rule bits            | how                                    |
|-----------------|--------|-------------------------------|----------------------------------------|
| crossed         | quotes | CROSSED                       | bid/ask swapped so bid > ask           |
| locked          | quotes | LOCKED                        | ask set equal to bid                   |
| non_positive_q  | quotes | NON_POSITIVE                  | bid set to 0                           |
| stale_gap       | both   | STALE_QUOTE                   | quotes removed for 90-300 s            |
| non_positive_t  | trades | NON_POSITIVE                  | size set to 0 or a negative price      |
| off_nbbo        | trades | OUTSIDE_NBBO                  | printed 80-200 bps outside the NBBO    |
| fat_finger      | trades | PRICE_JUMP, OUTSIDE_NBBO      | price x U(1.2, 2) or x U(0.5, 0.8)      |
| late_print      | trades | NON_MONOTONIC                 | arrives on time, stamped 5-120 s early |
| burst_dup       | trades | BURST_DUP                     | exact copy 200 us after the original   |
| future_ts       | trades | FUTURE_TS                     | valid_ts pushed 50 years ahead         |

Rows are emitted in *arrival* order, which can differ from valid_ts (late prints).

    python datasets/synthetic.py --profile small --out data/synthetic/small
"""

from __future__ import annotations

import argparse
import json
from dataclasses import dataclass
from pathlib import Path

import numpy as np

SEC = 1_000_000_000
OPEN = 1_709_303_400 * SEC  # 2024-03-01T14:30:00Z (09:30 New York)
BITS = {"FUTURE_TS": 1, "PAST_TS": 2, "NON_MONOTONIC": 4, "CROSSED": 8, "LOCKED": 16, "NON_POSITIVE": 32,
        "OUTSIDE_NBBO": 64, "PRICE_JUMP": 128, "STALE_QUOTE": 256, "BURST_DUP": 512}
EXPECT = {
    "crossed": ["CROSSED"], "locked": ["LOCKED"], "non_positive_q": ["NON_POSITIVE"], "stale_gap": ["STALE_QUOTE"],
    "non_positive_t": ["NON_POSITIVE"], "off_nbbo": ["OUTSIDE_NBBO"], "fat_finger": ["PRICE_JUMP", "OUTSIDE_NBBO"],
    "late_print": ["NON_MONOTONIC"], "burst_dup": ["BURST_DUP"], "future_ts": ["FUTURE_TS"],
}
PROFILES = {
    "tiny": {"symbols": 20, "seconds": 600},
    "small": {"symbols": 50, "seconds": 1800},
    "full": {"symbols": 500, "seconds": 23_400},
}
RATES = {  # injected fraction of rows
    "crossed": 0.002, "locked": 0.002, "non_positive_q": 0.001,
    "non_positive_t": 0.001, "off_nbbo": 0.002, "fat_finger": 0.001, "late_print": 0.002, "burst_dup": 0.002, "future_ts": 0.0005,
}


@dataclass
class Frame:
    cols: dict[str, np.ndarray]
    label: np.ndarray  # object array of injection name or ""

    def __len__(self) -> int:
        return len(self.label)


def mask_of(names: list[str]) -> int:
    m = 0
    for n in names:
        m |= BITS[n]
    return m


def generate(symbols: int, seconds: int, seed: int = 7):
    rng = np.random.default_rng(seed)
    end = OPEN + seconds * SEC
    q_parts, t_parts = [], []
    gaps_per_symbol: dict[int, list[tuple[int, int]]] = {}
    for s in range(symbols):
        sym = f"SYN{s + 1:04d}"
        px0 = float(np.exp(rng.uniform(np.log(5), np.log(800))))
        tick = 0.01 if px0 < 100 else 0.05
        q_int = rng.uniform(0.8, 6.0)  # mean seconds between quotes
        t_int = rng.uniform(2.0, 25.0)
        nq = rng.poisson(seconds / q_int) + 2
        qts = np.sort(OPEN + (rng.uniform(0, seconds, nq) * SEC).astype(np.int64))
        qts = np.unique(qts)
        vol = rng.uniform(0.15, 0.8) / np.sqrt(252 * 23_400)  # per-second vol
        dt = np.diff(qts, prepend=qts[0]) / SEC
        mid = px0 * np.exp(np.cumsum(rng.normal(0, vol * np.sqrt(np.maximum(dt, 1e-9)))))
        half = rng.integers(1, 5, len(qts)) * tick / 2
        bid = np.round(np.round((mid - half) / tick) * tick, 4)
        ask = np.round(np.maximum(bid + tick, np.round((mid + half) / tick) * tick), 4)
        # stale gaps: drop all quotes in 1-2 windows for ~4% of symbols
        keep = np.ones(len(qts), bool)
        gaps = []
        if rng.random() < 0.04 and seconds > 900:
            for _ in range(rng.integers(1, 3)):
                g0 = OPEN + int(rng.uniform(120, seconds - 400) * SEC)
                g1 = g0 + int(rng.uniform(90, 300) * SEC)
                keep &= ~((qts >= g0) & (qts < g1))
                gaps.append((g0, g1))
        gaps_per_symbol[s] = gaps
        qts, bid, ask = qts[keep], bid[keep], ask[keep]
        bsz = rng.integers(1, 50, len(qts)) * 100.0
        asz = rng.integers(1, 50, len(qts)) * 100.0
        qlab = np.full(len(qts), "", dtype=object)
        for g0, g1 in gaps:  # first quote after a gap replaces a stale one
            i = np.searchsorted(qts, g1)
            if i < len(qts) and qts[i] - qts[max(i - 1, 0)] > 60 * SEC:
                qlab[i] = "stale_gap"
        q_parts.append(Frame({"symbol": np.full(len(qts), sym, dtype=object), "bid": bid, "ask": ask,
                              "bid_size": bsz, "ask_size": asz, "valid_ts": qts, "arrival": qts.copy()}, qlab))
        # trades at the prevailing quote
        nt = rng.poisson(seconds / t_int) + 1
        tts = np.unique(np.sort(OPEN + (rng.uniform(0, seconds, nt) * SEC).astype(np.int64)))
        tts = tts[tts > qts[0]]
        j = np.searchsorted(qts, tts, side="right") - 1
        buy = rng.random(len(tts)) < 0.5
        price = np.where(buy, ask[j], bid[j])
        size = rng.choice([1, 5, 10, 25, 50, 100, 200, 500, 1000], len(tts)).astype(float)
        tlab = np.full(len(tts), "", dtype=object)
        age = tts - qts[j]
        tlab[age > 60 * SEC] = "stale_gap"  # only possible inside injected gaps or naturally sparse quoting
        natural = (age > 60 * SEC) & ~np.array([any(g0 <= t < g1 + 60 * SEC for g0, g1 in gaps) for t in tts], bool) if len(tts) else np.zeros(0, bool)
        tlab[natural] = "natural_stale"
        t_parts.append(Frame({"symbol": np.full(len(tts), sym, dtype=object), "trade_id": np.zeros(len(tts), np.int64),
                              "price": price, "size": size, "side": np.where(buy, "buy", "sell").astype(object),
                              "valid_ts": tts, "arrival": tts.copy()}, tlab))
    quotes = concat(q_parts)
    trades = concat(t_parts)
    inject_quotes(rng, quotes)
    trades = inject_trades(rng, trades)
    qo = np.argsort(quotes.cols["arrival"], kind="stable")
    to = np.argsort(trades.cols["arrival"], kind="stable")
    quotes = take(quotes, qo)
    trades = take(trades, to)
    quotes.cols["row_id"] = np.arange(1, len(quotes) + 1, dtype=np.int64)
    trades.cols["row_id"] = np.arange(1, len(trades) + 1, dtype=np.int64)
    trades.cols["trade_id"] = trades.cols["row_id"].copy()
    return quotes, trades, {s: g for s, g in gaps_per_symbol.items() if g}


def concat(parts: list[Frame]) -> Frame:
    keys = parts[0].cols.keys()
    return Frame({k: np.concatenate([p.cols[k] for p in parts]) for k in keys}, np.concatenate([p.label for p in parts]))


def take(f: Frame, idx: np.ndarray) -> Frame:
    return Frame({k: v[idx] for k, v in f.cols.items()}, f.label[idx])


def pick(rng, f: Frame, rate: float) -> np.ndarray:
    free = np.flatnonzero(f.label == "")
    n = int(round(rate * len(f)))
    return rng.choice(free, size=min(n, len(free)), replace=False) if n else np.zeros(0, np.int64)


def inject_quotes(rng, q: Frame) -> None:
    c = q.cols
    i = pick(rng, q, RATES["crossed"])
    b = c["bid"][i].copy()
    c["bid"][i] = c["ask"][i] + 0.01
    c["ask"][i] = b
    q.label[i] = "crossed"
    i = pick(rng, q, RATES["locked"])
    c["ask"][i] = c["bid"][i]
    q.label[i] = "locked"
    i = pick(rng, q, RATES["non_positive_q"])
    c["bid"][i] = 0.0
    q.label[i] = "non_positive_q"


def inject_trades(rng, t: Frame) -> Frame:
    c = t.cols
    i = pick(rng, t, RATES["non_positive_t"])
    neg = rng.random(len(i)) < 0.5
    c["size"][i[~neg]] = 0.0
    c["price"][i[neg]] = -c["price"][i[neg]]
    t.label[i] = "non_positive_t"
    i = pick(rng, t, RATES["off_nbbo"])
    up = rng.random(len(i)) < 0.5
    bps = rng.uniform(80, 200, len(i)) / 1e4
    c["price"][i] = np.round(np.where(up, c["price"][i] * (1 + bps), c["price"][i] * (1 - bps)), 4)
    t.label[i] = "off_nbbo"
    i = pick(rng, t, RATES["fat_finger"])
    f = np.where(rng.random(len(i)) < 0.5, rng.uniform(1.2, 2.0, len(i)), rng.uniform(0.5, 0.8, len(i)))
    c["price"][i] = np.round(c["price"][i] * f, 4)
    t.label[i] = "fat_finger"
    i = pick(rng, t, RATES["late_print"])
    c["valid_ts"][i] = c["valid_ts"][i] - (rng.uniform(5, 120, len(i)) * SEC).astype(np.int64)
    t.label[i] = "late_print"
    i = pick(rng, t, RATES["future_ts"])
    c["valid_ts"][i] = c["valid_ts"][i] + 50 * 365 * 86_400 * SEC
    t.label[i] = "future_ts"
    i = pick(rng, t, RATES["burst_dup"])
    dup = {k: v[i].copy() for k, v in c.items()}
    dup["valid_ts"] = dup["valid_ts"] + 200_000
    dup["arrival"] = dup["arrival"] + 200_000
    lab = np.full(len(i), "burst_dup", dtype=object)
    return Frame({k: np.concatenate([c[k], dup[k]]) for k in c}, np.concatenate([t.label, lab]))


def _f(x) -> str:
    return repr(round(float(x), 6))


def to_lines(table: str, f: Frame, kind: str) -> list[str]:
    c = f.cols
    out = []
    if kind == "quotes":
        for k in range(len(f)):
            out.append(f"{table},symbol={c['symbol'][k]} bid={_f(c['bid'][k])},ask={_f(c['ask'][k])},bid_size={_f(c['bid_size'][k])},"
                       f"ask_size={_f(c['ask_size'][k])},row_id={int(c['row_id'][k])}i {int(c['valid_ts'][k])}")
    else:
        for k in range(len(f)):
            out.append(f"{table},symbol={c['symbol'][k]} trade_id={int(c['trade_id'][k])}i,price={_f(c['price'][k])},size={_f(c['size'][k])},"
                       f"side=\"{c['side'][k]}\",row_id={int(c['row_id'][k])}i {int(c['valid_ts'][k])}")
    return out


def write(out: Path, quotes: Frame, trades: Frame, meta: dict) -> None:
    out.mkdir(parents=True, exist_ok=True)
    (out / "syn_quotes.lp").write_text("\n".join(to_lines("syn_quotes", quotes, "quotes")) + "\n")
    (out / "syn_trades.lp").write_text("\n".join(to_lines("syn_trades", trades, "trades")) + "\n")
    with open(out / "labels.csv", "w") as fh:
        fh.write("table,row_id,injection,expected_mask,arrival\n")
        for name, f in (("syn_quotes", quotes), ("syn_trades", trades)):
            for k in np.flatnonzero(f.label != ""):
                inj = f.label[k]
                fh.write(f"{name},{f.cols['row_id'][k]},{inj},{mask_of(EXPECT.get(inj, ['STALE_QUOTE']))},{f.cols['arrival'][k]}\n")
    # arrival times for every row so loaders can interleave tables by time
    np.save(out / "syn_quotes.arrival.npy", quotes.cols["arrival"])
    np.save(out / "syn_trades.arrival.npy", trades.cols["arrival"])
    (out / "manifest.json").write_text(json.dumps(meta, indent=2))


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--profile", choices=PROFILES, default="small")
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--out", type=Path)
    a = ap.parse_args()
    p = PROFILES[a.profile]
    quotes, trades, gaps = generate(p["symbols"], p["seconds"], a.seed)
    out = a.out or Path("data/synthetic") / a.profile
    counts = {}
    for f in (quotes, trades):
        for k in f.label[f.label != ""]:
            counts[k] = counts.get(k, 0) + 1
    meta = {"label": "SYNTHETIC", "generator": "datasets/synthetic.py", "profile": a.profile, "seed": a.seed, **p,
            "quotes": len(quotes), "trades": len(trades), "injected": counts, "rates": RATES,
            "stale_gap_symbols": len(gaps), "start_ns": OPEN}
    write(out, quotes, trades, meta)
    print(json.dumps(meta))


if __name__ == "__main__":
    main()
