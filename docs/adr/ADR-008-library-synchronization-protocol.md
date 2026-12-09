# ADR-008: Library Synchronization Protocol

- **Status:** Accepted (owner review 2026-12-09; decisions: v1 manifest sharding, field-level merge, GC grace 7 d)
- **Date:** 2026-12-05 (draft), 2026-12-09 (accepted, revised)
- **Deciders:** my-tube-bot (draft), owner (review 2026-12-09)
- **Relates to:** ADR-007 (encrypted object format), issues #31/#32 (providers), #34 (sync engine implementation)

## Context

Spec §5.4 requires sync on library open, periodically, after local changes,
and on manual trigger, across devices that may be offline for long periods.
§5.5 requires conflict detection with enough revision information, and
**no silent overwrite** — never last-write-wins when it could discard user
changes. §14.1 item 3 requires: object naming, revisions, atomic updates,
conflict handling, and recovery from interrupted synchronization — documented
before implementation.

Constraints: no backend (§5.2), providers are plain object stores; S3 offers
conditional PUT (`If-Match`) and object listing; WebDAV offers `If-Match` on
PUT in practice but support varies.

## Decision

### Object model

Every library prefix holds:

- **A sharded manifest** (owner decision 3b, 2026-12-09 — sharded **from
  v1**, not deferred to v2), under the `manifest/` prefix, encrypted with
  ADR-007 containers:

```
manifest/
  root.bin           root manifest: format version, revision, deviceId,
                     changedAt, shard table (name -> per-shard etag + rev)
  tracks-0000.bin    entity shards; a shard holds up to 4096 entities of one
  tracks-0001.bin    collection, assigned by stable hash(entityId) so the
  playlists-0000.bin assignment never changes; shards split when full
  history-0000.bin   (a full shard splits into two; entity assignment is
  prefs-0000.bin     re-hashed with the shard count, one-time migration
                     within the same root revision)
```

  The root manifest is small (shard table only) and is the **commit point**:
  it references every shard by name and etag. Collections: tracks, playlists,
  history, prefs. Shard payloads are the serialized entity records described
  under Revisions.

- **Content objects** `<fileId>.bin` (ADR-007) — immutable audio/cover bytes.
  Named by the fileId referenced in the manifest; written **before** the
  manifest that references them.
- The MEK wrap blob (`keywrap.bin`, already specified by ADR-005/§6.2) — not
  part of sync (never re-uploaded on content changes).

### Revisions

The root manifest contains:

- `revision`: 64-bit monotonically increasing counter, bumped on every
  published change.
- `deviceId`: random 128-bit device identity, stable per device install.
- `changedAt`: change timestamp (informational only, never authoritative).
- The shard table: shard name → last-published etag + per-shard `rev`.

Per-entity records (inside shards) each carry: entity `id`, `rev` (per-entity
counter), `origin` (deviceId that last changed it), and a `deleted` flag
(tombstone). Additionally each mutable entity carries per-field change
vectors (see Merge) — for v1, a compact bitmask over the entity's field set,
recorded per `rev` bump, sufficient to decide field-level merge.

### Atomic update (publish)

1. Write any new content objects (idempotent PUTs).
2. Conditional PUT of each **changed shard** with `If-Match: <shardEtag>`
   (`*` for a new shard). A 412 here means another device published a
   conflicting shard → re-fetch that shard, merge (below), retry.
3. Conditional PUT of `manifest/root.bin` with `If-Match: <lastSeenEtag>`.
   **The root update is the commit point** — until it succeeds, the previous
   root (with its shard table and etags) remains authoritative.
   - **412 Precondition Failed** on root → someone else published first →
     re-fetch root, merge changed shards against the new shard versions,
     retry bounded (3 attempts), then surface conflict.
4. On success, delete tombstoned/unreferenced objects (including abandoned
   shards from split migrations) older than a grace period (see GC), then
   report.

