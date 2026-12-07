# Transcript provider host checks

Compile and execute the **complete, unchanged working-tree sources**:

- `app/src/main/java/app/nottheomi/ai/TranscriptShareProvider.java`
- `app/src/main/java/app/nottheomi/ai/TranscriptEmail.java`
- `app/src/main/java/app/nottheomi/ai/TranscriptAttachmentSnapshot.java`

There is no extracted provider method, rewritten provider model, mocked snapshot, Gradle
build, network operation, device operation, installation, or commit. Snapshot creation,
AES-GCM authentication, bounded chunks, filesystem cleanup, provider executors, and
provider reader-lease control flow all execute from production source. The exact
`Recordings.withSavedReader` interface and method body are extracted unchanged into
the store double at compile time.

## Run

From the repository root:

```sh
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
  python3 tests/transcript-attachment/provider-host/run_host_checks.py
```

Repeat the suite, validate regression sensitivity, and save a source-bound receipt:

```sh
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
  python3 tests/transcript-attachment/provider-host/run_host_checks.py \
  --repeat 3 --negative-controls \
  --receipt tests/transcript-attachment/provider-host/last-run.json
```

Use `--scenario writer_capacity` (or another scenario listed by `--help`) for a focused
run. The runner uses Java 17 source/bytecode compatibility. `JAVA_HOME` selects the
JDK; otherwise `java` and `javac` come from `PATH`.

An installed Android SDK `android.jar` supplies **compile-only, unexecuted** signatures
for UI/package-manager types. Supply `--android-jar PATH`, set `ANDROID_HOME` or
`ANDROID_SDK_ROOT`, or use the local default
`~/.openclaw/workspace/.android-sdk`. No SDK download occurs. Runtime classes put
explicit test doubles before the SDK jar. Reaching untested UI operations fails rather
than silently emulating them.

Each scenario runs in a fresh JVM, so provider static maps, expiry executor, and writer
pool are never reset or replaced through reflection. Reflection only reads the actual
writer executor to check bounded capacity and eventual idleness. Compilation products
and synthetic cache files use `tempfile.TemporaryDirectory`, honoring `TMPDIR`, and are
removed at exit. The optional receipt is ignored by Git.

## Coverage

| Scenario | Production behavior checked |
| --- | --- |
| `immutable_metadata` | Multi-chunk Unicode UTF-8 byte SIZE; duplicate, unknown, empty projections; original bytes after source mutation; repeated reads; one source export; ciphertext-only cache artifact |
| `labeled_selection` | Exact labeled export/name/size; immutable labeled bytes; missing labels fail without falling back |
| `deleted_query`, `deleted_open` | Deleted source fails query/open, revokes token, deletes snapshot, and does not disclose cached text |
| `permissions_tampering` | Same-process/external grant boundary; all non-read modes and mutation methods rejected; query/fragment/path/token/authority/scheme tampering denied even with a synthetic read grant |
| `expiry_boundary`, `scheduled_expiry` | Exact monotonic expiry boundary and real expiry-executor cleanup without further provider calls |
| `revoke_backpressure`, `cancel_backpressure`, `expiry_backpressure` | Controlled `Os.write` EAGAIN/poll path; lease held while blocked; revoke/cancel/expiry releases actual writer task; reliable error rather than successful EOF |
| `cancel_before_open` | Already-canceled open creates no descriptors or source lease |
| `pipe_flags` | Actual production libc bridge issues `F_GETFL` then `F_SETFL` on the same owned writer fd; retains existing flags and already-set `O_NONBLOCK`; exact snapshot content |
| `pipe_setup_failures` | `F_GETFL`/`F_SETFL` return `-1`, library/symbol linkage failure, and invocation exception all close both pipe ends with fixed error before worker/lease/write/listener activity; fresh opens recover original immutable bytes |
| `writer_capacity` | Four blocked writers, fifth rejected without descriptor/listener leakage, no queued work, revocation frees capacity for a new successful read |
| `lease_success_partial` | Lease held during every partial write; EINTR retry; direct saved-reader action without audio export; success releases lease; exact text |
| `lease_write_failure`, `lease_metadata_failure`, `closed_recipient` | Write failure, metadata failure, and recipient close release leases; fixed reliable errors; no audio payload read |
| `saved_reader_action` | Exact production callback body: concurrent deletion excluded without holding store monitor; action failure, success and ACTIVE rejection release leases; deleted source cannot invoke action |
| `single_preparation`, `grant_capacity` | Only one preparation, at most sixteen active snapshots, reservation/capacity reuse |
| `preparation_failures` | Partial export failure, >16 MiB rejection, interruption, cache cleanup and preparation-slot recovery |
| `empty_recreate`, `invalid_requests` | Empty successful stream, source lease even for empty payload, provider recreation preserves active snapshot, invalid/UI-thread preparation rejected |
| `attachment_intent` | Real `TranscriptEmail.attachmentIntent`: exact explicit component, ACTION_SEND, `text/plain` Intent and ClipData MIME, one exact URI, constant non-transcript body, only expected extras, exact flags `1` (read grant only) |

