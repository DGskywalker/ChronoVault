# Vectorised execution

Operators exchange `Batch` objects of up to 4096 rows. A batch holds typed column vectors:
`long[]` (LONG, INT, TIMESTAMP, BOOLEAN, SYMBOL codes), `double[]` (DOUBLE) and `Object[]`
(VARCHAR). Vectors are allocated once per operator/expression and reused, so the steady-state
scan → filter → aggregate path performs no per-row allocation.

## Scan
For each pruned partition range the scan copies column slices from the mapped `MemorySegment`
into batch vectors with `MemorySegment.copy`, then applies the knowledge filter
(`known_from ≤ K < known_to ∧ _op = 0`) with Vector API compares, compacting rows in place.

## Filters
Interpreted filters evaluate an expression tree column-at-a-time, producing a boolean vector,
then compact the batch. Comparisons of a column against a constant use `LongVector`/
`DoubleVector` compares producing a mask that is written back as 0/1 lanes.

## JIT filters
For predicates over numeric columns and constants, `PredicateCompiler` generates (with ASM) a
class implementing `CompiledFilter.filter(long[][] l, double[][] d, int n, int[] sel)`. The
generated loop evaluates the whole predicate per row with short-circuit branches and writes the
selected row indices — avoiding the intermediate boolean vectors of the interpreter. Benchmarked
against the interpreter in JMH (`FilterBench`).

## Aggregation
Ungrouped `sum/min/max/count` over dense double/long vectors use the Vector API (`reduceLanes`
with masked tails, NaN/sentinel lanes masked out). Grouped aggregation uses an open-addressing
hash table from key → group slot and per-aggregate state arrays (sum, count, min, max, first,
last, Welford mean/M2 for stddev, Σp·s and Σs for vwap).

`SAMPLE BY` assigns `bucket = floor(valid_ts / interval) · interval`, aggregates per `(bucket,
keys)`, and emits buckets in time order; `FILL(PREV|NULL|LINEAR)` synthesises missing buckets
between the first and last bucket of each key.

## Ordered operators
`LATEST ON` keeps the last row per partition key while streaming in time order.
`ASOF JOIN` (merge) streams both inputs in time order keeping the most recent right row per key;
the keyed variant materialises the right side per key. `WINDOW JOIN` materialises the right side
per key with prefix sums so each left row's window aggregate is O(log n). Window functions
materialise their input, stably sort by `(partition, order)` and compute lag/lead/row_number/
rolling averages (row- or time-framed).
