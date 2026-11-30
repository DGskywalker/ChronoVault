import { quality, fmt } from "@/lib/data";
import { GroupedBars } from "@/components/charts";
import { Legend, Missing, Source } from "@/components/ui";

export const metadata = { title: "Data quality · ChronoVault" };

export default function Quality() {
  const { name, data: q } = quality();
  if (!q) return (<main><h1>Data quality</h1><Missing what="The quality evaluation" how="make quality" /></main>);
  return (
    <main>
      <h1>Data quality <span className="badge">SYNTHETIC</span></h1>
      <p className="lede">
        The generator injects ten kinds of corruption and labels every affected row. The data is ingested through the normal
        line-protocol path with the rule engine on, and each rule's flags are compared with the labels. Profile <code>{q.dataset.profile}</code>,
        seed {q.dataset.seed}, {fmt(q.dataset.quotes, 0)} quotes and {fmt(q.dataset.trades, 0)} trades.
      </p>
      {Object.entries(q.results).map(([t, r]) => {
        const rules = Object.entries(r.rules).filter(([, m]) => m.positives > 0 || m.flagged > 0);
        return (
          <section key={t}>
            <h2><code>{t}</code></h2>
            <div className="grid">
              <div className="card stat"><div className="k">Injected rows detected</div><div className="v">{r.injected_detected} / {r.injected}</div></div>
              <div className="card stat"><div className="k">Clean rows flagged</div><div className="v">{r.clean_flagged}</div><div className="s">false alarm rate {fmt(r.false_alarm_rate, 6)}</div></div>
              <div className="card stat"><div className="k">Quarantined</div><div className="v">{fmt(r.quarantined_rows, 0)}</div><div className="s">accepted {fmt(r.accepted_rows, 0)}</div></div>
            </div>
            <Legend items={[["precision", "var(--s1)"], ["recall", "var(--s2)"]]} />
            <div className="card">
              <GroupedBars height={240} unit="" series={[{ label: "precision", color: "var(--s1)" }, { label: "recall", color: "var(--s2)" }]}
                groups={rules.map(([rule, m]) => ({ label: rule, values: [m.precision, m.recall] }))} />
            </div>
            <div className="scroll card" style={{ marginTop: 12 }}>
              <table className="tbl">
                <thead><tr><th>Rule</th><th className="n">Labelled</th><th className="n">Flagged</th><th className="n">TP</th><th className="n">FN</th><th className="n">FP</th><th className="n">Precision</th><th className="n">Recall</th></tr></thead>
                <tbody>
                  {rules.map(([rule, m]) => (
                    <tr key={rule}>
                      <td><code>{rule}</code></td><td className="n">{m.positives}</td><td className="n">{m.flagged}</td><td className="n">{m.tp}</td>
                      <td className="n">{m.fn}</td><td className="n">{m.fp}</td><td className="n">{fmt(m.precision, 4)}</td><td className="n">{fmt(m.recall, 4)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </section>
        );
      })}
      <Source file={name} />
    </main>
  );
}
