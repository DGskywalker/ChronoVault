import { load, fmt } from "@/lib/data";
import { HBars } from "@/components/charts";
import { Missing, Source } from "@/components/ui";

export const metadata = { title: "Bitemporal · ChronoVault" };

export default function Bitemporal() {
  const b = load("backtest_demo.json");
  if (!b) return (<main><h1>Bitemporal</h1><Missing what="The reproducible-backtest demo" how="make demo" /></main>);
  const runs = [
    ["Original run", b.backtest_original],
    ["Re-run on latest data", b.backtest_latest_after_restatement],
    ["Re-run AS OF KNOWLEDGE snapshot", b.backtest_as_of_original_knowledge],
  ];
  const v = b.sample_row.versions;
  return (
    <main>
      <h1>Bitemporal <span className="badge">SYNTHETIC</span></h1>
      <p className="lede">
        <code>demos/reproducible_backtest.py</code> runs a strategy over {fmt(b.dataset.trades, 0)} trades and takes snapshot
        <code> {b.snapshot.name}</code>. It then busts {b.restatement.busted} trades and restates {b.restatement.restated}, as a vendor
        would, and runs the same code twice more: once on the latest data and once <code>AS OF KNOWLEDGE</code> the snapshot.
      </p>
      <div className="grid">
        <div className="card stat"><div className="k">Reproduced exactly</div><div className={"v " + (b.reproduced_exactly ? "good" : "bad")}>{String(b.reproduced_exactly)}</div><div className="s">same bars SHA-256 and PnL</div></div>
        <div className="card stat"><div className="k">History changed</div><div className="v">{String(b.history_changed)}</div><div className="s">the latest re-run differs</div></div>
        <div className="card stat"><div className="k">Snapshot verify</div><div className="v">{b.snapshot.verify_status}</div><div className="s mono">{b.snapshot.hash.slice(0, 24)}…</div></div>
      </div>
      <h2>PnL of the three runs</h2>
      <div className="card">
        <HBars rows={runs.map(([label, r]) => ({ label, value: Math.abs(r.pnl), note: fmt(r.pnl, 4) }))} />
        <p className="note">Bar length is the absolute PnL; the label is the signed value.</p>
      </div>
      <div className="scroll card" style={{ marginTop: 12 }}>
        <table className="tbl">
          <thead><tr><th>Run</th><th className="n">Bars</th><th className="n">Position changes</th><th className="n">PnL</th><th>Bars SHA-256</th></tr></thead>
          <tbody>
            {runs.map(([label, r]) => (
              <tr key={label}><td>{label}</td><td className="n">{fmt(r.bars, 0)}</td><td className="n">{fmt(r.position_changes, 0)}</td><td className="n">{fmt(r.pnl, 4)}</td><td className="mono">{r.bars_sha256.slice(0, 20)}…</td></tr>
            ))}
          </tbody>
        </table>
      </div>
      <h2>Version history of one restated trade</h2>
      <p className="note">Key <code>{b.sample_row.key.join(" / ")}</code>. The old version is closed (<code>known_to</code> set) rather than overwritten.</p>
      <div className="scroll card">
        <table className="tbl">
          <thead><tr><th>trade_id</th><th className="n">price</th><th>known_from</th><th>known_to</th></tr></thead>
          <tbody>
            {v.map((r, i) => (
              <tr key={i}><td>{r[0]}</td><td className="n">{r[1]}</td><td className="mono">{r[2]}</td><td className="mono">{r[3] ?? "open"}</td></tr>
            ))}
          </tbody>
        </table>
      </div>
      <h2>Corrections log</h2>
      <div className="scroll card">
        <table className="tbl">
          <thead><tr><th>Kind</th><th>Reason</th><th className="n">Rows</th></tr></thead>
          <tbody>{b.restatement.corrections_log.map((r, i) => <tr key={i}><td>{r[0]}</td><td><code>{r[1]}</code></td><td className="n">{r[2]}</td></tr>)}</tbody>
        </table>
      </div>
      <Source file="backtest_demo.json" />
    </main>
  );
}
