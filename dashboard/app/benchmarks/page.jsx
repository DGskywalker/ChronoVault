import { e2e, fmt } from "@/lib/data";
import { GroupedBars } from "@/components/charts";
import { Legend, Missing, Source } from "@/components/ui";

export const metadata = { title: "End to end · ChronoVault" };

const Q = [
  ["q1_filter_agg", "filter + agg"],
  ["q2_group_by", "group by"],
  ["q3_ohlc_1m", "OHLC 1m"],
  ["q4_latest_by_symbol", "latest/symbol"],
  ["q5_asof_join", "ASOF join"],
  ["q6_time_range", "time range"],
];
const COLORS = { chronovault: "var(--s1)", duckdb: "var(--s2)", sqlite: "var(--s3)", pandas: "var(--s4)" };

export default function Benchmarks() {
  const { name, data: e } = e2e();
  if (!e) return (<main><h1>End to end</h1><Missing what="The end-to-end comparison" how="make bench" /></main>);
  const engines = Object.keys(e.results);
  const series = engines.map((x) => ({ label: x, color: COLORS[x] }));
  const groups = Q.map(([k, label]) => ({ label, values: engines.map((x) => e.results[x][k]?.median_ms ?? null) }));
  const ing = e.results.chronovault.ingest;
  const c = e.results.chronovault.cold_tier;
  return (
    <main>
      <h1>End to end <span className="badge">SYNTHETIC</span></h1>
      <p className="lede">
        {fmt(e.trades, 0)} trades and {fmt(e.quotes, 0)} quotes over {e.symbols} symbols, profile <code>{e.profile}</code>, median of {e.runs} runs.
        ChronoVault is timed from the Python client over HTTP, including JSON encoding; DuckDB, SQLite and pandas run in process.
      </p>
      <Legend items={series.map((s) => [s.label, s.color])} />
      <div className="card"><GroupedBars groups={groups} series={series} unit="ms" log /></div>
      <h2>Medians (ms)</h2>
      <div className="scroll card">
        <table className="tbl">
          <thead><tr><th>Query</th>{engines.map((x) => <th key={x} className="n">{x}</th>)}<th>Agrees with DuckDB</th></tr></thead>
          <tbody>
            {Q.map(([k]) => {
              const a = e.agreement_vs_duckdb?.[k] || {};
              const ok = Object.values(a).every(Boolean);
              return (
                <tr key={k}>
                  <td><code>{k}</code></td>
                  {engines.map((x) => <td key={x} className="n">{fmt(e.results[x][k]?.median_ms, 2)}</td>)}
                  <td className={ok ? "good" : "bad"}>{ok ? "yes" : "NO: " + Object.entries(a).filter(([, v]) => !v).map(([n]) => n).join(", ")}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      <h2>Ingest over the TCP line protocol</h2>
      <div className="grid">
        {Object.entries(ing).map(([t, r]) => (
          <div className="card stat" key={t}>
            <div className="k">{t}</div><div className="v">{fmt(r.rows_per_sec, 0)} rows/s</div>
            <div className="s">{fmt(r.rows, 0)} rows, {fmt(r.bytes / 1048576, 1)} MiB in {fmt(r.seconds, 2)} s, until visible to queries</div>
          </div>
        ))}
      </div>
      <h2>Cold tier</h2>
      <div className="grid">
        <div className="card stat"><div className="k">Hot query</div><div className="v">{fmt(c.hot_median_ms, 2)} ms</div><div className="s">median</div></div>
        <div className="card stat"><div className="k">First query after eviction</div><div className="v">{fmt(c.cold_first_query_ms, 1)} ms</div><div className="s">restore from Parquet + Merkle re-verify</div></div>
        <div className="card stat"><div className="k">After restore</div><div className="v">{fmt(c.after_restore_median_ms, 2)} ms</div><div className="s">median</div></div>
        <div className="card stat"><div className="k">Exported partition</div><div className="v">{fmt(c.partition_rows, 0)} rows</div><div className="s">{fmt(c.parquet_bytes / 1048576, 1)} MiB Parquet in {fmt(c.export_ms, 0)} ms ({c.store} store)</div></div>
      </div>
      <Source file={name} />
    </main>
  );
}