An interrupted publish (crash, network loss) at any point leaves the old root
referencing the old shard etags — new/unreferenced shards are simply
garbage-collected. **No partial library is ever visible.** Fetching is
incremental: GET root, compare the shard table against the local cache, GET
only shards whose etag changed.

### Merge and conflict handling (no silent overwrite)

Merging local unpublished changes into a newly fetched remote shard/manifest
— **field-level from v1** (owner decision 4b, 2026-12-09):

- Per entity, per field: if only one side changed the field since the common
  parent revision → take that side. **Disjoint field changes on the same
  entity auto-merge** (e.g. one device edits title, another edits album).
- If **both** sides changed the same field since the common parent revision
  with different values → **conflict on that field**: the sync engine records
  both versions and flags the entity/field. UI (issue #44) presents it as
  "changed here and on another device" with both values; the user picks.
- Playlist membership: additive set union (added on one side only → kept);
  a removal colliding with a remote addition/removal of the same item is
  flagged as a conflict — never silently dropped.
- History/progress (append-only semantics, §11): union with per-record
  `origin`+`rev` dedupe — never conflicts.
- Play count: max of both plus flag if both advanced (informational).

Devices offline for weeks simply perform the same merge against the current
remote shards on next sync — revision counters are global (from the root
manifest), so long offline periods don't lose information, only lag it.

### Garbage collection

Content objects and manifest shards are referenced only by the current root
manifest. GC = list prefix, keep objects referenced by the current root,
delete tombstoned or unreferenced objects older than **7 days** (grace period
so concurrent readers finish downloads). GC runs opportunistically after a
successful root publish, rate-limited.

### Sync triggers (§5.4)

Open / periodic (15 min default while running, desktop; Android
work-manager-constrained) / after local change (debounced 30 s) / manual.
Status + errors surfaced via the interface (§5.4, issue #44).

## Consequences

- Sharded manifest from v1: incremental fetch (only changed shards), bounded
  per-object write size, and headroom far beyond 10⁴ entities. Cost: root
  manifest indirection (one extra GET per sync) and shard-split migration
  logic — accepted by owner decision 3b.
- Field-level merge: auto-merges disjoint edits, flags only true per-field
  collisions; more merge state per entity (field bitmask) than whole-record
  flags — accepted by owner decision 4b as the faithful reading of §5.5's
  "never silently discard".
- Root manifest is single-writer-at-a-time via conditional PUT; concurrent
  writers merge per shard.
- WebDAV servers without `If-Match` support fall back to GET-compare-PUT
  (small race window, detected on next sync as a conflict — never silent
  loss; documented as a degraded-mode risk).
- GC grace period means deleted content may remain on storage up to 7 days
  (encrypted anyway; acceptable per §6).

## Alternatives considered

- **Single whole-state manifest (draft):** simplest, but scales to ~10⁴
  entities and re-uploads everything on each publish — superseded by owner
  decision 3b (sharding from v1).
- **Whole-record conflict flags (draft):** flags entities even when the
  changed fields are disjoint, forcing needless user decisions — superseded
  by owner decision 4b (field-level merge from v1).
- **Per-entity objects + CRDT registers:** no conditional-PUT dependency,
  conflict-free — but pushes conflict semantics into opaque CRDT merges that
  can silently discard user intent, violating §5.5's spirit, and requires an
  index anyway. Rejected.
- **Append-only event log:** audit-friendly, but playback-time reads need a
  full replay or snapshot; snapshot = manifest again. Rejected for v1.
- **Last-write-wins with timestamps:** explicitly rejected (§5.5).

## Resolutions (owner review 2026-12-09)

1. Manifest sharding **from v1** — accepted with this revision (decision 3b);
   the draft's defer-to-v2 threshold is superseded.
2. **Field-level merge** from v1 — accepted with this revision (decision 4b);
   the draft's whole-record conflict flag is superseded.
3. GC grace period **7 days** — accepted as drafted (decision 5a).
