<div align="center">

<img src="docs/images/banner.svg" alt="ChronoVault" width="880">

### A bitemporal, integrity-verified tick database for market data

Every version of every row, along **valid time** and **knowledge time**, sealed into **BLAKE3 Merkle trees**.<br>
Re-run last year's backtest exactly as it was, even after the vendor rewrote history.

<p>
<img alt="Java 21" src="https://img.shields.io/badge/Java-21%20%C2%B7%20FFM%20%C2%B7%20Vector%20API-ED8B00?style=flat-square&logo=openjdk&logoColor=white">
<img alt="C++20" src="https://img.shields.io/badge/C%2B%2B20-kernels-00599C?style=flat-square&logo=cplusplus&logoColor=white">
<img alt="Python" src="https://img.shields.io/badge/Python-client-3776AB?style=flat-square&logo=python&logoColor=white">
<img alt="Next.js" src="https://img.shields.io/badge/Next.js-dashboard-000000?style=flat-square&logo=nextdotjs&logoColor=white">
<img alt="MIT" src="https://img.shields.io/badge/license-MIT-22c55e?style=flat-square">
</p>
<p>
<img alt="differential tests" src="https://img.shields.io/badge/differential%20vs%20DuckDB-419%2F419%20pass-16a34a?style=flat-square">
<img alt="Java coverage" src="https://img.shields.io/badge/Java%20coverage-87.2%25-16a34a?style=flat-square">
<img alt="Python coverage" src="https://img.shields.io/badge/Python%20coverage-98.9%25-16a34a?style=flat-square">
<img alt="data" src="https://img.shields.io/badge/data-SYNTHETIC-d97706?style=flat-square">
</p>

