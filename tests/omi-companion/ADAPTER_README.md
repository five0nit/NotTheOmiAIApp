# Companion Android adapter host checks

These additional checks leave `run_host_checks.py`,
`OmiCompanionPolicyHostTest.java`, and the policy README unchanged.

## Commands

From the repository root:

```sh
python3 tests/omi-companion/run_adapter_checks.py
python3 tests/omi-companion/run_adapter_checks.py --scenario stale_activity_result
python3 tests/omi-companion/run_adapter_checks.py --sdk-jar "$ANDROID_SDK_ROOT"/platforms/android-36/android.jar
```

Requirements: Python 3 and an existing JDK supporting `--release 17`. The SDK jar
is optional, local, and used only for signature compilation; it is never executed.
No Gradle, downloads, installations, phone access, or third-party dependencies.

The host runner compiles the actual production `OmiCompanion.java`,
`OmiCompanionService.java`, and `OmiCompanionPolicy.java`, with:

- `android-stubs/`: handcrafted Android boundaries with explicit CDM request,
  callback, observation, association-readback, removal, chooser, and service-start
  recording. CDM calls enforce minimum API gates. Injected exceptions are real
  exceptions, and fake callbacks invoke the production callback objects.
- `app-stubs/`: only `OmiControlsPersistence`, `OmiCaptureService`, and
  `OmiSettingsActivity`; these are not their production implementations.
- `OmiCompanionAdapterHostTest.java`: named executable behavior scenarios.

With `--sdk-jar`, a **separate compile** uses the actual SDK jar plus only the
three sibling-app stubs. No handcrafted `android.*` classes or host test enter
that compile. This independently checks production method overrides and Android
API signatures, rather than allowing handwritten framework stubs to validate
one another. API 36 event constants were inspected with `javap -constants`.

Temporary classes use `tempfile.TemporaryDirectory`, respecting configured
`TMPDIR`. All temporary classes are removed, including when behavior assertions
fail. Before/after SHA-256 inventories reject drift in production and test inputs.
The JSON summary reconciles named cases, pass/fail counts, assertion-attempt
counts, and JVM exit code. A failed scenario is **not** an expected-failure pass;
the runner exits 1. Optional SDK compilation still runs after behavioral failures.

## Coverage

- Constructor, saved-state restoration, polling/status and association checks do
  not call `associate`. Explicit consent requests contain one exact selected-MAC
  BLE filter, single-device selection, no profile, and no self-managed mode.
- API 26–32 `onDeviceFound` and API 33+ `onAssociationPending` /
  `onAssociationCreated` invoke the real production callbacks. Chooser launch
  deduplication, missing support, existing association, invalid selection,
  cancellation, stale epochs, wrong selection, A -> B -> A, malformed/self-managed
  callbacks, and callback-ID readback mismatch are exercised.
- `RESULT_OK` and a created callback without a real fake-system association cannot
  claim confirmation. The fake system registry is separate from callback payloads.
- API 31–35 observation uses the string overload; API 36 uses
  `ObservingDevicePresenceRequest` with the exact association ID. Switching off
  stops observations; selection changes stop old observation; self-managed and
  null-MAC records are excluded.
- Explicit removal disarms before system reads, observation stop, and
  disassociation. It removes only the selected target and rereads after removal.
  Failed disarm, unchanged records, restricted removal and failed readback cannot
  claim successful removal.
- Presence-service API guards, legacy and modern overloads, BLE/BT event kinds,
  null/invalid/stale IDs, active capture and standby flags, default-off/disarmed
  restoration, duplicate throttle, and no-action disappearance are tested.
- Each accepted presence obtains a fresh restore intent, forwards that exact
  object with its latest fake persisted epoch, and permits only
  `ACTION_RESTORE_CONTROLS`. Null, non-restore, revoked and throwing intent
  factories never reach `startForegroundService`; runtime launch restrictions
  produce no immediate retry. No non-foreground start or service stop is allowed.
- Readback, chooser-launch, observation, association and storage failures, plus
  detached/rotated activity ownership, are exercised.

## Reproduced and fixed chooser-result regression

Before the production fix, `stale_activity_result` failed with:

```text
java.lang.AssertionError: STALE_CHOOSER_RESULT_MUST_NOT_CANCEL_NEW_EPOCH: expected=true, actual=false
```

Reproduction using actual production adapter code and fake CDM callbacks:

1. Start an A association request and deliver `onAssociationPending`, launching
   its chooser with `REQUEST_ASSOCIATION`.
2. Call `selectionChanging()` before selecting B, then again before selecting A.
3. Explicitly start a new A association request. Its epoch differs, and its
   chooser has not opened yet.
4. Deliver the old chooser's `RESULT_CANCELED` to `activityResult`.
5. The **new** request becomes non-pending, rather than ignoring the old result.

The production fix retains the actual launched chooser's address/epoch separately
from the current pending request, saves both across Activity recreation, and
rejects overlapping chooser launches. Consuming an old chooser result cannot
retire a newer pending request. A new chooser may launch once the old result has
been consumed; its own Cancel retires only that request. Overlap rejection needs
another explicit tap, never an automatic retry. The captured-epoch CDM callbacks
separately reject stale A -> B -> A delivery.

The original failing scenario remains a normal regression, with additional
positive current-cancel, overlapping-chooser and explicit-retry assertions; no
expected-failure suppression is used. This is deterministic adapter-level
evidence, not proof of physical/UI reachability of every synthetic ordering.

## Evidence limits

This is host adapter/control-flow proof, **not Android runtime or physical-device
proof**. Mutable fake API levels do not simulate Dalvik/ART class loading, binder,
real callback ordering, lifecycle scheduling, permissions, or SDK behavior.
The real-SDK compile proves signatures only. Fake preferences do not prove
storage durability; fake restore factories do not prove actual persistence or
service-side epoch validation. Mocked capture/standby flags and recorded intents
do not prove BLE ownership, actual service startup, recording state, RF recovery,
buttons, audio, or battery behavior. Parent-owned Android compilation,
instrumentation, integration and device acceptance remain separate gates.
