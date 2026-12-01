"""Assembles output/: a showcase of everything the pipeline produced.

  output/session/   a scripted SQL session run against a fresh server (transcript .txt + terminal-style .png)
  output/results/   benchmark, quality, demo and differential result files (copied, unchanged)
  output/figures/   charts rendered by scripts/figures.py
  output/dashboard/ full-page dashboard screenshots (scripts/capture_dashboard.py)
  output/logs/      run logs passed with --log (local paths replaced by placeholders)
  output/README.md  index of the above

Every value shown comes from these runs; the session data is a handful of hand-written SYNTHETIC rows.
"""

from __future__ import annotations

import argparse
import json
import re
import shutil
import sys
from datetime import datetime, timezone
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "output"
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "clients" / "python"))

from chronovault import ChronoVault  # noqa: E402
from chronovault.verify import verify_proof  # noqa: E402
from datasets.server import running_server  # noqa: E402

SESSION = [
    ("Create a keyed trades table (SYNTHETIC symbols)",
     "CREATE TABLE trades (symbol SYMBOL, trade_id LONG, price DOUBLE, size DOUBLE, side VARCHAR) KEY(symbol, trade_id)"),
    ("Load the day's prints",
     "INSERT INTO trades VALUES "
     "('SYN01', 1, 101.25, 300, 'buy', '2024-03-01T14:30:00Z'), ('SYN01', 2, 101.30, 100, 'sell', '2024-03-01T14:30:05Z'), "
     "('SYN01', 3, 101.10, 200, 'buy', '2024-03-01T14:31:10Z'), ('SYN02', 4, 48.02, 500, 'sell', '2024-03-01T14:30:02Z'), "
     "('SYN02', 5, 48.90, 50, 'buy', '2024-03-01T14:30:40Z'), ('SYN02', 6, 48.05, 400, 'sell', '2024-03-01T14:31:30Z')"),
    ("Freeze what we know right now", "CREATE SNAPSHOT before_fix"),
    ("The vendor restates trade 3 ...",
     "INSERT INTO trades CORRECTION VENDOR_RESTATEMENT 'reprinted at prevailing price' "
     "VALUES ('SYN01', 3, 101.15, 200, 'buy', '2024-03-01T14:31:10Z')"),
    ("... and busts trade 5", "RETRACT FROM trades KEY ('SYN02', 5) REASON BUSTED_TRADE 'erroneous print'"),
    ("Latest view", "SELECT symbol, trade_id, price, size FROM trades ORDER BY trade_id"),
    ("Exactly what was known before the fix", "SELECT symbol, trade_id, price, size FROM trades AS OF KNOWLEDGE '{K1}' ORDER BY trade_id"),
    ("Every version of the touched rows",
     "SELECT trade_id, price, known_from, known_to, _op FROM trades VERSIONS BETWEEN 0 AND 9223372036854775806 "
     "WHERE trade_id IN (3, 5) ORDER BY trade_id, known_from"),
    ("Why history changed", "SELECT kind, reason_code, note, rows FROM corrections_log"),
    ("One-minute bars", "SELECT valid_ts, symbol, first(price), max(price), min(price), last(price), sum(size) "
     "FROM trades SAMPLE BY 1m ORDER BY valid_ts, symbol"),
    ("Query plan", "EXPLAIN SELECT avg(price) FROM trades WHERE symbol = 'SYN01' AND valid_ts >= '2024-03-01T14:30:00Z'"),
    ("Re-hash every partition and check the snapshot's Merkle root", "VERIFY SNAPSHOT '{SNAP}'"),
    ("Inclusion proof for one row", "PROVE ROW trades ('SYN01', 1)"),
]


def short(v, width: int = 40) -> str:
    s = "NULL" if v is None else str(v)
    return s if len(s) <= width else s[: width - 1] + "…"


