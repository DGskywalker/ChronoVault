# ChronoVault — progress log

| # | Milestone | Status | Verification | Open issues |
|---|---|---|---|---|
| 1 | Scaffold (Maven, CMake, env, design notes) | done | `mvn compile`, `native_selftest` | CI, docker-compose pending |
| 2 | Storage core (FFM mmap columns, partitions, symbols, bitmap index, _meta) | done | `StorageTest` | |
| 3 | WAL + crash recovery | done | `CrashRecoveryTest` (5 kill points, child JVM halted with exit 137) | |
| 4 | O3 ingestion (radix sort, COW merge, MVCC refcounts, dedup) | done | `StorageTest`, crash test merge path | |
| 5 | Bitemporal layer | done | `BitemporalProperties` (jqwik, 60 random histories vs reference model) | |
