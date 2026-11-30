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

Test status after milestone 12: 30 engine tests, 0 failures (`mvn test -pl engine`).
