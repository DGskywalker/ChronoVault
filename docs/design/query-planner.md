# Query planner

`SQL text → Lexer → recursive-descent/Pratt parser → AST → logical plan → rule-based optimiser →
physical operator tree → vectorised execution`.

## Logical plan nodes
`Scan(table, columns, knowledge, valid_range, symbol_filter)`, `Filter(pred)`, `Project(exprs)`,
`Aggregate(keys, aggs)`, `SampleBy(interval, fill, keys, aggs)`, `LatestOn(ts, partition_keys)`,
`AsofJoin(left, right, keys, tolerance, algo)`, `WindowJoin(left, right, keys, a, b, aggs)`,
`Window(fns)`, `Sort(keys)`, `Limit(n)`.

## Rules (applied in order, each reported by EXPLAIN)
1. **Constant folding** – literal sub-expressions are evaluated once (`1+2`, `'2024-01-01'::TIMESTAMP`).
2. **Predicate pushdown** – conjuncts of `WHERE` that reference a single join side are moved below
   the join; conjuncts on base-table columns are pushed into the scan.
3. **Partition pruning by valid time** – conjuncts `valid_ts {<,<=,>,>=,=,BETWEEN} const` become a
   `[lo, hi)` range: partitions outside it are skipped, and inside each partition the scan uses a
   binary search on `valid_ts` to start/stop.
4. **Partition pruning by knowledge time** – with `AS OF KNOWLEDGE K`, partitions with
   `min_known_from > K` are skipped.
5. **Projection pushdown** – the scan only maps/copies columns referenced anywhere above it.
6. **Symbol index usage** – `sym = 'X'` / `sym IN (...)` turns into a row-id list from the
   bitmap index; when the matching fraction is small the scan iterates row ids instead of ranges.
7. **ASOF algorithm choice** – if both inputs are ordered by `valid_ts` (base scans, filters and
   projections preserve order) the planner picks the streaming **merge** join; otherwise the
   **keyed** variant that materialises the right side per key and binary-searches it.
   `SET asof_algorithm = 'keyed'|'merge'|'auto'` overrides for testing.
8. **JIT filter** – a residual predicate built only from column/constant comparisons combined with
   AND/OR/NOT over numeric columns is compiled to bytecode (see vectorised-execution.md).

## EXPLAIN
`EXPLAIN <query>` prints the physical tree, one operator per line, including partitions scanned vs
pruned, the valid-time range, the knowledge filter, whether the symbol index or JIT is used, and
the chosen ASOF algorithm.

## Query controls
Each query has a deadline (`SET query_timeout_ms`, default 60 s) and a cancellation flag checked
between batches (circuit breaker); a timed-out query fails with `QueryTimeoutException`.
