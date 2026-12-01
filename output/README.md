# ChronoVault output

Everything in this folder was produced by running the code in this repository (`make all PROFILE=small`, then `make showcase`). All data is **SYNTHETIC**.

| Folder | Contents |
|---|---|
| [`session/`](session/) | A scripted SQL session against a fresh server: corrections, `AS OF KNOWLEDGE`, version history, `EXPLAIN`, `VERIFY`, row proofs |
| [`dashboard/`](dashboard/) | Full-page screenshots of all seven dashboard pages, light and dark, plus a tour GIF |
| [`figures/`](figures/) | Charts rendered from the result files |
| [`results/`](results/) | Raw result JSON: end-to-end and JMH benchmarks, quality evaluation, backtest demo, differential test report, machine specs |
| [`logs/`](logs/) | Console output of the pipeline run and the JMH run (local paths replaced by placeholders) |

## SQL session

![SQL session](session/sql_session_bitemporal.png)

![SQL session](session/sql_session_integrity.png)

Full transcript: [`session/sql_session.txt`](session/sql_session.txt)

## Dashboard

### Overview

[light](dashboard/light/01-overview.png) · [dark](dashboard/dark/01-overview.png)

<img src="dashboard/light/01-overview.png" width="900">

### End to end

[light](dashboard/light/02-end-to-end.png) · [dark](dashboard/dark/02-end-to-end.png)

<img src="dashboard/light/02-end-to-end.png" width="900">

### Micro benchmarks

[light](dashboard/light/03-micro-benchmarks.png) · [dark](dashboard/dark/03-micro-benchmarks.png)

<img src="dashboard/light/03-micro-benchmarks.png" width="900">

### Data quality

[light](dashboard/light/04-data-quality.png) · [dark](dashboard/dark/04-data-quality.png)

<img src="dashboard/light/04-data-quality.png" width="900">

### Bitemporal

[light](dashboard/light/05-bitemporal.png) · [dark](dashboard/dark/05-bitemporal.png)

<img src="dashboard/light/05-bitemporal.png" width="900">

### Correctness

[light](dashboard/light/06-correctness.png) · [dark](dashboard/dark/06-correctness.png)

<img src="dashboard/light/06-correctness.png" width="900">

### Methodology

[light](dashboard/light/07-methodology.png) · [dark](dashboard/dark/07-methodology.png)

<img src="dashboard/light/07-methodology.png" width="900">

## Figures

![backtest_reproducibility](figures/backtest_reproducibility.png)

![cold_tier](figures/cold_tier.png)

![e2e_latency](figures/e2e_latency.png)

![jmh_speedups](figures/jmh_speedups.png)

![quality_precision_recall](figures/quality_precision_recall.png)

## Files

- [`results/backtest_demo.json`](results/backtest_demo.json)
- [`results/coverage_python.json`](results/coverage_python.json)
- [`results/differential.json`](results/differential.json)
- [`results/e2e_small.json`](results/e2e_small.json)
- [`results/jmh.json`](results/jmh.json)
- [`results/machine.json`](results/machine.json)
- [`results/quality_eval_small.json`](results/quality_eval_small.json)
- [`logs/jmh_2forks.log`](logs/jmh_2forks.log)
- [`logs/make_all_small.log`](logs/make_all_small.log)
