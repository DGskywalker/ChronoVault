# Storage format

ChronoVault stores each table as a directory of day partitions. Every partition is a set of
column files that are memory-mapped through the Java FFM API (`FileChannel.map(..., Arena)` →
`MemorySegment`). Column files hold raw little-endian values with no per-value framing, so a scan
is a straight copy out of the mapped segment into a reused batch buffer.

```
<data-dir>/
  _db/commitlog.cvl          hash-chained, optionally Ed25519-signed commit log (JSON lines)
  _db/signing.key            locally generated Ed25519 key (only if CHRONOVAULT_SIGNING_KEY unset)
  _db/snapshots/<name>.json  snapshot records (roots + per-partition leaf hashes)
  <table>/
    _schema.json             columns, key columns, dedup flag, partitioning, quality rules
    _txn                     table transaction file: txn id, knowledge clock, seq counter,
                             partition → current version map (written to tmp, fsynced, renamed)
    _sym/<column>.sym        symbol dictionary: append-only [u32 len][utf8 bytes]...
    wal/<n>.cvw              write-ahead log segments (see WAL below)
    <YYYY-MM-DD>.v<N>/       a partition *version* (copy-on-write; see o3-merge.md)
       <col>.d               fixed width data (TIMESTAMP_NS/LONG/DOUBLE = 8B, INT/SYMBOL = 4B,
                             BOOLEAN/BYTE = 1B)
       <col>.o + <col>.v     VARCHAR: u64 end-offsets + concatenated UTF-8 bytes
       _known_to.d           version index side file: known_to per row (NOT committed by Merkle,
                             it is derived data; see bitemporal.md)
       _meta.json            row count, min/max valid_ts, min/max known_from, sealed flag,
                             seal knowledge time, Merkle root
       _merkle.bin           leaf hashes (32B each) written when the partition is sealed
```

## Columns

User columns are typed `TIMESTAMP_NS, SYMBOL, DOUBLE, LONG, INT, BOOLEAN, VARCHAR`. Every table also
has system columns:

| column | type | meaning |
|---|---|---|
| `valid_ts` | TIMESTAMP_NS | designated event timestamp; partitions are sorted by `(valid_ts, _seq)` |
| `known_from` | TIMESTAMP_NS | knowledge time, assigned by the database clock at commit, strictly monotonic per table |
| `_seq` | LONG | global per-table ingest sequence number (total order of all versions) |
| `_op` | BYTE | 0 = upsert version, 1 = tombstone (retraction) |
| `_quality` | INT | data-quality flag bitmask (0 = clean) |

NULLs use sentinels: `Long.MIN_VALUE` for LONG/TIMESTAMP, `Integer.MIN_VALUE` for INT, `NaN` for DOUBLE,
symbol id `-1`, boolean byte `2`, and a zero-length VARCHAR with a high bit marker in the offsets file.
A consequence (documented limitation): a real IEEE NaN cannot be stored distinctly from NULL.

## Symbols and the bitmap index

SYMBOL columns are dictionary encoded per table (`_sym/<col>.sym`); the column file stores the
`int` id. Each partition keeps an in-memory bitmap index (symbol id → sorted row-id list,
backed by growable `int[]`) that is rebuilt on open and maintained on append. The planner uses it
for `symbol = 'X'` / `symbol IN (...)` predicates (see query-planner.md).

## Write path summary

`ingest batch → quality engine → assign known_from/_seq → WAL frame (CRC32C) → apply to
partitions (in-order append or O3 merge) → version index update → txn file swap → commit log entry`.

## Memory mapping

`MappedColumn` maps files with capacity doubling (min 1 MiB) and keeps a logical size; readers
only ever look at row counts published in the txn, so a writer extending a column never exposes
half-written rows. On close/seal files are truncated to their logical size.
