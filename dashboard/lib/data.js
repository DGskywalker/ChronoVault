import fs from "node:fs";
import path from "node:path";

const DIR = path.join(process.cwd(), "public", "data");

/** Reads one exported result file at build time; null when it was not produced. */
export function load(name) {
  try {
    return JSON.parse(fs.readFileSync(path.join(DIR, name), "utf8"));
  } catch {
    return null;
  }
}

export function first(...names) {
  for (const n of names) {
    const v = load(n);
    if (v) return { name: n, data: v };
  }
  return { name: null, data: null };
}

export const e2e = () => first("e2e_full.json", "e2e_small.json", "e2e_tiny.json");
export const quality = () => first("quality_eval_full.json", "quality_eval_small.json", "quality_eval_tiny.json");

export function jmhScore(jmh, bench, params = {}) {
  if (!jmh) return null;
  const r = jmh.find(
    (r) => r.benchmark.endsWith(bench) && Object.entries(params).every(([k, v]) => r.params?.[k] === v)
  );
  return r ? r.primaryMetric : null;
}

export const fmt = (v, d = 2) =>
  v == null ? "n/a" : Number(v).toLocaleString("en-US", { maximumFractionDigits: d, minimumFractionDigits: 0 });
