# Bitemporal semantics

## Model

A table with key columns `κ` (e.g. `(symbol, trade_id)`) stores a set of *versions*. Each version
`v` has: key `k(v)`, valid time `vt(v)`, knowledge time `kf(v)`, sequence `seq(v)` and operation
`op(v) ∈ {UPSERT, TOMBSTONE}`. Knowledge time is assigned by the database when the batch commits:
`kf = max(wall_clock_ns, last_kf + 1)`, so it is strictly increasing across commits; all versions
of one batch share one `kf` and are ordered by `seq`.

Versions of the same key are totally ordered by `(kf, seq)`. Define

```
known_to(v) = (kf, seq)-successor of v within key k(v), taking its kf,   or +∞ if none
visible_K(v)  ⇔  kf(v) ≤ K  ∧  K < known_to(v)  ∧  op(v) = UPSERT
```

Tables without key columns treat every row as its own key: rows are never superseded.

## Queries

* default (latest knowledge): `K = +∞`, i.e. `known_to = +∞ ∧ op = UPSERT`.
* `AS OF KNOWLEDGE '<ts>'`: `visible_K` with `K = ts`.
* `VERSIONS BETWEEN k1 AND k2`: every version (including tombstones) with `k1 ≤ kf ≤ k2`,
  exposing `known_from`, `known_to`, `_op` — the audit view. It is not filtered by visibility.

The `valid_ts` predicates in `WHERE` apply after the knowledge filter, so a correction that moves
a trade's `valid_ts` makes it appear at the new time and disappear from the old time for any
`K ≥ kf(correction)`.

## Corrections and retractions

* A *correction* batch carries a `reason_code ∈ {BUSTED_TRADE, LATE_PRINT, VENDOR_RESTATEMENT,
  CORPORATE_ACTION, QUALITY_FIX}` and a note. Each row is appended as a new UPSERT version.
* A *retraction* appends a TOMBSTONE version carrying the key (other columns NULL).
* Both write one row per batch into the `corrections_log` system table
  `(valid_ts = commit time, table_name, reason_code, note, rows, kf)` and a commit-log entry.
* `known_to` of the superseded version is written into the partition side file `_known_to.d`.
  This is derived data (it is a function of the other versions) and so is excluded from the
  Merkle commitment; `VERIFY` recomputes it.

## Worked examples (key = trade 7)

| step | batch kf | action | versions (kf, op, price) |
|---|---|---|---|
| 1 | 100 | insert 10.0 | a=(100,U,10.0) |
| 2 | 200 | correction LATE_PRINT → 10.5 | a.known_to=200; b=(200,U,10.5) |
| 3 | 300 | correction of correction → 10.4 | b.known_to=300; c=(300,U,10.4) |
| 4 | 400 | retraction BUSTED_TRADE | c.known_to=400; d=(400,T) |
| 5 | 500 | re-insertion 10.4 | d.known_to=500; e=(500,U,10.4) |

`AS OF KNOWLEDGE 150 → 10.0`, `250 → 10.5`, `350 → 10.4`, `450 → (no row)`, `latest → 10.4`.
`VERSIONS BETWEEN 0 AND 1000` returns a..e.

### Edge cases

* **Correction of a correction**: just another successor; chains of any length.
* **Retraction then re-insertion**: the tombstone has a finite `known_to` once the re-insert lands.
* **Two versions of a key in one batch**: same `kf`; the earlier one has `known_to = kf = kf(v)`,
  so the interval `[kf, known_to)` is empty and it is never visible — the last one in the batch wins.
* **Out-of-order knowledge arrival** (a correction for an *old* valid time, or a row whose
  `valid_ts` lies before the partition's max): knowledge time is still assigned at commit, so it
  is monotonic; the row is O3-merged into its valid-time partition. Asking `AS OF KNOWLEDGE` a time
  before that commit hides it, which is exactly "what we knew then".
* **Correction for an unknown key**: treated as the first version (logged with its reason code).
* **Retraction of an unknown key**: a tombstone is recorded (auditable) and has no visible effect.

## Reference model and property test

`BitemporalReferenceModel` (test code) replays the raw operation log naively: for a query time `K`
it takes, per key, the last operation with `kf ≤ K` and emits it if it is an UPSERT. jqwik
generates random histories of inserts, corrections, retractions and re-insertions over a small
key space and random valid times (forcing O3 merges); for random `K` (including exact commit
times, between commits and +∞) the engine's `AS OF KNOWLEDGE` result must equal the model.
