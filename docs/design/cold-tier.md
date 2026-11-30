# Cold tier

## Goal
Move sealed day partitions to S3-compatible object storage as Parquet. Queries keep working
without any change to the SQL, and restored data must still be bit-for-bit what was sealed.

## Format
One Parquet file per partition, key `<table>/<YYYY-MM-DD>.parquet`. The writer is hand-written
(`cold/Parquet.java`, `cold/Thrift.java`) and has no Hadoop or parquet-mr dependency.

- One row group. Every column is `OPTIONAL` with RLE definition levels (bit width 1). Values use
  PLAIN encoding with no compression, in v1 data pages of at most 2^20 values each.
- The footer uses the Thrift compact protocol and sets logical types, so DuckDB, pyarrow and
  polars read the right types:

  | Engine type | Parquet type |
  |---|---|
  | TIMESTAMP_NS | INT64 TIMESTAMP(NANOS, UTC) |
  | LONG | INT64 |
  | INT | INT32 |
  | BYTE | INT32 INT(8) |
  | DOUBLE | DOUBLE |
  | BOOLEAN | BOOLEAN |
  | SYMBOL, VARCHAR | BYTE_ARRAY STRING |

- Symbols are written as strings, not ids. Each file is self-describing, and restoring it
  re-interns the strings into the table's dictionary. Because the dictionary is append-only, the
  ids come back the same.
- The file holds every physical row in physical order: all versions, including tombstones. It
  also holds the system columns (`known_from`, `_seq`, `_op`, `_quality`) plus a derived
  `known_to` column, so the full bitemporal history survives the trip.

## Lifecycle
1. `SEAL t OLDER THAN n DAYS` computes the partition's Merkle root (see merkle.md).
2. `EXPORT COLD t [PARTITION p]` encodes and uploads the partition, then sets `cold=true` and
   `cold_key`.
3. `EXPORT COLD t ... EVICT` publishes an empty placeholder version, with `evicted=true`, that
   keeps the old metadata (time range, root, seal row count). The old version is retired, and MVCC
   deletes its directory once no reader holds it.
4. Restore: `Table.reader(lo, hi)` restores every evicted partition overlapping `[lo, hi)`. The
   planner passes the valid-time range it pushed down, so a query only fetches the days it touches.
   A write into an evicted day restores that day before the WAL append.
5. Verify: the restored rows go into a new partition version, which is re-hashed at `seal_kf`
   before it is published. If the row count or root differs from the sealed metadata, the version
   is deleted and the query fails with a Merkle verification error. A tampered or corrupted object
   in S3 can therefore never be served.
6. Invalidation: an out-of-order merge, or a `known_to` update on a cold partition, clears
   `cold`/`cold_key`. The remote copy no longer matches, so the partition has to be exported again.

## Restrictions
- Only tables without key columns can evict. A keyed table needs every version on hand to
  rebuild its `known_to` index on open. Keyed tables can still export (backup and interop) but stay
  hot.
- Anything that scans the whole table restores every evicted partition: snapshots, `VERIFY TABLE`,
  and queries with no valid-time bound.

## Object store
`ObjectStore.Local` (a directory under the database, the default) or `S3Store`, which uses
path-style addressing with AWS Signature V4 signing. The SigV4 code is checked against the AWS
documentation's reference signature. S3 is used when `CHRONOVAULT_S3_ENDPOINT`, `AWS_ACCESS_KEY_ID`
and `AWS_SECRET_ACCESS_KEY` are all set.
