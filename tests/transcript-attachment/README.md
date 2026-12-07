# Immutable transcript attachment checks

Run from the repository root, without network or device access:

```sh
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 python3 tests/transcript-attachment/run_snapshot_checks.py
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 python3 tests/transcript-attachment/provider-host/run_host_checks.py --repeat 2 --negative-controls --receipt tests/transcript-attachment/provider-host/last-run.json
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ANDROID_HOME="$ANDROID_SDK_ROOT" ./gradlew --offline --no-daemon --max-workers=2 :app:compileDebugJavaWithJavac :app:compileDebugAndroidTestJavaWithJavac
```

The snapshot suite executes the actual production helper with host AES-GCM and filesystem APIs under a 48 MiB maximum heap. It covers empty/chunk boundaries, mixed UTF-8 writes, long labeled content, source mutation, partial source failures, cancellation, the exact 16 MiB cap, tampered tags/ciphertext, truncation/append/reordering, cross-key substitution, concurrent close, repeat reads, late damage, ciphertext-only cache and scoped orphan cleanup. Fixtures and compiled classes live in a disposable directory honoring `TMPDIR`.

The [provider host suite](provider-host/README.md) executes full production provider/email/helper sources with explicit Android/store doubles, plus the exact extracted `Recordings.withSavedReader` body. Its receipt records production source hashes and separates regression-rejection controls from passing executions.

`app/src/androidTest/java/app/nottheomi/ai/TranscriptEmailTest.java` contains real Android pipe and isolated encrypted synthetic-store tests, including immutable current/labeled selection after mutation, duplicate SIZE projections and direct reader lease deletion/action-failure behavior. Java compilation is **not** execution of those instrumentation tests. Run them separately on an approved disposable Android target; no device or Gmail acceptance is implied by either host suite.

## Production bounds and lifetime

- One worker preparation; 2-minute cooperative preparation deadline; 128 MiB disk reserve.
- 64 KiB independently authenticated AES-GCM chunks; at most 16 MiB plaintext per snapshot.
- At most 16 live grants and four nonqueued writer tasks.
- Exact sealed UTF-8 byte size and explicit `text/plain` ClipData MIME.
- Per-snapshot random in-memory AES key; random URI token; 15-minute maximum monotonic validity.
- Successful source export and full snapshot authentication precede publication. Full authentication precedes first output, and each emitted chunk is authenticated again.
- Only ciphertext files; revocation/expiry deletes the snapshot and clears its owned key. Process death loses tokens/keys; startup removes orphan ciphertext. An unlink failure leaves ciphertext only, retried at startup.
- Snapshot reads retain a saved-source lease to exclude deletion, but do not reread mutable transcript/audio payloads. Already-copied recipient bytes cannot be recalled.

Real Android Binder/grants, kernel pipe behavior, Keystore integration and Gmail draft persistence remain separate runtime acceptance gates.
