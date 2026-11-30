import { load } from "@/lib/data";
import { HBars } from "@/components/charts";
import { Missing } from "@/components/ui";

export const metadata = { title: "Correctness · ChronoVault" };

export default function Integrity() {
  const d = load("differential.json");
  const b = load("backtest_demo.json");
  const proof = b?.sample_row?.proof_at_k1;
  return (
    <main>
      <h1>Correctness <span className="badge">SYNTHETIC</span></h1>
      <p className="lede">
        Two independent checks: SQL answers are compared with DuckDB on generated queries, and row-level Merkle inclusion
        proofs are checked by a verifier in the Python client that recomputes BLAKE3 hashes itself and does not trust the server.
      </p>
      <h2>Differential testing</h2>
      {d ? (
        <>
          <div className="grid">
            <div className="card stat"><div className="k">Queries matching {d.reference}</div><div className={"v " + (d.passed === d.queries ? "good" : "bad")}>{d.passed} / {d.queries}</div></div>
            <div className="card stat"><div className="k">Categories</div><div className="v">{Object.keys(d.categories).length}</div></div>
            <div className="card stat"><div className="k">Failures</div><div className="v">{d.failures.length}</div></div>
          </div>
          <div className="card" style={{ marginTop: 12 }}>
            <HBars rows={Object.entries(d.categories).map(([k, [p, n]]) => ({ label: k, value: n, note: `${p}/${n}` }))} />
            <p className="note">Queries per category; the label shows passed/total.</p>
          </div>
          <p className="note">Source: <code>engine/target/differential-report.json</code> (written by <code>DifferentialTest</code>).</p>
        </>
      ) : (
        <Missing what="The differential report" how="make test" />
      )}
      <h2>Inclusion proof of a restated row</h2>
      {proof ? (
        <div className="card">
          <p>Status from the independent verifier: <strong className={proof.status === "PASS" ? "good" : "bad"}>{proof.status}</strong>, checked against snapshot hash <code>{b.snapshot.hash.slice(0, 24)}…</code></p>
          <div className="scroll">
            <table className="tbl"><tbody>
              {Object.entries(proof.values).map(([k, v]) => <tr key={k}><td><code>{k}</code></td><td className="mono">{String(v)}</td></tr>)}
            </tbody></table>
          </div>
          <p className="note">Source: <code>benchmarks/results/backtest_demo.json</code></p>
        </div>
      ) : (
        <Missing what="The proof sample" how="make demo" />
      )}
    </main>
  );
}
