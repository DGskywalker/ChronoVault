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

Test status: 37 engine tests (0 failures, 1 skipped MinIO integration); 11 client tests (99% coverage); 4 dataset tests.
