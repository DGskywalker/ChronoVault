"""Binance public market-data loader (data.binance.vision) with checksum verification.

REAL data: every row comes from Binance's public archive. Each file is checked against its
published `.CHECKSUM` (SHA-256) before it is used, and a mismatch aborts the load.

    python datasets/binance.py --symbols BTCUSDT,ETHUSDT --start 2024-03-01 --days 1 --out data/binance
    python datasets/binance.py ... --ingest http://localhost:9000      # also load into ChronoVault

Archive layout: https://data.binance.vision/data/spot/daily/trades/<SYM>/<SYM>-trades-<YYYY-MM-DD>.zip
CSV columns (no header): trade_id, price, qty, quote_qty, time, is_buyer_maker, is_best_match.
Spot timestamps are milliseconds before 2025-01-01 and microseconds from then on; the loader
detects the unit per value and converts to nanoseconds.
"""

from __future__ import annotations

import argparse
import csv
import datetime as dt
import hashlib
import io
import json
import sys
import zipfile
from pathlib import Path

import requests

BASE_URL = "https://data.binance.vision/data/spot/daily/trades"
ROOT = Path(__file__).resolve().parents[1]


class ChecksumError(RuntimeError):
    pass


def urls(symbol: str, day: dt.date, base: str = BASE_URL) -> tuple[str, str]:
    name = f"{symbol}-trades-{day.isoformat()}.zip"
    u = f"{base}/{symbol}/{name}"
    return u, u + ".CHECKSUM"


def parse_checksum(text: str, filename: str) -> str:
    for line in text.strip().splitlines():
        parts = line.split()
        if len(parts) == 2 and parts[1].lstrip("*") == filename and len(parts[0]) == 64:
            return parts[0].lower()
    raise ChecksumError(f"no SHA-256 entry for {filename} in checksum file")


def fetch(url: str, session: requests.Session, timeout: float = 120) -> bytes:
    r = session.get(url, timeout=timeout)
    if r.status_code != 200:
        raise RuntimeError(f"GET {url}: HTTP {r.status_code}")
    return r.content


def download_verified(symbol: str, day: dt.date, out: Path, base: str = BASE_URL, session: requests.Session | None = None) -> Path:
    """Downloads (or reuses) the day's zip, verifying it against the published SHA-256."""
    s = session or requests.Session()
    zurl, curl = urls(symbol, day, base)
    name = zurl.rsplit("/", 1)[1]
    dest = out / symbol / name
    expected = parse_checksum(fetch(curl, s).decode(), name)
    if dest.exists() and hashlib.sha256(dest.read_bytes()).hexdigest() == expected:
        return dest
    data = fetch(zurl, s)
    got = hashlib.sha256(data).hexdigest()
    if got != expected:
        raise ChecksumError(f"{name}: sha256 {got} != published {expected}")
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(".part")
    tmp.write_bytes(data)
    tmp.replace(dest)
    return dest


def to_ns(t: int) -> int:
    if t >= 10**17:  # already ns
        return t
    if t >= 10**14:  # microseconds (spot data from 2025-01-01)
        return t * 1_000
    return t * 1_000_000  # milliseconds


def rows(zpath: Path):
    with zipfile.ZipFile(zpath) as z:
        for member in z.namelist():
            with z.open(member) as f:
                for rec in csv.reader(io.TextIOWrapper(f, "utf-8")):
                    if not rec or not rec[0].strip().isdigit():
                        continue  # header line in some archives
                    yield {"trade_id": int(rec[0]), "price": float(rec[1]), "qty": float(rec[2]), "quote_qty": float(rec[3]),
                           "ts": to_ns(int(rec[4])), "is_buyer_maker": rec[5].strip().lower() == "true"}


def line(symbol: str, r: dict) -> str:
    return (f"binance_trades,symbol={symbol} trade_id={r['trade_id']}i,price={r['price']!r},qty={r['qty']!r},"
            f"quote_qty={r['quote_qty']!r},is_buyer_maker={'t' if r['is_buyer_maker'] else 'f'} {r['ts']}")


def convert(symbol: str, zpath: Path, lp: Path) -> int:
    n = 0
    with open(lp, "w") as f:
        for r in rows(zpath):
            f.write(line(symbol, r) + "\n")
            n += 1
    return n


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--symbols", default="BTCUSDT")
    ap.add_argument("--start", default="2024-03-01")
    ap.add_argument("--days", type=int, default=1)
    ap.add_argument("--out", type=Path, default=ROOT / "data" / "binance")
    ap.add_argument("--base-url", default=BASE_URL)
    ap.add_argument("--ingest", help="ChronoVault URL to load the converted lines into")
    a = ap.parse_args(argv)
    start = dt.date.fromisoformat(a.start)
    manifest = {"label": "REAL", "source": a.base_url, "files": []}
    s = requests.Session()
    for sym in a.symbols.split(","):
        for d in range(a.days):
            day = start + dt.timedelta(days=d)
            z = download_verified(sym, day, a.out, a.base_url, s)
            lp = z.with_suffix(".lp")
            n = convert(sym, z, lp)
            manifest["files"].append({"symbol": sym, "day": day.isoformat(), "zip": str(z), "sha256": hashlib.sha256(z.read_bytes()).hexdigest(),
                                      "rows": n, "lines": str(lp)})
            print(f"{sym} {day}: {n} trades, checksum verified")
            if a.ingest:
                sys.path.insert(0, str(ROOT / "clients" / "python"))
                from chronovault import ChronoVault

                db = ChronoVault(a.ingest, timeout=600)
                batch: list[str] = []
                with open(lp) as f:
                    for ln in f:
                        batch.append(ln.rstrip("\n"))
                        if len(batch) == 50_000:
                            db.write(batch)
                            batch.clear()
                if batch:
                    db.write(batch)
    a.out.mkdir(parents=True, exist_ok=True)
    (a.out / "manifest.json").write_text(json.dumps(manifest, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