def table(cols: list[str], rows: list[list]) -> list[str]:
    """psql-style aligned table (plain ASCII, renders cleanly in any font)."""
    cells = [[short(c) for c in cols]] + [[short(v) for v in r] for r in rows]
    w = [max(len(r[i]) for r in cells) for i in range(len(cols))]
    num = [bool(rows) and all(isinstance(r[i], (int, float)) or r[i] is None for r in rows) for i in range(len(cols))]

    def line(r, header=False):
        return " " + " | ".join(c.center(w[i]) if header else c.rjust(w[i]) if num[i] else c.ljust(w[i])
                                for i, c in enumerate(r))

    return [line(cells[0], True), "-" + "-+-".join("-" * x for x in w) + "-", *map(line, cells[1:]),
            f"({len(rows)} row{'s' if len(rows) != 1 else ''})"]


def render_result(r) -> list[str]:
    if r.columns and r.rows is not None and (r.rows or not r.result):
        return table([c["name"] for c in r.columns], r.rows)
    if r.plan:
        return r.plan.rstrip().splitlines() if isinstance(r.plan, str) else json.dumps(r.plan, indent=1).splitlines()
    res = r.result if isinstance(r.result, dict) else {}
    if "txn" in res:
        return [f"OK  txn {res['txn']}  rows {res['rows']}  known_from {res['known_from']}  "
                f"batch_hash {res['batch_hash'][:16]}…"]
    if "db_root" in res and "name" in res:
        return [f"SNAPSHOT {res['name']}  hash {res['hash'][:16]}…  db_root {res['db_root'][:16]}…  k {res['k']}"]
    if "recomputed_hash" in res:
        out = [f"{res['status']}  snapshot {res['snapshot']}: recomputed hash {res['recomputed_hash'][:16]}… "
               f"== stored {res['hash'][:16]}…"]
        for t in res.get("tables", []):
            for pt in t.get("partitions", []):
                out.append(f"{pt['status']}  {t['table']}/{pt['partition']}: Merkle root {pt['actual_root'][:16]}… "
                           f"(expected {pt['expected_root'][:16]}…), {len(pt.get('mismatched_chunks', []))} bad chunks")
        return out
    if "chunks" in res and "partition_proof" in res:
        return [f"proof for {res['table']} key {tuple(res['key'])}: partition {res['partition']}, "
                f"{len(res['chunks'])} column chunks, {len(res['partition_proof'].get('path', []))}+"
                f"{len(res['table_proof'].get('path', []))} Merkle path nodes",
                f"  db_root {res['db_root'][:16]}…  snapshot_hash {res['snapshot_hash'][:16]}…  "
                f"({len(json.dumps(res)):,} bytes, saved to session/proof.json)"]
    if r.result is not None:
        js = json.dumps(r.result, indent=2, default=str)
        js = re.sub(r'"([0-9a-f]{20})[0-9a-f]{20,}"', r'"\1…"', js)  # keep hashes readable
        lines = js.splitlines()
        return lines if len(lines) <= 24 else lines[:22] + [f"  … ({len(lines) - 22} more lines)", lines[-1]]
    return [r.message or "ok"]


def run_session() -> list[tuple[str, str, list[str]]]:
    out = []
    with running_server() as srv:
        db = ChronoVault(srv["url"])
        k1 = snap = None
        for note, sql in SESSION:
            sql = sql.replace("{K1}", str(k1)).replace("{SNAP}", str(snap))
            r = db.query(sql)
            if sql.startswith("VERIFY"):
                (OUT / "session" / "verify.json").write_text(json.dumps(r.result, indent=2))
            if sql.startswith("PROVE"):
                (OUT / "session" / "proof.json").write_text(json.dumps(r.result, indent=2))
                v = verify_proof(r.result)
                vals = ", ".join(f"{k}={v['values'][k]}" for k in ("symbol", "trade_id", "price", "size"))
                out.append((note, sql, render_result(r) + [f"Time: {r.elapsed_ms:.1f} ms"]))
                out.append(("Check it offline with the independent Python verifier (recomputes every BLAKE3 hash)",
                            ">>> chronovault.verify.verify_proof(proof)",
                            [f"{v['status']}  {v['table']}/{v['partition']}  {v['chunks_checked']} chunks checked  "
                             f"snapshot_hash {v['snapshot_hash'][:16]}…", f"  row: {vals}"]))
                continue
            if sql.startswith("CREATE SNAPSHOT"):
                k1 = db.query("SELECT max(known_from) FROM trades").scalar()
                snap = (r.result or {}).get("hash") or (r.result or {}).get("snapshot_hash")
            out.append((note, sql, render_result(r) + [f"Time: {r.elapsed_ms:.1f} ms"]))
    return out


