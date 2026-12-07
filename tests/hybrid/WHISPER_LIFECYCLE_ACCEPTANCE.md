# Public saved-Whisper lifecycle acceptance

`app/src/androidTest/java/app/nottheomi/ai/WhisperLifecycleAcceptanceTest.java`
contains two Android acceptance methods. These call the actual
`RefinementJobService.refine`, `RefinementEngine`, `WhisperModel`, JNI backend,
`Recordings` SQLite/AES-GCM/AndroidKeyStore implementation and WAV/text exporters.
The first method also generates its live draft using the actual Vosk preview.

## Isolation contract

- A physical target must be `app.nottheomi.ai.acceptance`. The normal
  `app.nottheomi.ai` target is allowed only on a recognized Android emulator.
- Each method creates a UUID database and UUID key alias. A context wrapper rejects
  every other database name. It never calls `Recordings.get()` and never queries,
  replaces, recovers, clears, or deletes the existing singleton library.
- The tests can run on a populated acceptance package: only their newly created
  database and key alias are removed. No original-session rows are touched.
- No microphone, BLE, Activity, JobScheduler, service start/stop, ADB configuration,
  network permission, installation or production package operation is in this class.
- Tests refuse an active capture or refinement worker. Callers must separately
  ensure the chosen package/device is idle; these tests do not interrupt it.
- Native cancellation belongs to the inference worker. If its watchdog fails,
  the test retains the isolated database instead of closing storage beneath it.

## Fixture

Pinned upstream public JFK WAV SHA-256:
`59dfb9a4acb36fe2a2affc14bacbee2920ff435cb13cc314a08c13f66ba7860e`.
The tests validate the WAV format and hash before use. The controlled 41-second
fixture contains 11 seconds of JFK speech, 19 seconds of deliberate digital silence,
then the same 11 seconds of speech. This is a synthetic test layout, not missing
capture audio reconstruction. It crosses the production 30-second checkpoint
boundary while keeping both batches independently intelligible.

## Methods

1. `testSavedPublicAudioNativeCancelCheckpointReopenResume`
   - Persists each public PCM chunk before Vosk preview processing; saves/queues.
   - Observes the actual JNI transcription stack twice, requests cancellation,
     and proves no partial transcript/checkpoint was published.
   - The inference owner performs repeated close; cancel and drain times are printed.
   - Reopens the encrypted database, runs real Whisper to exactly one 30-second
     checkpoint, pauses, closes/reopens storage again, then resumes to completion.
   - Requires exactly two refined ciphertext rows, unchanged first checkpoint,
     original audio/live draft preservation, matching WAV/text exports and
     idempotent completed retry.
2. `testInterruptedPublicCaptureRecoveryFailureRetryPreservesCheckpoint`
   - Leaves a public capture unfinished, closes/reopens the store, and runs actual
     interrupted-session recovery twice to prove single queue creation.
   - Real Whisper commits the first checkpoint; explicit test-injected item failure
     persists across reopen, and explicit retry preserves that checkpoint.
   - The real refinement method completes only the remaining audio. Originals,
     exports, interrupted status and checkpoint ciphertext remain intact.

Both methods print only public fixture/status evidence. The second test's draft
and item failure are deliberately synthetic. Database reopen is **not** an abrupt
process kill, physical power-loss test, or real Android JobScheduler lifecycle test.
The first test's native stack observation is not an internal `whisper_full` hook.
Neither method captures live wearable or microphone audio.

## Build / run

Compile without interacting with a device:

```sh
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
ANDROID_HOME="$ANDROID_SDK_ROOT" \
ANDROID_SDK_ROOT="$ANDROID_SDK_ROOT" \
./gradlew --offline --no-daemon :app:compileDebugAndroidTestJavaWithJavac
```

The parent/operator owns installation, signing, the isolated emulator and explicit
ADB selection. After installing a matching application/test pair, run only this
class rather than the unrelated legacy singleton tests:

```sh
adb -P 5043 -s emulator-5580 shell am instrument -w -r \
  -e class app.nottheomi.ai.WhisperLifecycleAcceptanceTest \
  app.nottheomi.ai.test/android.test.InstrumentationTestRunner
```

For the disposable physical package, use the operator's explicit ADB port/serial
and `app.nottheomi.ai.acceptance.test/android.test.InstrumentationTestRunner`.
The application/test Gradle package IDs must already match; this document does not
change any package ID or authorize replacing a production installation. Allow a
whole-class timeout of at least 10 minutes on slower devices. A successful run must
report `OK (2 tests)`; compilation alone does not satisfy Android acceptance.

## Separate host evidence

The existing host suites test production logic with explicitly controlled doubles:

```sh
python3 tests/hybrid/run_host_checks.py
python3 tests/hybrid/run_job_checks.py
python3 tests/hybrid/run_failure_checks.py
python3 tests/whisper-java/run_host_checks.py
python3 tests/whisper-native/run_safety_tests.py
```

The added Linux host real-model probe builds the actual production CMake/JNI/Java
sources and uses three JFK-plus-silence windows (90 seconds), real cancellation,
in-memory checkpoint resume, repeated close and JNI checks:

```sh
python3 tests/whisper-native/run_real_lifecycle_probe.py --offline \
  --cache-dir /path/to/verified/.cache --timeout-seconds 450
```

It requires an explicit existing `TMPDIR`, local `libseccomp`, CMake, C++ compiler
and JDK17. It copies pinned public inputs read-only, denies network syscalls, and
writes source-bound JSON/log receipts under a fresh scratch directory. It does
**not** claim Android encryption/storage/device or JobScheduler acceptance.

Observed on baseline `16c445957d61c1c349eadfd3c74c4dbab4871eb7`: a real cancel
request returned immediately, while native worker drain took 28.43 seconds.
The probe preserves this observation; the 20-second diagnostic threshold is not
a production hard guarantee. Never free/reopen an in-flight model to hide a slow
drain. Production changes in other lanes need their own final-byte rerun.
