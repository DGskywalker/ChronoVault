"""Loader tests against a local HTTP server serving fabricated archives (no network access)."""

import datetime as dt
import hashlib
import http.server
import io
import sys
import threading
import zipfile
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import binance  # noqa: E402

DAY = dt.date(2024, 3, 1)


def make_zip(rows: list[str]) -> bytes:
    b = io.BytesIO()
    with zipfile.ZipFile(b, "w") as z:
        z.writestr("BTCUSDT-trades-2024-03-01.csv", "\n".join(rows) + "\n")
    return b.getvalue()


@pytest.fixture
def archive(tmp_path):
    root = tmp_path / "www" / "BTCUSDT"
    root.mkdir(parents=True)
    data = make_zip(["id,price,qty,quote_qty,time,is_buyer_maker,is_best_match",
                     "1,62000.5,0.01,620.005,1709251200000,true,true",
                     "2,62001.0,0.5,31000.5,1735689600000123,false,true"])
    (root / "BTCUSDT-trades-2024-03-01.zip").write_bytes(data)
    (root / "BTCUSDT-trades-2024-03-01.zip.CHECKSUM").write_text(f"{hashlib.sha256(data).hexdigest()}  BTCUSDT-trades-2024-03-01.zip\n")

    handler = lambda *a, **k: http.server.SimpleHTTPRequestHandler(*a, directory=str(tmp_path / "www"), **k)  # noqa: E731
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    yield f"http://127.0.0.1:{srv.server_port}", root
    srv.shutdown()


def test_download_verify_convert(archive, tmp_path):
    base, _ = archive
    z = binance.download_verified("BTCUSDT", DAY, tmp_path / "out", base)
    assert z.exists()
    rows = list(binance.rows(z))
    assert [r["trade_id"] for r in rows] == [1, 2]
    assert rows[0]["ts"] == 1_709_251_200_000 * 1_000_000  # ms -> ns
    assert rows[1]["ts"] == 1_735_689_600_000_123 * 1_000  # us -> ns
    assert rows[0]["is_buyer_maker"] and not rows[1]["is_buyer_maker"]
    assert binance.line("BTCUSDT", rows[0]) == "binance_trades,symbol=BTCUSDT trade_id=1i,price=62000.5,qty=0.01,quote_qty=620.005,is_buyer_maker=t 1709251200000000000"
    # cached file is reused once its checksum matches
    assert binance.download_verified("BTCUSDT", DAY, tmp_path / "out", base) == z
    assert binance.main(["--base-url", base, "--out", str(tmp_path / "m"), "--start", "2024-03-01"]) == 0
    assert (tmp_path / "m" / "manifest.json").exists()


def test_checksum_mismatch_rejected(archive, tmp_path):
    base, root = archive
    (root / "BTCUSDT-trades-2024-03-01.zip.CHECKSUM").write_text("0" * 64 + "  BTCUSDT-trades-2024-03-01.zip\n")
    with pytest.raises(binance.ChecksumError, match="published"):
        binance.download_verified("BTCUSDT", DAY, tmp_path / "out", base)
    assert not (tmp_path / "out" / "BTCUSDT" / "BTCUSDT-trades-2024-03-01.zip").exists()


def test_checksum_parsing_and_errors(archive, tmp_path):
    assert binance.parse_checksum("ab" * 32 + " *f.zip", "f.zip") == "ab" * 32
    with pytest.raises(binance.ChecksumError):
        binance.parse_checksum("garbage", "f.zip")
    base, _ = archive
    with pytest.raises(RuntimeError, match="HTTP 404"):
        binance.download_verified("ETHUSDT", DAY, tmp_path / "out", base)
    assert binance.to_ns(1_709_251_200_000_000_000) == 1_709_251_200_000_000_000