[**Highlights**](#highlights) · [**Showcase**](#showcase) · [**How it works**](#how-it-works) · [**Benchmarks**](#benchmarks) · [**Quick start**](#quick-start) · [**Output folder**](#output-folder)

</div>

---

> [!NOTE]
> Every figure, table and screenshot in this README comes from running the code in this repository, on the machine listed under [Benchmark machine](#benchmark-machine), using **SYNTHETIC** data from `datasets/synthetic.py`. `scripts/render_readme.py` renders them from the result files; none are typed by hand.

## Highlights

<table>
<tr>
<td align="center" width="25%">
<h2>419 / 419</h2>
generated SQL queries return the same answer as DuckDB 2.0.1
</td>
<td align="center" width="25%">
<h2>exact</h2>
backtest reproduced after 40 busts and 20 restatements
</td>
<td align="center" width="25%">
<h2>286 / 288</h2>
injected bad ticks caught by the quality rules
</td>
<td align="center" width="25%">
<h2>751k rows/s</h2>
line-protocol ingest of quotes over one TCP connection
</td>
</tr>
</table>

| Capability | What it does |
|---|---|
| **Bitemporal by design** | `known_from` / `known_to` on every row. `AS OF KNOWLEDGE`, `VERSIONS BETWEEN`, corrections and retractions that require a reason code, and an automatic `corrections_log` |
| **Tamper evident** | BLAKE3 Merkle tree per partition, named snapshots, row inclusion proofs that a separate Python verifier checks without trusting the server, and an Ed25519-signed, hash-chained commit log |
| **Built for ticks** | Columnar day partitions memory-mapped through FFM, out-of-order merge, `SAMPLE BY ... FILL`, `LATEST ON`, `ASOF JOIN`, `WINDOW JOIN`, finance functions |
| **Fast paths** | Vectorised 4096-row batches, SIMD kernels, symbol index, partition pruning, filters compiled to bytecode with ASM, C++20 radix sort and BLAKE3 through FFM |
| **Data quality** | Ten YAML-configured rules (crossed or locked quotes, outside NBBO, price jumps, stale quotes, burst duplicates, ...) with quarantine and per-row flags |
| **Cold tier** | Hand-written Parquet and S3 SigV4 client; evicted partitions are restored on first touch and checked against their sealed Merkle root |

## Showcase

<div align="center">
<img src="output/dashboard/tour.gif" width="860" alt="Dashboard tour">
<br><sub>The dashboard: a static Next.js site that renders only the result files. Click a page for the full-height capture.</sub>
</div>

<table>
<tr>
<td width="50%" align="center" valign="top">
<a href="output/dashboard/light/01-overview.png"><img src="output/dashboard/thumbs/01-overview.png" alt="Overview"></a>
<br><b>Overview</b><br><sub>full page: <a href="output/dashboard/light/01-overview.png">light</a> · <a href="output/dashboard/dark/01-overview.png">dark</a></sub>
</td>
<td width="50%" align="center" valign="top">
<a href="output/dashboard/light/02-end-to-end.png"><img src="output/dashboard/thumbs/02-end-to-end.png" alt="End to end"></a>
<br><b>End to end</b><br><sub>full page: <a href="output/dashboard/light/02-end-to-end.png">light</a> · <a href="output/dashboard/dark/02-end-to-end.png">dark</a></sub>
</td>
</tr>
<tr>
<td width="50%" align="center" valign="top">
<a href="output/dashboard/light/03-micro-benchmarks.png"><img src="output/dashboard/thumbs/03-micro-benchmarks.png" alt="Micro benchmarks"></a>
<br><b>Micro benchmarks</b><br><sub>full page: <a href="output/dashboard/light/03-micro-benchmarks.png">light</a> · <a href="output/dashboard/dark/03-micro-benchmarks.png">dark</a></sub>
</td>
<td width="50%" align="center" valign="top">
<a href="output/dashboard/light/04-data-quality.png"><img src="output/dashboard/thumbs/04-data-quality.png" alt="Data quality"></a>
<br><b>Data quality</b><br><sub>full page: <a href="output/dashboard/light/04-data-quality.png">light</a> · <a href="output/dashboard/dark/04-data-quality.png">dark</a></sub>
</td>
</tr>
<tr>
<td width="50%" align="center" valign="top">
<a href="output/dashboard/light/05-bitemporal.png"><img src="output/dashboard/thumbs/05-bitemporal.png" alt="Bitemporal"></a>
<br><b>Bitemporal</b><br><sub>full page: <a href="output/dashboard/light/05-bitemporal.png">light</a> · <a href="output/dashboard/dark/05-bitemporal.png">dark</a></sub>
</td>
<td width="50%" align="center" valign="top">
<a href="output/dashboard/light/06-correctness.png"><img src="output/dashboard/thumbs/06-correctness.png" alt="Correctness"></a>
<br><b>Correctness</b><br><sub>full page: <a href="output/dashboard/light/06-correctness.png">light</a> · <a href="output/dashboard/dark/06-correctness.png">dark</a></sub>
</td>
</tr>
<tr>
<td width="50%" align="center" valign="top">
<a href="output/dashboard/light/07-methodology.png"><img src="output/dashboard/thumbs/07-methodology.png" alt="Methodology"></a>
<br><b>Methodology</b><br><sub>full page: <a href="output/dashboard/light/07-methodology.png">light</a> · <a href="output/dashboard/dark/07-methodology.png">dark</a></sub>
</td>
<td width="50%"></td>
</tr>
</table>

### A session with the database

A trades table, a vendor restatement and a busted trade. The latest view changes, but `AS OF KNOWLEDGE` still returns exactly what was known before, and every superseded version is kept with the reason it changed.

<p align="center"><img src="output/session/sql_session_bitemporal.png" width="820" alt="SQL session: corrections, AS OF KNOWLEDGE and version history"></p>

<details>
<summary><b>Continued:</b> one-minute bars, the query plan, snapshot verification and an independently checked row proof</summary>
<br>
<p align="center"><img src="output/session/sql_session_integrity.png" width="820" alt="SQL session: SAMPLE BY, EXPLAIN, VERIFY, PROVE"></p>
</details>

Full transcript: [`output/session/sql_session.txt`](output/session/sql_session.txt)

### Reproducible backtests

`demos/reproducible_backtest.py` runs a strategy over 10,189 trades and takes the snapshot `before_restatement`. It then applies 40 trade busts and 20 vendor restatements, and runs the same code twice more.

| Run | Bars | PnL | Bars SHA-256 |
|---|---:|---:|---|
| Original | 1,474 | -113.7264 | `7cd11b67e0581c62…` |
| Re-run on the latest data | 1,474 | **-6.31** | `567834040a8655c4…` |
| Re-run `AS OF KNOWLEDGE` the snapshot | 1,474 | -113.7264 | `7cd11b67e0581c62…` |

<p align="center"><img src="docs/figures/backtest_reproducibility.png" width="640" alt="Backtest PnL before and after restatement"></p>

## How it works

```mermaid
flowchart TB
    subgraph IN[Ingest]
        ILP[TCP line protocol] --> Q[Quality rules]
        HTTP[HTTP /write] --> Q
        Q -->|accepted / flagged| WAL[(WAL)]
        Q -->|quarantined| QT[(quarantine table)]
    end
    WAL --> MERGE[Out-of-order merge<br/>radix sort, COW versions]
    MERGE --> PART[(Day partitions<br/>columnar, mmap)]
    PART --> SEAL[Seal: BLAKE3 Merkle root]
    SEAL --> SNAP[(Snapshots +<br/>signed commit log)]
    PART -->|EXPORT COLD EVICT| COLD[(Parquet on S3 / disk)]
    COLD -->|restore + re-verify| PART
    subgraph QRY[Query]
        SQL[SQL / Pratt parser] --> PLAN[Planner: pruning,<br/>symbol index, JIT filters]
        PLAN --> EXEC[Vectorised SIMD execution<br/>AS OF KNOWLEDGE · ASOF JOIN]
    end
    PART --> EXEC
    SNAP --> PROOF[Row proofs] --> PYV[Independent<br/>Python verifier]
```

## Correctness

- **Differential testing:** 419 of 419 generated queries, across 16 categories, return the same result as DuckDB 2.0.1 on the same data.
- **Bitemporal model:** property-based tests (jqwik) replay random histories of inserts, corrections and retractions against a reference model.
- **Crash recovery:** a child JVM is killed at five points in the write path, and after reopening, the database must hold exactly the acknowledged writes.
- **Integrity:** the official BLAKE3 test vectors pass; a single flipped byte is located to its partition, column and chunk; truncated or reordered commit logs are rejected.
- **Data quality:** `syn_quotes` 166/166 injected rows caught, 0 clean rows flagged; `syn_trades` 120/122 injected rows caught, 2 clean rows flagged.

## Benchmarks

1,000,000 trades and 2,000,000 quotes over 100 symbols, median of 5 runs, in milliseconds. ChronoVault is timed **from the Python client over HTTP, including JSON encoding**; the other engines run in-process. Across the six queries ChronoVault is 1.3–9.3x slower than DuckDB and 2.3–24x faster than SQLite.

<p align="center"><img src="docs/figures/e2e_latency.png" width="860" alt="End-to-end latency"></p>

| Query | chronovault | duckdb | sqlite | pandas | Same answer as DuckDB |
|---|---:|---:|---:|---:|:---:|
| `q1_filter_agg` | 12.88 | 1.38 | 45.23 | 2.11 | ✅ |
| `q2_group_by` | 20.63 | 5.73 | 353.85 | 17.62 | ✅ |
| `q3_ohlc_1m` | 14.95 | 4.14 | 358.48 | 23.45 | ✅ |
| `q4_latest_by_symbol` | 46.35 | 6.04 | 790.51 | 16.35 | ✅ |
| `q5_asof_join` | 151.02 | 115.81 | 694.63 | 93.43 | ✅ |
| `q6_time_range` | 1.82 | 0.84 | 4.23 | 1.53 | ✅ |

| Ingest (one TCP connection) | Cold tier (500,000-row partition) |
|---|---|
| trades **412,240** rows/s · quotes **750,995** rows/s, timed until the rows are visible to queries | export to Parquet (30.5 MiB) 200 ms · first query after eviction, including restore and Merkle re-verify, **256 ms** · hot 1.803 ms |

<details>
<summary><b>Micro-benchmarks (JMH)</b>: each optimisation switched off and on</summary>
<br>

Scores are ± the 99.9% confidence interval. Rows below 1.00x are reported as measured: on this CPU, HotSpot already auto-vectorises the scalar loops.

| Workload | Baseline | Optimised | Speedup |
|---|---|---|---:|
| Scan sum/min/max, 2M rows | scalar: 12.3 ± 0.538 ms/op | Vector API: 12.8 ± 0.543 ms/op | **0.96x** |
| Filter + count, 2M rows | scalar: 16.4 ± 2.08 ms/op | Vector API: 14.8 ± 3.15 ms/op | **1.11x** |
| GROUP BY symbol, 2M rows | scalar: 20.2 ± 0.633 ms/op | Vector API: 22.4 ± 2.12 ms/op | **0.90x** |
| SAMPLE BY 1m OHLC, 2M rows | scalar: 67.8 ± 4.41 ms/op | Vector API: 65.8 ± 3.11 ms/op | **1.03x** |
| Compound filter | interpreted: 65.4 ± 2.72 ms/op | ASM JIT: 66.1 ± 2.68 ms/op | **0.99x** |
| Single-symbol query | full scan: 5.49 ± 0.173 ms/op | symbol index: 0.191 ± 0.0204 ms/op | **28.72x** |
| ASOF JOIN + agg | keyed: 55.9 ± 2.32 ms/op | merge: 41.9 ± 2.43 ms/op | **1.33x** |
| Radix sort 1M keys | Java: 10.2 ± 0.33 ms/op | C++ (FFM): 7.96 ± 0.582 ms/op | **1.29x** |
| BLAKE3 1 MiB | Java: 2,256 ± 109 us/op | C++ (FFM): 1,174 ± 48.2 us/op | **1.92x** |

<p align="center"><img src="docs/figures/jmh_speedups.png" width="720" alt="JMH speedups"></p>
</details>

<details>
<summary><b>Data-quality precision and recall</b> against labelled, injected corruption</summary>
<br>
<p align="center"><img src="docs/figures/quality_precision_recall.png" width="760" alt="Quality rule precision and recall"></p>
</details>

## Quick start

**1. Build and start the server**

```bash
make build && bin/chronovault server --data ./db
```

**2. Write over TCP, query over HTTP**

```bash
curl -s localhost:9000/query --data-urlencode "query=CREATE TABLE trades (symbol SYMBOL, price DOUBLE, size DOUBLE)"
printf 'trades,symbol=AAPL price=189.5,size=100 1709303400000000000\n' | nc -w 1 localhost 9009
curl -s localhost:9000/query --data-urlencode "query=SELECT * FROM trades LATEST ON valid_ts PARTITION BY symbol"
```

**3. Query from Python, as of a point in knowledge time**

```python
from chronovault import ChronoVault
db = ChronoVault("http://localhost:9000")
k = db.query("SELECT max(known_from) FROM trades").scalar()        # a knowledge timestamp
df = db.df(f"SELECT symbol, avg(price) FROM trades AS OF KNOWLEDGE '{k}' GROUP BY symbol")
```

Requirements: JDK 21, Maven 3.9, CMake with a C++20 compiler, and Python 3.11. Two more commands:

```bash
make all PROFILE=small   # build, test, generate data, evaluate, benchmark, render figures and this README
```

```bash
make showcase            # build the dashboard, screenshot it, run the SQL session, assemble output/
```

## Output folder

[`output/`](output/) collects everything the pipeline produced, with its own [index](output/README.md):

| Folder | What is in it |
|---|---|
| [`output/session/`](output/session/) | The SQL session above, as text and images, plus the full `VERIFY` result and row proof as JSON |
| [`output/dashboard/`](output/dashboard/) | Full-page screenshots of all seven dashboard pages, light and dark, and the tour GIF |
| [`output/figures/`](output/figures/) | Every chart, rendered from the results |
| [`output/results/`](output/results/) | Raw result JSON: end-to-end and JMH benchmarks, quality evaluation, backtest demo, differential report, coverage, machine specs |
| [`output/logs/`](output/logs/) | Console output of the full pipeline run and the JMH run |

## Repository map

| Path | Contents |
|---|---|
| `engine/` | Java engine: storage, bitemporal layer, integrity, SQL, server, CLI, tests |
| `native/` | C++20 kernels (radix sort, BLAKE3, lower bound) loaded through FFM |
| `clients/python/` | `chronovault-py`: client, line sender, CLI, independent proof verifier |
| `datasets/` | SYNTHETIC generator, Binance loader, quality evaluator |
| `benchmarks/` | JMH suite, end-to-end comparison, result JSON |
| `dashboard/` | Static Next.js dashboard that reads `public/data/*.json` |
| `docs/design/` | Design notes written before each component |
| `output/` | Everything the pipeline produced |

## Benchmark machine

Apple M5 (10 cores: 4 performance, 6 efficiency) · 24 GB RAM · macOS-26.6.2-arm64-arm-64bit<br>
openjdk version "21.0.13.1" 2026-11-17 LTS · DuckDB 2.0.1 · pandas 3.1.1 · SQLite 3.50.4 · Python 3.11.15

## Limits

- Single node only. The HTTP and TCP endpoints have no replication and no authentication.
- Only unkeyed tables can be evicted to the cold tier.
- No real market data is bundled. `datasets/binance.py` downloads public Binance archives and checks their SHA-256 files, but every number here comes from SYNTHETIC data.

<div align="center">
<sub>MIT licensed · rendered from <code>README.md.j2</code> by <code>scripts/render_readme.py</code></sub>
</div>
