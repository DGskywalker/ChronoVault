# ChronoVault — progress log

| # | Milestone | Status | Verification | Open issues |
|---|---|---|---|---|
| 1 | Scaffold (Maven, CMake, env, design notes) | done | `mvn compile`, `native_selftest` | CI, docker-compose pending |
| 2 | Storage core (FFM mmap columns, partitions, symbols, bitmap index, _meta) | done | `StorageTest` | |
| 3 | WAL + crash recovery | done | `CrashRecoveryTest` (5 kill points, child JVM halted with exit 137) | |
| 4 | O3 ingestion (radix sort, COW merge, MVCC refcounts, dedup) | done | `StorageTest`, crash test merge path | |
| 5 | Bitemporal layer | done | `BitemporalProperties` (jqwik, 60 random histories vs reference model) | |
| 6 | Merkle integrity (BLAKE3 Java+C++, seal, snapshots, verify, proofs, signed hash-chained commit log) | done | `IntegrityTest` (official BLAKE3 vectors, byte-flip tamper localised to chunk, truncated/reordered log detected) | Commit log stores batch hashes; full hot-partition roots computed at seal/snapshot |
| 7 | Data-quality engine (10 rules, quarantine table, metrics, REPAIR) | done | `QualityEngineTest` | |
| 8 | SQL front end (lexer, Pratt parser, full statement set) | done | `SqlTest` | |
| 9 | Vectorised execution (4096-row batches, SIMD Vector API kernels, aggregates, SAMPLE BY FILL, LATEST ON, window functions) | done | `SqlTest` | |
| 10 | Joins (ASOF merge + keyed, TOLERANCE, WINDOW JOIN) and finance functions | done | `SqlTest` (merge vs keyed results identical) | |
| 11 | Planner rules, EXPLAIN, ASM-compiled JIT filters, timeout/cancel | done | `SqlTest` (EXPLAIN shows pruning/symbol_index/JIT/constant folding; JIT == interpreted) | |
| 12 | Network + CLI (TCP line protocol, HTTP /query JSON+Arrow, /write, /metrics, /health; `bin/chronovault`) | done | `NetTest` (2,500 lines over TCP, Arrow IPC round-trip, Prometheus counters); manual smoke of the shaded jar with `nc` + `curl` | |
| 13 | Cold tier (hand-written Parquet + Thrift compact, S3 SigV4 client, export/evict/transparent restore with Merkle re-verification) | done | `ColdTierTest` (Parquet round-trip, AWS SigV4 reference signature, evict→query restores only touched day, tampered cold object rejected, restore after restart, keyed tables refuse eviction); S3 integration test passed against a real MinIO 2025-10-15 on :9100; DuckDB 1.x and pyarrow read exported files with correct types | MinIO container image could not be pulled unauthenticated: use `scripts/minio_local.sh`. Dockerfile for the `chronovault` compose service pending (milestone 19) |
| 14 | Differential testing vs DuckDB (419 queries in 16 categories, SYNTHETIC data, deterministic generator) | done | `DifferentialTest`: 419/419 agree with DuckDB 2.0.1 (report written to `engine/target/differential-report.json`). The first run found a real bug: `greatest`/`least` returned NULL when any argument was NULL; they now skip NULLs, matching PostgreSQL/DuckDB | DuckDB returns `inf` for x/0 and ChronoVault returns NULL by design, so the corpus uses `nullif` on the DuckDB side |
| 15a | Python client `chronovault-py` (HTTP JSON/Arrow/pandas, line-protocol sender, CLI, independent BLAKE3 proof verifier) | done | 11 pytest tests against the real server jar, 99% line coverage; proofs verify against the server-published snapshot hash, and 11 tamper variants are rejected | |
| 15b | Datasets: SYNTHETIC 500-symbol generator with 10 labelled corruption types; Binance loader with SHA-256 `.CHECKSUM` verification; quality precision/recall evaluator; `demos/reproducible_backtest.py` | done | `datasets/tests` (4 tests: generator determinism and label shape; Binance download/verify/convert, checksum mismatch rejected, against a local HTTP server). Quality eval (small profile): quotes 166/166 injected rows detected, 0 false alarms; trades 120/122 detected, OUTSIDE_NBBO precision 0.9375 (`benchmarks/results/quality_eval_small.json`). Backtest demo: AS OF KNOWLEDGE rerun reproduces the original bars SHA-256 and PnL exactly after 40 busts and 20 restatements | Real Binance data has not been downloaded in this environment (the loader was only tested offline); run `python datasets/binance.py`. Found and fixed: nested `computeIfAbsent` in `Database.extension` ("Recursive update" when CREATE TABLE ... QUALITY created a table) |
| 16 | Benchmarks: JMH suite (24 benchmarks), end-to-end comparison vs DuckDB 2.0.1, SQLite and pandas, machine specs | done | `scripts/run_jmh.sh` (2 forks, all 24 scored, 0 failures); `benchmarks/e2e.py --profile small`: 1M trades / 2M quotes, all six queries agree with DuckDB; results in `benchmarks/results/` | Found and fixed: the shade plugin published a dependency-reduced POM, so the JMH jar had no ASM and every JIT-filtered query failed. A single-fork run was too noisy (CI wider than the effect), so the default is now 2 forks. Measured honestly: Vector API scan kernels and the ASM JIT filter give no real speedup on Apple M5 (0.86x to 1.11x), since HotSpot already auto-vectorises the scalar loops |
| 17 | Figures, banner, README rendered from artifacts (`README.md.j2` + `scripts/render_readme.py`), MIT licence | done | Renderer reads only `benchmarks/results/*.json` and the differential report; missing artifacts render as "not measured". The quick start was run verbatim against a fresh server (two doc bugs found and fixed: the HTTP parameter is `query`, the Python call is `db.df`) | |
| 18 | Dashboard: static Next.js 14.2.35 site, 7 pages, SVG charts, light/dark; `vercel.json`, `scripts/deploy_dashboard.sh` | done | `npm run build` exports all 7 pages; every page checked in a browser; no horizontal scroll at 375px; screenshots and `docs/images/dashboard-tour.gif` captured from this build | **Not deployed**: needs `vercel login` by the user, then `scripts/deploy_dashboard.sh`, then `CHRONOVAULT_DASHBOARD_URL=<url> make readme`. Next pinned to 14.2.35 because npm flags 14.2.15 with a security advisory |
| 19 | Ops: Dockerfile, docker-compose (ChronoVault + MinIO), Makefile, GitHub Actions CI, coverage gates | done | `make all PROFILE=small` ran in a single pass, exit 0. JaCoCo line coverage 87.2% (gate 80%); Python client coverage 98.9% (gate 85%) | Docker image build not verified locally (MinIO and base images could not be pulled unauthenticated here). CI not yet run on GitHub (no remote pushed). Found and fixed: a port-allocation race in the test and dataset server helpers (`BindException` when the HTTP and ILP ports coincided) |

