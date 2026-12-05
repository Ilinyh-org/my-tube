# ADR-007: Encrypted Object Storage Format

- **Status:** Draft (owner-approved draft-first; spec §14.1 item 2, §6.1, §12.3)
- **Date:** 2026-12-05
- **Deciders:** my-tube-bot (draft), owner (review pending)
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

## Decision (proposed)

### Container layout (v1)

```
magic        5 bytes  "MTENC"        — detect format vs. foreign objects
version      1 byte   0x01           — container version
reserved     2 bytes  0x0000         — future flags (e.g. header nonce mode)
fileId      16 bytes  random         — binds chunks to this file (anti-splice)
chunkCount   8 bytes  big-endian     — total plaintext chunks
chunkSize    4 bytes  big-endian     — plaintext bytes per chunk (power of 2,
                                        1 ≤ chunkSize ≤ 16 MiB; default 1 MiB)
lastSize     4 bytes  big-endian     — plaintext bytes in final chunk (1..chunkSize)
headerMac   24 bytes  Poly1305 tag   — AEAD over bytes [0, headerEnd−headerMac)
                                        key: header MAC key, nonce: header nonce
```

The header is followed by `chunkCount` chunks:

```
chunk_i = XChaCha20-Poly1305(key = fileKey,
                             nonce = headerNonce ⊞ i (XChaCha 24-byte counter),
                             aad = magic || version || fileId || i || chunkCount,
                             plaintext = plaintext_i)
```

`plaintext_i` is `chunkSize` bytes, except the last chunk which is `lastSize`
bytes. Ciphertext length = plaintext length + 16 (tag). Chunk byte offsets in
the stored object are computable from the header (fixed per-chunk overhead),
so **seeking = header read + range read of exactly one chunk** — no separate
index object is needed for v1.

### Key derivation (per ADR-005)

- `fileKey` and `headerMacKey`/`headerNonce` are derived from the library MEK
  via HKDF-SHA-256 with `fileId` as info — exact derivation chain is fixed in
  ADR-005's implementation; this ADR only fixes the container layout and the
  AAD/nonce construction.
- No per-file random nonce storage: the header nonce is the XChaCha20 nonce
  base; chunk nonces are `headerNonce ⊞ i` (counter addition in the 24-byte
  nonce per XChaCha20 usage guidance). Each `fileId` is random 128-bit, so
  cross-file nonce collision requires both equal `headerNonce` **and** equal
  `fileId` — the latter is cryptographically negligible.
- AAD binds magic, version, fileId, chunk index, chunkCount: chunk
  reordering, truncation, splice into another file, or version confusion all
  fail authentication.

### Object naming

Object names are `fileId` hex (32 chars) plus a `.bin` suffix, under the
library's opaque prefix — random per file (§6.1). Original filenames never
leave the device except encrypted inside metadata objects.

### Partial reads and seeking (§12.3)

1. Range-read the first 64 header bytes; verify magic/version/headerMac.
2. Given a plaintext offset `o`: chunk index `i = o / chunkSize`, the chunk's
   stored range `[64 + i*(chunkSize+16), …+chunkSize+16)`.
3. Range-read that range, decrypt, verify tag, slice plaintext.

Providers returning 200 for Range requests must be tolerated (both our
provider implementations already accept 200-or-206).

### Recovery and versioning

- Unknown `version` → provider surfaces a typed error; the app shows
  "library written by a newer app version" rather than corrupting data.
- Interrupted uploads are harmless: unreferenced objects are not part of the
  manifest (ADR-008) and are garbage-collected.

## Consequences

- 16 bytes overhead per 1 MiB chunk (~0.0015%) plus one 64-byte header.
- Fixed chunk size per file is recorded in the header, so future versions may
  vary it without a format break.
- Re-encrypting a file in place requires full rewrite (expected; files are
  immutable content per ADR-008 anyway).

## Alternatives considered

- **Whole-file AEAD (single nonce):** simple, but no partial reads/seeking
  (§12.3 violation) — rejected.
- **Separate index object with per-chunk offsets:** allows non-uniform chunk
  sizes, but adds a second object per file, a consistency problem, and a
  remote read before the header; v1 does not need it — deferred.
- **STREAM/SIV constructions:** attractive misuse-resistance, but adds a
  construction not yet in the approved stack (BouncyCastle XChaCha per
  ADR-005 is already implemented and reviewed) — rejected for v1; may be
  revisited at ADR review.

## Open questions for review

1. Default chunk size 1 MiB — right balance between range-read granularity
   and per-chunk overhead? (FLAC ~40 % of a 1 MiB chunk per second of audio.)
2. Should the header be encrypted (hidden fileId/chunkCount) rather than
   only authenticated? Leak surface is tiny; cost is an extra decrypt before
   every seek. Draft: authenticated-only.
