# Personal Space reliability audit

## Status

This is a partial implementation on `codex/reliability-audit`, based on `e9e6d1f`. Findings below were confirmed by tracing the source. The device observation came from the supplied brief. No Android or live Google Drive test ran in this workspace.

| Severity | Confirmed issue and impact | Before | After in this branch | Status |
| --- | --- | --- | --- | --- |
| High | Permanent deletion collected attachment paths only. The supplied test showed an image left behind after the note disappeared. | A recently removed note left an image that the 24-hour quarantine filter skipped. | Deletion collects inline images from the deleted records and their versions. Cleanup checks the current references in remaining records, drafts and versions before unlinking. | Fixed but runtime verification pending |
| High | The expiry worker unlinked attachments before removing records and did not check other owners. | An expiring record could remove ciphertext still used by another record. Standalone attachment expiry bypassed repository cleanup. | Manual deletion, Empty Recycle Bin and automatic expiry invoke the repository batch deletion path, including folder batches and standalone attachments. | Fixed but runtime verification pending |
| High | Attachment rows and ciphertext could diverge after a crash or unlink failure. The standalone path also attempted to overwrite ciphertext before unlinking it. | A failed operation could leave untracked ciphertext or a row pointing at damaged data. | A durable per-batch intent records candidate paths before the Room transaction commits. Post-commit cleanup is repeatable. Expiry maintenance revisits outstanding intents, including those whose batch has already been removed. | Fixed but runtime verification pending |
| High | Quarantine reused destination names and restore could overwrite a live file. The manifest was saved only after the moves. | A collision or interruption could lose an existing payload or leave a moved file without its metadata. | New quarantine files have unique names. Atomic manifest writes precede moves. Restore refuses destination collisions and inspection hides entries whose payload did not move. | Fixed but runtime verification pending |
| High | The local generation index silently appeared empty when missing or corrupt. | Valid retained archives stayed on disk but could disappear from the index. | Index writes use AtomicFile. Explicit verification or promotion can reconstruct valid, unindexed generation entries after archive verification and hash checks. Trimming refuses to run with untracked archives. | Fixed in the manager with runtime verification pending. The production source has no manager call site. |
| High | Scheduled Drive backup compared the current vault against a local backup fingerprint. Manual and scheduled uploads marked a successful response as verified. | A local write could suppress a remote retry. An accepted corrupt payload could be shown as verified. | Scheduled backup tracks its own verified fingerprint and checks that the remote file exists. Manual and scheduled uploads use separate temporary archives, serialize in one process, and compare the downloaded bytes with the validated local size and SHA-256 before reporting verification. Local archive validation runs before canonical replacement. | Fixed but runtime verification pending |
| Medium | Latest full backup replaced the existing remote file before checking uploaded bytes. | A post-upload integrity failure could be detected only after replacing the old copy. | Post-upload integrity failure is now reported. Last-known-good remote preservation through staged promotion still needs implementation and live verification. | Requires further implementation and live Drive testing |

Source tracing also confirmed that the baseline already protected soft-deleted attachment rows from the manual shared-path check, excluded reminders from backup creation and serialized restore installation with the media lock. The legacy seed reports contain historical results and do not establish current runtime behavior.

## Changes and regression coverage

- `de4c6b4` changes PersonalSpaceRepositoryImpl, MediaReferenceIndex, InlineImageStore and SyncWorkers. RecycleBinAndMediaDeletionTest adds cases for the recently deleted image, repeated deletion, expiry with a shared attachment, and deferred unlink retry.
- `20e2589` changes BackupGenerationManager and adds a corrupted-index recovery case in BackupGenerationTest.
- `629f982` changes OrphanQuarantineManager and adds a restore collision case in OrphanQuarantineTest.
- `acf15d4` changes BackupPackageManager, PersonalSpaceRepositoryImpl and SyncWorkers. BackupWhatsAppLikeTest and its fake Drive backend cover acceptance of corrupted bytes by the server followed by verification failure and retry.

The recycle bin continues to retain soft-deleted items for 30 days. The quarantine minimum age is still 24 hours and its empty operation remains explicit. The patch keeps the existing encryption, passwordless restore, single full Drive backup name and local-only reminders. No Room schema migration or backup format version change is needed. Existing databases and archives still need backward compatibility execution against the patched build. Signing, CI workflow configuration and supported architectures were left as configured.

## Verification

- **Verified on the worktree** — Git diff whitespace checks passed.
- **Blocked** — Both the baseline and final Gradle invocations stopped in the wrapper while downloading Gradle 8.10.2 from services.gradle.org. The Java process reported `Network is unreachable`. Unit tests, lint, debug APK build and connected instrumentation did not start.
- **Requires real-device testing** — Repeat the fresh-image deletion case on a device. Test process death around the journal and Room commit, Android WorkManager integration, application upgrades, low storage, and the full Drive retry, replacement and multi-device scenarios.
- **Requires user approval** — Automatic approval review rejected GitHub publication because it could not verify authorization to publish the changes. Local commits are available for review.

## Outstanding scope

The full repository audit and test matrix are incomplete. Quarantine recovery for an already corrupt legacy manifest or payloads left unindexed by older builds still needs implementation. Export and explicit empty operations still need coordination and failure reporting. The local generation manager needs production wiring and stronger promotion and rotation recovery. Drive staging and cross-device concurrency remain open. The scheduled fingerprint still does not hash media bytes and the fast path checks remote presence, not current remote content. The Drive verifier currently incurs a full readback per upload. Manual Drive backup now leaves the canonical local backup alone and writes only a temporary upload artifact. Canonical replacement still uses an in-place remote update, and existing duplicate remote files are not reconciled by the revised manual upload.

Restore and rollback recovery, version-only backup media, sync conflict and deletion propagation, stale references reintroduced by unsynchronized writers, general worker reliability, and large-screen architecture refactors remain to be investigated or tested. No release-readiness or zero-data-loss conclusion is supported by this run.