def wrap_sql(sql: str, width: int = 96) -> list[str]:
    words, lines, cur = sql.split(" "), [], ""
    for w in words:
        if cur and len(cur) + 1 + len(w) > width:
            lines.append(cur)
            cur = w
        else:
            cur = f"{cur} {w}" if cur else w
    return lines + [cur]


def to_lines(steps, compact: bool = False) -> list[tuple[str, str]]:
    """(kind, text) lines; compact (for images) cuts long JSON results and wraps long lines."""
    lines: list[tuple[str, str]] = []
    for note, sql, res in steps:
        lines.append(("note", f"-- {note}"))
        parts = wrap_sql(sql)
        for i, s in enumerate(parts):
            if sql.startswith(">>>"):
                lines.append(("sql", s))
                continue
            lines.append(("sql", ("chronovault> " if i == 0 else " " * 13) + s.strip() + (";" if i == len(parts) - 1 else "")))
        out = res
        if compact and out and out[0] == "{" and len(out) > 10:
            out = out[:8] + ["  …", *[x for x in out if x.startswith("Time:")]]
        for x in out:
            while compact and len(x) > 110:
                cut = x.rfind(" ", 0, 110)
                cut = cut if cut > 40 else 110
                lines.append(("out", x[:cut]))
                x = "      " + x[cut:].lstrip()
            lines.append(("out", x))
        lines.append(("out", ""))
    return lines


def write_transcript(steps, path: Path) -> None:
    head = ["ChronoVault SQL session (SYNTHETIC data), run by scripts/collect_output.py against a fresh server",
            f"Generated {datetime.now(timezone.utc).isoformat(timespec='seconds')}", ""]
    path.write_text("\n".join(head + [t for _, t in to_lines(steps)]) + "\n")


def font(size: int):
    for f in ("/System/Library/Fonts/Menlo.ttc", "/System/Library/Fonts/SFNSMono.ttf",
              "/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf"):
        if Path(f).exists():
            return ImageFont.truetype(f, size)
    return ImageFont.load_default()


