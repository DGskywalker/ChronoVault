# Out-of-order (O3) ingestion and MVCC

## Detection
A committed batch is split by day partition. For each partition slice we sort the slice by
`(valid_ts, _seq)` (stable radix sort on `valid_ts`; the slice is already in `_seq` order). If the
slice's minimum `valid_ts` is `≥` the partition's current maximum, the slice is **in order** and
is appended in place to the current partition version. Otherwise it is **O3**.

## Sorting
The sort uses the native C++ LSD radix sort (`cv_radix_sort_i64_perm`, 8-bit digits, trivial
passes skipped) through an FFM downcall when the native library is available, else a pure-Java
port of the same algorithm. The sort returns a permutation that is applied to every column.

## Merge (copy-on-write)
For an O3 slice into partition `P.vN` we build `P.v(N+1)`:
1. binary search (`cv_ts_lower_bound`) the first existing row with `valid_ts > min(slice)`;
   rows before it are copied verbatim (bulk `MemorySegment.copy`),
2. the tail of the old partition and the sorted slice are merged two-way on `(valid_ts, _seq)`,
3. the new `_known_to.d` is written for the merged order and the row-id remap is applied to the
   version index entries pointing at `P`,
4. `_meta.json` is written, files are flushed, then the table `_txn` is atomically replaced
   (write-tmp + fsync + rename) to point `P → v(N+1)`.

## MVCC
Readers acquire a `TableReader` snapshot of the txn (partition → version + row count) and
reference-count the partition versions they use. Old versions are deleted only when the last
reader releases them, so a query running during a merge keeps reading `vN` consistently.

## Dedup
If the table enables dedup on its key columns, a row whose key's current version has identical
user-column values is dropped at write time (counted in metrics). This makes replays of the same
feed idempotent.

## Crash safety
The WAL frame is durable before apply. Recovery replays WAL frames with `txn > txn_file.txn`;
apply is idempotent per txn because orphaned partition versions (not referenced by `_txn`) are
deleted on open and in-place appends beyond the txn row count are truncated.
