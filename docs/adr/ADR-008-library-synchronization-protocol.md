# ADR-008: Library Synchronization Protocol

- **Status:** Draft (owner-approved draft-first; spec §5.4, §5.5, §14.1 item 3)
- **Date:** 2026-12-05
- **Deciders:** my-tube-bot (draft), owner (review pending)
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

## Decision (proposed)

### Object model

Every library prefix holds exactly:

- **One manifest object** `manifest.bin` — the single serialized, encrypted
  (ADR-007) library state: tracks, playlists, preferences, history, plus the
  sync metadata below. Small (tens of KB for v1 library sizes).
- **Content objects** `<fileId>.bin` (ADR-007) — immutable audio/cover bytes.
  Named by the fileId referenced in the manifest; written **before** the
  manifest that references them.
- The MEK wrap blob (`keywrap.bin`, already specified by ADR-005/§6.2) — not
  part of sync (never re-uploaded on content changes).

### Revisions

The manifest contains:

- `revision`: 64-bit monotonically increasing counter, bumped on every
  published change.
- `deviceId`: random 128-bit device identity, stable per device install.
- `changedAt`: change timestamp (informational only, never authoritative).
- Per-entity records each carry: entity `id`, `rev` (per-entity counter),
  `origin` (deviceId that last changed it), and a `deleted` flag (tombstone).

### Atomic update (publish)

1. Write any new content objects (idempotent PUTs).
2. Conditional PUT of the manifest with `If-Match: <lastSeenEtag>` (S3) /
   `If-Match` or GET-then-PUT compare (WebDAV; both provider impls already
   expose etags).
   - **412 Precondition Failed** → someone else published first → re-fetch,
     merge (below), retry bounded (3 attempts), then surface conflict.
3. On success, delete tombstoned/unreferenced objects older than a grace
   period (see GC), then report.

Because only step 2 is non-idempotent, an interrupted sync (crash, network
loss) at any point leaves either the old or the new manifest — both valid
states. **No partial library is ever visible.**

### Merge and conflict handling (no silent overwrite)

Merging local unpublished changes into a newly fetched remote manifest:

- Per entity: if remote `rev` ≤ local parent `rev` and only local changed →
  keep local (fast-forward).
- If **both** sides changed the same entity since the common parent revision
  → **conflict**: the sync engine records both versions and flags the entity.
  UI (issue #44) presents it as "changed here and on another device" with
  both values; the user picks. Auto-merge only where fields are disjoint
  (e.g. play-count vs. title) — conservative field-level merge for v1:
  title/artist/album fields, playlist membership changes conflict as a unit.
- History/progress (append-only semantics, §11): union with per-record
  `origin`+`rev` dedupe — never conflicts.
- Play count: max of both plus flag if both advanced (informational).

Devices offline for weeks simply perform the same merge against the current
remote manifest on next sync — revision counters are global (from the
manifest), so long offline periods don't lose information, only lag it.

### Garbage collection

Content objects are referenced only by manifests. GC = list prefix,
keep objects referenced by the current manifest, delete tombstoned or
unreferenced objects older than **7 days** (grace period so concurrent
readers finish downloads). GC runs opportunistically after a successful
manifest publish, rate-limited.

### Sync triggers (§5.4)

Open / periodic (15 min default while running, desktop; Android
work-manager-constrained) / after local change (debounced 30 s) / manual.
Status + errors surfaced via the interface (§5.4, issue #44).

## Consequences

- Whole-state manifest keeps v1 simple; scales to ~10⁴ entities comfortably.
  Beyond that, sharding the manifest per collection is the natural v2.
- Single-writer-at-a-time via conditional PUT; concurrent writers merge.
- WebDAV servers without `If-Match` support fall back to GET-compare-PUT
  (small race window, detected on next sync as a conflict — never silent
  loss; documented as a degraded-mode risk).
- GC grace period means deleted content may remain on storage up to 7 days
  (encrypted anyway; acceptable per §6).

## Alternatives considered

- **Per-entity objects + CRDT registers:** no conditional-PUT dependency,
  conflict-free — but pushes conflict semantics into opaque CRDT merges that
  can silently discard user intent, violating §5.5's spirit, and requires
  N objects per library and an index anyway. Deferred.
- **Append-only event log:** audit-friendly, but playback-time reads need a
  full replay or snapshot; snapshot = manifest again. Rejected for v1.
- **Last-write-wins with timestamps:** explicitly rejected (§5.5).

## Open questions for review

1. Manifest size growth vs. v2 sharding threshold — accept ~10⁴ entities?
2. Field-level merge granularity (v1: whole-record conflicts outside
   history/progress) — sufficient for the spec's "never silently discard"?
3. GC grace period 7 days — right default?