Every scenario also verifies drained writer tasks, closed descriptors, balanced source
leases, zero audio payload reads, and no remaining cache artifacts after cleanup.
The runner parses assertion receipts and checks source hashes did not change during
execution; a concurrent production edit requires a rerun. Receipts also bind the host
runner/doubles/tests, build configuration, and compile-only Android jar by SHA256.

## Explicit doubles and limitations

- **`Recordings`** is an in-memory store double except its exact extracted production
  `ReaderAction` / `withSavedReader` method. Metadata acquisition, lease counters,
  deletion exclusion, and selected/labeled exports are controlled synthetic primitives;
  real SQLite, Keystore and source authentication are not exercised here. The runner
  binds the receipt to the full store source hash. Attempted audio export is counted
  and fails. Real-store callback/deletion tests also exist in `TranscriptEmailTest`,
  but must be run separately on Android.
- **`ParcelFileDescriptor` / `Os`** use explicit in-memory reliable-pipe endpoints.
  Backpressure is injected as EAGAIN, not inferred from JVM pipe capacity. `poll`
  takes a short bounded host sleep. The production nonblocking/error/cancellation loop
  really runs; native Linux/Android fd ownership, syscall semantics, Binder transport,
  and cross-process blocking are **not verified**.
- **`com.sun.jna.NativeLibrary` / `Function`** are explicit boundary doubles, not a
  reimplementation of the provider's setup logic. The unchanged production
  `makeNonblocking` method executes against controlled native return values. The
  double rejects wrong library/symbol names, non-int arguments and non-writer fds.
  Android libc loading, actual JNA marshalling/ABI and kernel `fcntl` are **not verified**.
  The `Os` double intentionally has no API-30 `fcntlInt` method.
- **`Context`, `Binder`, `Uri`** model exact URI identity and a synthetic external
  caller/read-grant set. No actual Android grant delivery or permission enforcement
  by the OS is claimed.
- **`SystemClock`** is controlled monotonic time; the production expiry scheduler still
  uses its real host thread. These are tested separately.
- **`Intent`, `ClipData`, cursor/value types** retain values for assertions. Only
  `attachmentIntent` executes from `TranscriptEmail`; chooser/package discovery,
  Activity lifecycle, Handler delivery, Android IPC, Gmail/email-client behavior,
  and device acceptance remain unverified.
- Ciphertext marker absence is a limited provider integration check, not a standalone
  cryptographic proof. The actual helper uses the host JCE AES-GCM implementation.
  Dedicated helper tests live outside this subtree and are separately owned.

## Regression controls

`--negative-controls` compiles explicitly labeled, disposable source mutations under
its temporary directory **after** the unchanged-source suite passes. No repository
production file is edited. Each mutation must fail a test assertion:

1. Unknown/null SIZE.
2. Labeled mode falling back to current text.
3. Bypassing the source lease around snapshot delivery.
4. Wrong ClipData MIME.
5. Discarding existing pipe flags instead of adding `O_NONBLOCK`.
6. Ignoring `F_SETFL` failure and submitting an unsafe writer.

These are rejection tests, not passing production executions, and their count is
reported separately. The receipt contains scenario runs/assertions, source SHA256s,
negative-control rejection reasons, and limitations. Regenerate it after parent
integration or any production change.

## API-26 nonblocking setup compatibility

The local SDK `platforms/android-34/data/api-versions.xml` declares
`Os.fcntlInt(FileDescriptor,int,int)` since API 30. It does not expose `fcntlLong`
or `ioctlInt` as public alternatives. `ParcelFileDescriptor.getFd` is API 12,
`createReliablePipe` API 19, and `OsConstants.F_GETFL`/`F_SETFL`/`O_NONBLOCK` API 21.

Production therefore uses the existing packaged JNA dependency to invoke libc
`fcntl` with int fd/command/flag arguments. It reads flags and adds `O_NONBLOCK`
before publishing the writer to revocation/cancellation or submitting any worker.
Native setup failures fail closed through the existing descriptor cleanup. There
is no blocking fallback, hidden-API reflection, new dependency, native-source edit,
API suppression, or minSdk change. Reliable pipes, bounded poll/write execution,
reader leases, immutable authenticated snapshots, and cleanup paths are unchanged.

Compatibility verification from this repository root:

```sh
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
  python3 tests/transcript-attachment/provider-host/run_host_checks.py \
  --android-jar "$ANDROID_SDK_ROOT"/platforms/android-34/android.jar \
  --repeat 2 --negative-controls \
  --receipt tests/transcript-attachment/provider-host/compat-run.json

JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
ANDROID_HOME="$ANDROID_SDK_ROOT" \
  ./gradlew -Dorg.gradle.java.home=/usr/lib/jvm/java-17-openjdk-amd64 \
  --offline --no-daemon --max-workers=2 lintDebug
```

Lint compiles against the real Android/JNA signatures and checks the minSdk API
surface; it does not establish Android runtime/native-kernel acceptance. No emulator,
ADB, phone, installation, or email-client operation is part of these commands.
