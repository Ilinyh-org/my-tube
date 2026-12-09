# ADR-009: Library Access File Format

- **Status:** Accepted (owner review 2026-12-09; decisions: optional plaintext label, ".mtaccess" extension, v2 reserved fields pre-declared)
- **Date:** 2026-12-07 (draft), 2026-12-09 (accepted)
- **Deciders:** my-tube-bot (draft), owner (review 2026-12-09)
- **Relates to:** ADR-005 (key hierarchy / MEK wrap), ADR-008 (sync object model), issue #42

## Context

Spec §7 lets a library owner share a library by granting another user access
to its cloud storage location and handing them a separate **library-access
file**. That file must contain the information necessary to identify the
library and access its encrypted MEK, while containing **no plaintext
passwords, no plaintext MEKs, and no cloud credentials** (§7). §14.1 item 6
requires its exact versioned format and a secure import/export process before
implementation.

## Decision (proposed)

### Format v1: mytube-access JSON document

UTF-8 JSON, shared as a small file (conventional extension ".mtaccess"):

```json
{
  "format": "mytube-access",
  "version": 1,
  "libraryId": "b4f0...32 hex chars",
  "label": "My Music",
  "storage": {
    "provider": "webdav",
    "webdav": { "baseUrl": "https://cloud.example.com/remote.php/dav",
                "prefix": "lib-b4f0..." }
  }
}
```

S3 example of "storage":

```json
{ "provider": "s3",
  "s3": { "endpoint": "https://s3.example.com", "region": "us-east-1",
           "bucket": "mybucket", "prefix": "lib-b4f0...", "pathStyle": true } }
```

Fields:

- "format", "version" — envelope for evolution; unknown version implies a
  typed import error ("written by a newer app version"), never silent
  behavior.
- "libraryId" — the library's random 128-bit id (hex). Must match the
  libraryId bound inside the MEK wrap blob (ADR-005) — verified at import.
- "label" — optional human hint. Not required to be secret: it is chosen at
  share time by the owner for the recipient; the UI must warn not to put
  anything sensitive in it. May be empty.
- "storage" — exactly one provider block. Provider **type and location**
  only. **Never** credentials (§5.2: recipients configure their own), never
  the recovery key, never the password, never plaintext or wrapped MEK
  material (the wrap is fetched from storage, not carried in the file).

Integrity: JSON parse + strict field validation; no signature in v1 (the file
carries no secrets — tampering only redirects to a wrong location, and the
libraryId check fails at unlock). Corruption detection is covered by the
libraryId/MEK-wrap verification path.

### Export process

1. Owner invokes "Share library" on an unlocked library.
2. App writes the access file from the library's local configuration:
   libraryId, provider settings, prefix; label from a user prompt.
3. UI warns (per §7/§6.4 spirit): share the access file and any storage
   permissions through **different channels** than the password; the file is
   safe to hand over, the password is not.
4. The app never embeds or re-derives key material at export.

### Import process

1. Recipient opens the file in the app: parse, validate format/version.
2. App prompts for the recipient's **own cloud credentials** for that
   provider (stored only in platform secure storage, §6.6; never written
   back into any file or synced content).
3. Connectivity check via the provider's checkAccess (typed §5.3 errors
   surfaced: wrong creds, missing location).
4. App fetches the MEK wrap object ("keywrap.bin" under the library prefix)
   and verifies its embedded libraryId matches the file.
5. Recipient enters the library password → Argon2id (ADR-005) → unwrap MEK.
6. Library is added locally with the recipient's permission level determined
   by the storage credentials (read-only ⇒ browse/play; read/write ⇒
   upload/edit — §5.3). Sync follows ADR-008.

Failures at any step are typed and user-visible; no partial library is
registered.

## Consequences

- Sharing = storage-level permission + one small file + the password said
  out-of-band. No account system (§7).
- Access files are stable across password changes (wrap is fetched fresh at
  import; the file only points at it).
- Provider config changes (endpoint move) require re-sharing the file —
  acceptable v1 trade-off; a v2 could add a redirect object.

## Alternatives considered

- **Embedding the wrapped MEK in the file:** avoids one fetch but freezes the
  wrap; a password change (re-wrap in cloud) would desync the file — rejected.
- **Binary/CBOR with checksum:** compact but not inspectable; no secrets are
  present, so v1 prefers JSON legibility — may add CBOR in a later version
  behind the same version envelope.
- **Signed file:** no signing key exists that both sides hold (no accounts);
  signing adds nothing an attacker cannot strip — rejected for v1.

## Resolutions (owner review 2026-12-09)

1. Plaintext optional label — **accepted as drafted** (decision 6a).
2. Conventional extension ".mtaccess" — **kept as drafted** (decision 7a).
3. v2 redirect-object — reserved fields **pre-declared now** as drafted
   (decision 8a).
