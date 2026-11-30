// Small dependency-free SVG charts. Values are passed in from result files; nothing is computed here but layout.

const W = 760;

function ticks(max, log) {
  if (log) {
    const out = [];
    for (let e = Math.floor(Math.log10(max.min)); e <= Math.ceil(Math.log10(max.max)); e++) out.push(10 ** e);
    return out;
  }
  const step = 10 ** Math.floor(Math.log10(max / 4 || 1));
  const nice = [1, 2, 5, 10].map((m) => m * step).find((s) => max / s <= 5) || step * 10;
  const out = [];
  for (let v = 0; v <= max + 1e-9; v += nice) out.push(v);
  return out;
}

const fmtTick = (v) => (v >= 1000 ? `${v / 1000}k` : v >= 1 ? `${+v.toFixed(2)}` : `${+v.toPrecision(2)}`);

/** groups: [{label, values: [number|null per series]}], series: [{label, color}] */
export function GroupedBars({ groups, series, unit = "", log = false, height = 300 }) {
  const all = groups.flatMap((g) => g.values).filter((v) => v != null && v > 0);
  if (!all.length) return null;
  const pad = { l: 56, r: 12, t: 26, b: 46 };
  const ih = height - pad.t - pad.b;
  const iw = W - pad.l - pad.r;
  const lo = log ? 10 ** Math.floor(Math.log10(Math.min(...all))) : 0;
  const hi = log ? 10 ** Math.ceil(Math.log10(Math.max(...all))) : Math.max(...all) * 1.1;
  const y = (v) => (log ? ih - ((Math.log10(v) - Math.log10(lo)) / (Math.log10(hi) - Math.log10(lo))) * ih : ih - (v / hi) * ih);
  const gw = iw / groups.length;
  const bw = Math.min(26, (gw * 0.8) / series.length);
  const tk = log ? ticks({ min: lo, max: hi }, true) : ticks(hi, false);
  return (
    <svg viewBox={`0 0 ${W} ${height}`} width="100%" role="img" aria-label={`bar chart, ${unit}`}>
      <g transform={`translate(${pad.l},${pad.t})`}>
        {tk.map((t) => (
          <g key={t}>
            <line x1={0} x2={iw} y1={y(t)} y2={y(t)} stroke="var(--line)" />
            <text x={-8} y={y(t) + 4} textAnchor="end">{fmtTick(t)}</text>
          </g>
        ))}
        <text x={-44} y={-14}>{unit}{log ? " (log)" : ""}</text>
        {groups.map((g, gi) => {
          const x0 = gi * gw + (gw - bw * series.length) / 2;
          return (
            <g key={g.label}>
              {g.values.map((v, si) =>
                v != null && v > 0 ? (
                  <rect key={si} x={x0 + si * bw} y={y(v)} width={bw - 3} height={ih - y(v)} rx={2} fill={series[si].color}>
                    <title>{`${series[si].label} · ${g.label}: ${v} ${unit}`}</title>
                  </rect>
                ) : null
              )}
              <text x={gi * gw + gw / 2} y={ih + 18} textAnchor="middle" className="lbl">{g.label}</text>
            </g>
          );
        })}
      </g>
    </svg>
  );
}

/** rows: [{label, value, note}] — horizontal bars with a reference line at `baseline` (e.g. 1x). */
export function HBars({ rows, baseline = null, unit = "", color = "var(--s1)", altColor = "var(--bad)" }) {
  if (!rows.length) return null;
  const rh = 30;
  const pad = { l: 200, r: 70, t: 6, b: 6 };
  const height = pad.t + pad.b + rows.length * rh;
  const iw = W - pad.l - pad.r;
  const max = Math.max(...rows.map((r) => r.value), baseline || 0) * 1.05;
  const x = (v) => (v / max) * iw;
  return (
    <svg viewBox={`0 0 ${W} ${height}`} width="100%" role="img" aria-label="horizontal bar chart">
      <g transform={`translate(${pad.l},${pad.t})`}>
        {rows.map((r, i) => (
          <g key={r.label} transform={`translate(0,${i * rh})`}>
            <text x={-10} y={rh / 2 + 4} textAnchor="end" className="lbl">{r.label}</text>
            <rect x={0} y={6} width={Math.max(1, x(r.value))} height={rh - 12} rx={3} fill={baseline != null && r.value < baseline ? altColor : color}>
              <title>{`${r.label}: ${r.value}${unit}`}</title>
            </rect>
            <text x={x(r.value) + 6} y={rh / 2 + 4} className="lbl">{r.note ?? `${+r.value.toFixed(2)}${unit}`}</text>
          </g>
        ))}
        {baseline != null ? <line x1={x(baseline)} x2={x(baseline)} y1={0} y2={rows.length * rh} stroke="var(--muted)" strokeDasharray="4 3" /> : null}
      </g>
    </svg>
  );
}