def render_png(lines: list[tuple[str, str]], path: Path, title: str) -> None:
    """A terminal-style picture of the transcript (2x scale)."""
    s = 2
    f = font(13 * s)
    lh, pad, bar = 19 * s, 22 * s, 34 * s
    cw = f.getlength("M")
    width = int(max(f.getlength(t) for _, t in lines) + 2 * pad)
    width = max(width, int(100 * cw + 2 * pad))
    height = bar + pad + lh * len(lines) + pad
    colors = {"note": "#7f8ea3", "sql": "#e6edf3", "out": "#a9b7c6"}
    im = Image.new("RGB", (width, height), "#0d1117")
    d = ImageDraw.Draw(im)
    d.rectangle([0, 0, width, bar], fill="#161b22")
    for i, c in enumerate(("#ff5f57", "#febc2e", "#28c840")):
        x = pad + i * 20 * s
        d.ellipse([x, bar // 2 - 6 * s, x + 12 * s, bar // 2 + 6 * s], fill=c)
    d.text((width // 2, bar // 2), title, fill="#7f8ea3", font=font(12 * s), anchor="mm")
    y = bar + pad
    for kind, t in lines:
        if kind == "sql" and t.startswith(">>> "):
            d.text((pad, y), ">>>", fill="#d2a8ff", font=f)
            d.text((pad + f.getlength(">>> "), y), t[4:], fill=colors["sql"], font=f)
        elif kind == "sql" and t.startswith("chronovault> "):
            d.text((pad, y), "chronovault>", fill="#3fb950", font=f)
            d.text((pad + f.getlength("chronovault> "), y), t[13:], fill=colors["sql"], font=f)
        else:
            col = colors[kind]
            if kind == "out" and t.startswith("PASS"):
                col = "#3fb950"
            d.text((pad, y), t, fill=col, font=f)
        y += lh
    im.save(path, optimize=True)


def sanitize(text: str) -> str:
    text = text.replace(str(ROOT), "<repo>")
    text = re.sub(r"/(private/)?var/folders/[^\s:'\"]+", "<tmp>", text)
    text = re.sub(r"/private/tmp/[^\s:'\"]+", "<tmp>", text)
    return text.replace(str(Path.home()), "~")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--log", action="append", default=[], help="log file to include (paths are scrubbed)")
    ap.add_argument("--skip-session", action="store_true")
    a = ap.parse_args()
    for sub in ("session", "results", "figures", "logs"):
        (OUT / sub).mkdir(parents=True, exist_ok=True)

    if not a.skip_session:
        steps = run_session()
        write_transcript(steps, OUT / "session" / "sql_session.txt")
        lines = to_lines(steps, compact=True)
        cut = next(i for i, (k, t) in enumerate(lines) if t.startswith("-- One-minute bars"))
        render_png(lines[:cut], OUT / "session" / "sql_session_bitemporal.png", "chronovault sql — corrections, AS OF KNOWLEDGE, versions")
        render_png(lines[cut:], OUT / "session" / "sql_session_integrity.png", "chronovault sql — bars, EXPLAIN, VERIFY, PROVE")
        print("session: output/session/")

    for p in sorted((ROOT / "benchmarks" / "results").glob("*.json")):
        shutil.copy2(p, OUT / "results" / p.name)
    diff = ROOT / "engine" / "target" / "differential-report.json"
    if diff.exists():
        shutil.copy2(diff, OUT / "results" / "differential.json")
    for p in sorted((ROOT / "docs" / "figures").glob("*.png")):
        shutil.copy2(p, OUT / "figures" / p.name)
    for lg in a.log:
        p = Path(lg)
        (OUT / "logs" / p.name).write_text(sanitize(p.read_text(errors="replace")))

    write_index()
    print("output/ assembled")


def write_index() -> None:
    def rel(p: Path) -> str:
        return p.relative_to(OUT).as_posix()

    shots = sorted((OUT / "dashboard" / "light").glob("*.png"))
    md = ["# ChronoVault output", "",
          "Everything in this folder was produced by running the code in this repository (`make all PROFILE=small`, "
          "then `make showcase`). All data is **SYNTHETIC**.", "",
          "| Folder | Contents |", "|---|---|",
          "| [`session/`](session/) | A scripted SQL session against a fresh server: corrections, `AS OF KNOWLEDGE`, version history, `EXPLAIN`, `VERIFY`, row proofs |",
          "| [`dashboard/`](dashboard/) | Full-page screenshots of all seven dashboard pages, light and dark, plus a tour GIF |",
          "| [`figures/`](figures/) | Charts rendered from the result files |",
          "| [`results/`](results/) | Raw result JSON: end-to-end and JMH benchmarks, quality evaluation, backtest demo, differential test report, machine specs |",
          "| [`logs/`](logs/) | Console output of the pipeline run and the JMH run (local paths replaced by placeholders) |", "",
          "## SQL session", "", "![SQL session](session/sql_session_bitemporal.png)", "",
          "![SQL session](session/sql_session_integrity.png)", "", "Full transcript: [`session/sql_session.txt`](session/sql_session.txt)", "",
          "## Dashboard", ""]
    md += [f"### {p.stem[3:].replace('-', ' ').capitalize()}\n\n[light](dashboard/light/{p.name}) · [dark](dashboard/dark/{p.name})\n\n"
           f"<img src=\"{rel(p)}\" width=\"900\">\n" for p in shots]
    md += ["## Figures", ""] + [f"![{p.stem}](figures/{p.name})\n" for p in sorted((OUT / "figures").glob("*.png"))]
    md += ["## Files", ""] + [f"- [`{rel(p)}`]({rel(p)})" for p in sorted((OUT / "results").glob("*.json"))]
    md += [f"- [`{rel(p)}`]({rel(p)})" for p in sorted((OUT / "logs").glob("*")) if p.is_file()]
    (OUT / "README.md").write_text("\n".join(md) + "\n")


if __name__ == "__main__":
    main()
