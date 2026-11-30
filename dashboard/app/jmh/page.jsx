import { load, jmhScore, fmt } from "@/lib/data";
import { HBars } from "@/components/charts";
import { Missing, Source } from "@/components/ui";

export const metadata = { title: "Micro-benchmarks · ChronoVault" };

const PAIRS = [
  ["Scan sum/min/max (2M)", ["ScanBench.sumCount", { simd: "false" }], ["ScanBench.sumCount", { simd: "true" }], "scalar", "Vector API"],
  ["Filter + count (2M)", ["ScanBench.filterCount", { simd: "false" }], ["ScanBench.filterCount", { simd: "true" }], "scalar", "Vector API"],
  ["GROUP BY symbol (2M)", ["ScanBench.groupBySymbol", { simd: "false" }], ["ScanBench.groupBySymbol", { simd: "true" }], "scalar", "Vector API"],
  ["SAMPLE BY 1m OHLC (2M)", ["ScanBench.ohlc1m", { simd: "false" }], ["ScanBench.ohlc1m", { simd: "true" }], "scalar", "Vector API"],
  ["Compound filter", ["PlannerBench.jitFilter", { feature: "off" }], ["PlannerBench.jitFilter", { feature: "on" }], "interpreted", "ASM JIT"],
  ["Single-symbol query", ["PlannerBench.symbolIndex", { feature: "off" }], ["PlannerBench.symbolIndex", { feature: "on" }], "full scan", "symbol index"],
  ["ASOF JOIN + agg", ["AsofBench.asofJoinAgg", { algorithm: "keyed" }], ["AsofBench.asofJoinAgg", { algorithm: "merge" }], "keyed", "merge"],
  ["Sum kernel (4k)", ["KernelBench.sumScalar"], ["KernelBench.sumVector"], "scalar", "Vector API"],
  ["Filter kernel (4k)", ["KernelBench.filterScalar"], ["KernelBench.filterVector"], "scalar", "Vector API"],
  ["Radix sort 1M keys", ["KernelBench.radixSortJava1M"], ["KernelBench.radixSortNative1M"], "Java", "C++ (FFM)"],
  ["BLAKE3 16 KiB", ["KernelBench.blake3Java16k"], ["KernelBench.blake3Native16k"], "Java", "C++ (FFM)"],
  ["BLAKE3 1 MiB", ["KernelBench.blake3Java1M"], ["KernelBench.blake3Native1M"], "Java", "C++ (FFM)"],
];

const s = (m) => `${fmt(m.score, 3)} ± ${fmt(m.scoreError, 2)} ${m.scoreUnit}`;

export default function Jmh() {
  const jmh = load("jmh.json");
  if (!jmh) return (<main><h1>Micro-benchmarks</h1><Missing what="The JMH suite" how="scripts/run_jmh.sh" /></main>);
  const rows = PAIRS.map(([label, b, o, bl, ol]) => ({ label, bl, ol, b: jmhScore(jmh, ...b), o: jmhScore(jmh, ...o) })).filter((r) => r.b && r.o);
  return (
    <main>
      <h1>Micro-benchmarks <span className="badge">SYNTHETIC</span></h1>
      <p className="lede">
        JMH 1.37, average time per operation. Each row switches one optimisation off and on with everything else fixed. Bars show
        baseline time divided by optimised time, so values above 1 mean the optimisation is faster; values below 1 are shown as measured.
      </p>
      <div className="card"><HBars rows={rows.map((r) => ({ label: r.label, value: r.b.score / r.o.score, note: `${(r.b.score / r.o.score).toFixed(2)}x` }))} baseline={1} /></div>
      <h2>Scores (± 99.9% CI)</h2>
      <div className="scroll card">
        <table className="tbl">
          <thead><tr><th>Workload</th><th>Baseline</th><th>Optimised</th><th className="n">Speedup</th></tr></thead>
          <tbody>
            {rows.map((r) => (
              <tr key={r.label}>
                <td>{r.label}</td><td>{r.bl}: {s(r.b)}</td><td>{r.ol}: {s(r.o)}</td>
                <td className={"n " + (r.b.score >= r.o.score ? "good" : "bad")}>{(r.b.score / r.o.score).toFixed(2)}x</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <Source file="jmh.json" />
    </main>
  );
}
