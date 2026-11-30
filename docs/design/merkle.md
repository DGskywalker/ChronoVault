# Merkle commitments

All hashes are BLAKE3-256 (pure Java implementation, with an optional native C++ kernel; both are
tested against the official test vectors). Domain-separation prefix bytes prevent leaf/node confusion.

## Knowledge projections
A commitment is always made over a **knowledge projection**: the rows of a partition with
`known_from ≤ K`, in physical order `(valid_ts, _seq)`. Because new versions are only ever
*added* (with larger `known_from`), the projection at `K` never changes after `K`, even when later
corrections are O3-merged into the same partition. This is what makes snapshots verifiable forever.

Committed columns: all user columns + `valid_ts, known_from, _seq, _op, _quality`. `known_to` is
excluded (derived).

## Partition tree
* Each committed column's projected byte stream is cut into 16 KiB chunks.
* `leaf(c, i) = H(0x00 ‖ u32 column_ordinal ‖ u32 chunk_index ‖ chunk_bytes)` (VARCHAR contributes
  its offsets stream then its bytes stream as two logical columns).
* `node = H(0x01 ‖ left ‖ right)`; an odd node at the end of a level is promoted unchanged.
* `partition_root = H(0x02 ‖ u16 len ‖ name ‖ u64 projected_rows ‖ tree_root)`.

## Table and database
* `table_root = H(0x03 ‖ u16 len ‖ table ‖ merkle(partition_roots in name order ‖ symbol_dict_hash))`
  where `symbol_dict_hash = H(0x06 ‖ entries[0..n))` covers exactly the dictionary entries
  referenced by the projection (`n` recorded in the snapshot).
* `db_root = H(0x04 ‖ merkle(table_roots in name order))`.
* `snapshot_hash = H(0x05 ‖ u64 K ‖ db_root)` — content-addressed: equal data and K ⇒ equal hash.

## Sealing
Partitions older than `seal_after_days` are sealed: their projection at the seal knowledge time
is hashed, leaf hashes are written to `_merkle.bin` and the root to `_meta.json`, and a `SEAL`
commit-log entry records the root. Sealed versions are never modified in place; later
corrections create a new copy-on-write version whose sealed projection is unchanged.

## Commit log
Append-only JSON lines. Each entry: `seq, prev, kf, kind, table, rows, batch_hash, roots,
reasons, note, hash, sig`. `hash = H(canonical_json_without_hash_and_sig)` and `prev` is the
previous entry's hash, so any edit, deletion or reordering breaks the chain. `batch_hash` commits
to the WAL frame payload of the batch. When a signing key is present, `sig = Ed25519(hash)`.

## Verification
`VERIFY SNAPSHOT <hash>` recomputes every partition projection from the column files, compares
leaf-by-leaf to the leaves stored in the snapshot and reports per partition `PASS/FAIL` with the
first mismatching `(column, chunk)`; truncated files are reported as a row-count mismatch.

## Inclusion proofs
`PROVE ROW <table> (<key>) AS OF KNOWLEDGE <ts>` locates the visible version, and for each committed
column returns the chunk(s) holding that row's bytes, their Merkle paths to the partition tree
root, the partition-root preimage, the path from partition root to table root and from table root
to db root, plus the snapshot hash. `chronovault.proof.verify_proof` (Python) re-derives every
hash independently, decodes the row values from the chunk bytes and checks they match.
