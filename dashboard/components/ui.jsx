export function Stat({ k, v, s }) {
  return (
    <div className="card stat">
      <div className="k">{k}</div>
      <div className="v">{v}</div>
      {s ? <div className="s">{s}</div> : null}
    </div>
  );
}

export function Missing({ what, how }) {
  return (
    <p className="missing">
      {what} has not been measured in this build. Produce it with <code>{how}</code>, then rebuild the dashboard.
    </p>
  );
}

export function Source({ file }) {
  return <p className="note">Source: <code>benchmarks/results/{file}</code></p>;
}

export function Legend({ items }) {
  return (
    <div className="legend">
      {items.map(([label, color]) => (
        <span key={label}><i style={{ background: color }} />{label}</span>
      ))}
    </div>
  );
}
