import Link from "next/link";
import { load, e2e, quality, fmt } from "@/lib/data";
import { Stat } from "@/components/ui";

export default function Overview() {
  const diff = load("differential.json");
  const bt = load("backtest_demo.json");
  const q = quality().data;
  const e = e2e().data;
  const detected = q ? Object.values(q.results).reduce((a, r) => a + r.injected_detected, 0) : null;
  const injected = q ? Object.values(q.results).reduce((a, r) => a + r.injected, 0) : null;
  const ing = e?.results?.chronovault?.ingest;
  return (
    <main>
      <h1>ChronoVault <span className="badge">SYNTHETIC</span></h1>
      <p className="lede">
        A bitemporal, integrity-verified tick database. It keeps every version of every row along valid time and knowledge
        time, seals partitions into BLAKE3 Merkle trees, and lets a backtest be re-run exactly as of what was known on the day.
      </p>
      <div className="grid">
        <Stat k="Differential queries matching DuckDB" v={diff ? `${diff.passed} / ${diff.queries}` : "not run"} s={diff ? `${Object.keys(diff.categories).length} categories` : null} />
        <Stat k="Backtest reproduced after restatement" v={bt ? (bt.reproduced_exactly ? "exactly" : "NO") : "not run"} s={bt ? `${bt.restatement.busted} busts, ${bt.restatement.restated} restatements` : null} />
        <Stat k="Injected bad rows detected" v={q ? `${detected} / ${injected}` : "not run"} s={q ? `profile ${q.dataset.profile}` : null} />
        <Stat k="Line-protocol ingest (trades)" v={ing ? `${fmt(ing.trades.rows_per_sec, 0)} rows/s` : "not run"} s={e ? `${fmt(e.trades, 0)} rows, one TCP connection` : null} />
      </div>
      <h2>Pages</h2>
      <table className="tbl">
        <tbody>
          <tr><td><Link href="/benchmarks/">End to end</Link></td><td>Six analytical queries against DuckDB, SQLite and pandas; ingest; cold-tier restore</td></tr>
          <tr><td><Link href="/jmh/">Micro-benchmarks</Link></td><td>JMH: each optimisation switched off and on</td></tr>
          <tr><td><Link href="/quality/">Data quality</Link></td><td>Precision and recall of the rule engine against labelled corruption</td></tr>
          <tr><td><Link href="/bitemporal/">Bitemporal</Link></td><td>The reproducible-backtest demo and a row's version history</td></tr>
          <tr><td><Link href="/integrity/">Correctness</Link></td><td>Differential testing and Merkle inclusion proofs</td></tr>
          <tr><td><Link href="/methodology/">Methodology</Link></td><td>Machine, versions and how each number was produced</td></tr>
        </tbody>
      </table>
    </main>
  );
}
