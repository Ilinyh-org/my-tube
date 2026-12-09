# ADR-007: Encrypted Object Storage Format

- **Status:** Accepted (owner review 2026-12-09; decisions: chunk size 1 MiB, header fully encrypted)
- **Date:** 2026-12-05 (draft), 2026-12-09 (accepted, revised)
- **Deciders:** my-tube-bot (draft), owner (review 2026-12-09)
- **Relates to:** ADR-005 (key hierarchy — file keys, per-file nonce derivation)

## Context

Spec §14.1 item 2 requires a **versioned chunk-based authenticated-encryption
format that supports partial reads and seeking**, for every byte a device
uploads: audio, cover art, and metadata objects. §6.1 adds that object names
and paths must not reveal private information. §12.3 requires seeking without
a complete download, and §6.5 requires downloaded files to stay encrypted at
rest and be decrypted in memory only.

The two storage providers (WebDAV, S3 — issues #31/#32, merged) both support
byte-range reads, which the format should exploit.

## Decision

### Container layout (v1)

```
magic        5 bytes  "MTENC"        — detect format vs. foreign objects
version      1 byte   0x01           — container version
reserved     2 bytes  0x0000         — future flags (e.g. header nonce mode)
headerNonce 24 bytes  random         — XChaCha20 nonce base; the header's own
                                        AEAD uses it directly, chunk i uses
                                        headerNonce ⊞ (i+1) (counter addition
                                        in the 24-byte nonce, per XChaCha20
                                        usage guidance)
encHeader   48 bytes  XChaCha20-Poly1305 ciphertext (32 bytes plaintext + 16
                        byte tag) over the inner header:
                          fileId      16 bytes  random (anti-splice binding)
                          chunkCount   8 bytes  big-endian
                          chunkSize    4 bytes  big-endian
                          lastSize     4 bytes  big-endian (1..chunkSize)
```

The header AEAD is:

```
headerAEAD = XChaCha20-Poly1305(key = headerKey,
                                nonce = headerNonce,
                                aad = magic || version || reserved)
```

The 80-byte outer header is followed by `chunkCount` chunks:

```
chunk_i = XChaCha20-Poly1305(key = fileKey,
                             nonce = headerNonce ⊞ (i+1),
                             aad = magic || version || fileId || i || chunkCount,
                             plaintext = plaintext_i)
```

`plaintext_i` is `chunkSize` bytes, except the last chunk which is `lastSize`
bytes. Ciphertext length = plaintext length + 16 (tag). The outer header is
fixed-size, so chunk byte offsets in the stored object remain computable
(`80 + i*(chunkSize+16)`) — **seeking = one range read of the 80-byte header
+ one range read of exactly one chunk**. Decrypting the 32-byte inner header
is a single in-memory AEAD open; it adds no extra round trip versus the
authenticated-only draft.

**Header encryption (owner decision 2b, 2026-12-09):** the header is fully
encrypted, not merely authenticated. The inner header (fileId, chunkCount,
chunkSize, lastSize) is invisible to storage providers and network observers;
only magic, version, and the random headerNonce are visible in clear. Note
that the object *name* is the fileId in hex (§6.1 opaque naming), so fileId is
not secret from someone who can already list the prefix — the encryption
removes it from object *content* and hides all size/structure metadata
(chunkCount, chunkSize, lastSize), so ciphertext length no longer reveals
plaintext audio duration or chunk geometry beyond the container.

### Key derivation (per ADR-005)

- `headerKey`, `fileKey`, and `headerNonce` are derived from the library MEK
  via HKDF-SHA-256. `headerKey` derivation does not use fileId as info (it
  must be computable before the inner header is decrypted); `fileKey` is
  derived with `fileId` as info (available from the object name and from the
  decrypted inner header). The exact derivation chain is fixed in ADR-005's
  implementation; this ADR fixes the container layout and the AAD/nonce
  construction.
- No per-file random nonce storage beyond the outer header: the header nonce
  is the XChaCha20 nonce base. Header uses nonce `headerNonce`, chunk i uses
  `headerNonce ⊞ (i+1)` — distinct nonces for every AEAD invocation in the
  container. Each `fileId` is random 128-bit, so cross-file nonce collision
  requires both equal `headerNonce` **and** equal `fileId` — the latter is
  cryptographically negligible.
- AAD binds magic, version, fileId, chunk index, chunkCount: chunk
  reordering, truncation, splice into another file, or version confusion all
  fail authentication. The header AAD binds magic/version/reserved, so a
  header from a different container version cannot be transplanted.

### Object naming

Object names are `fileId` hex (32 chars) plus a `.bin` suffix, under the
library's opaque prefix — random per file (§6.1). Original filenames never
leave the device except encrypted inside metadata objects.

### Partial reads and seeking (§12.3)

1. Range-read the first 80 header bytes; verify magic/version; decrypt
   `encHeader` with `headerKey` and verify its Poly1305 tag.
2. Given a plaintext offset `o`: chunk index `i = o / chunkSize`, the chunk's
   stored range `[80 + i*(chunkSize+16), …+chunkSize+16)`.
3. Range-read that range, decrypt with `fileKey`, verify tag, slice plaintext.

Providers returning 200 for Range requests must be tolerated (both our
provider implementations already accept 200-or-206).

### Recovery and versioning

- Unknown `version` → provider surfaces a typed error; the app shows
  "library written by a newer app version" rather than corrupting data.
- Interrupted uploads are harmless: unreferenced objects are not part of the
  manifest (ADR-008) and are garbage-collected.

## Consequences

- 16 bytes overhead per 1 MiB chunk (~0.0015%) plus one 80-byte header
  (64 in the authenticated-only draft; +16 bytes for the encrypted inner
  header's tag).
- One extra in-memory AEAD open per header read (every seek); no extra
  network round trip.
- Storage providers see only magic, version, and random nonces in header
  bytes; all structure metadata is confidential.
- Fixed chunk size per file is recorded in the inner header, so future
  versions may vary it without a format break.
- Re-encrypting a file in place requires full rewrite (expected; files are
  immutable content per ADR-008 anyway).

## Alternatives considered

- **Authenticated-only header (draft):** one AEAD verification fewer per
  seek, but leaves chunkCount/chunkSize/lastSize in clear — rejected by owner
  decision 2b (2026-12-09).
- **Whole-file AEAD (single nonce):** simple, but no partial reads/seeking
  (§12.3 violation) — rejected.
- **Separate index object with per-chunk offsets:** allows non-uniform chunk
  sizes, but adds a second object per file, a consistency problem, and a
  remote read before the header; v1 does not need it — rejected.
- **STREAM/SIV constructions:** attractive misuse-resistance, but adds a
  construction not in the approved stack (BouncyCastle XChaCha per ADR-005 is
  already implemented and reviewed) — rejected for v1.

## Resolutions (owner review 2026-12-09)

1. Default chunk size **1 MiB** — accepted as drafted (decision 1a).
2. Header **fully encrypted** — accepted with this revision (decision 2b);
   the draft's authenticated-only layout is superseded by the encrypted
   inner header above.