Test status: 41 engine tests (0 failures, 1 skipped: MinIO integration, which passed when run against a local MinIO); 15 Python tests (11 client, 4 dataset).

## Handover

**State:** milestones 1–19 are done, and `make all PROFILE=small` passes end to end. Every number in README.md, `docs/figures` and the dashboard comes from the result files in `benchmarks/results/`, all produced by that pipeline on an Apple M5 (24 GB) from SYNTHETIC data. The JMH suite was then rerun with 2 forks on an idle machine.

**Headline results (profile small, SYNTHETIC):**
- Correctness: 419/419 differential queries match DuckDB. The reproducible backtest gives identical bars SHA-256 and PnL after 40 busts and 20 restatements; snapshot verify and the independent proof verifier both PASS.
- Quality: quotes 166/166 injected rows detected with 0 false alarms; trades 120/122 detected with 2 clean rows flagged.
- End to end (ChronoVault timed over HTTP + JSON): 1.3–9.3x slower than in-process DuckDB and 2.3–24x faster than SQLite across the six queries. Line-protocol ingest: 412k trades/s and 751k quotes/s on one connection. Cold restore of a 500k-row partition with Merkle re-verification: 256 ms.
- JMH: symbol index 28.7x, native BLAKE3 1.9x, ASOF merge vs keyed 1.33x, native radix sort 1.29x. The Vector API kernels and the JIT filter show no gain on this CPU, and are reported that way.

**Needs the user:**
1. Deploy the dashboard: `vercel login`, then `scripts/deploy_dashboard.sh`, then `CHRONOVAULT_DASHBOARD_URL=<url> make readme` and commit.
2. Push to GitHub to run CI. The workflow has not been exercised on GitHub-hosted runners yet.
3. Optional: run `python datasets/binance.py` to load real market data. No real data has been downloaded, and no published number uses it.
4. Optional: `docker compose up` needs Docker Hub or registry access to pull base images. The image build was not verified here.

**Known limits:** single node; no authentication on the HTTP or TCP endpoints; only unkeyed tables can be evicted to the cold tier; DuckDB returns inf for x/0 while ChronoVault returns NULL (the differential corpus uses `nullif`).
