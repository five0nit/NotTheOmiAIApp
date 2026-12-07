# Omi companion policy: focused host checks

Run from the repository root with Python 3 and an installed JDK supporting Java 17:

```sh
python3 tests/omi-companion/run_host_checks.py
python3 tests/omi-companion/run_host_checks.py --negative-control
python3 tests/omi-companion/run_host_checks.py --scenario epoch_aba
```

The runner resolves the checkout from its own location. It directly compiles
`app/src/main/java/app/nottheomi/ai/OmiCompanionPolicy.java` together with
`OmiCompanionPolicyHostTest.java`, using `javac --release 17`, then executes the
production policy in a JVM. Only `OmiCompanionPolicy.Boundary` is faked. There are
no source-text-only behavioral assertions, Android stubs, downloads, third-party
test dependencies, Gradle builds, phone interactions, installs, or commits.

Temporary classes and mutation copies use Python's `tempfile.TemporaryDirectory`
with its default directory selection, honoring configured `TMPDIR`; no `/tmp`
path is hardcoded. They are removed on exit. The runner compares SHA-256
inventories before and after execution for the policy and this test directory,
rejecting concurrent input drift. Its final JSON reports actual scenario and
assertion counts, input hashes, cleanup, and the negative-control result.

## Executed contract coverage

- Wrong/unselected devices, conflicting event addresses and IDs, missing
  selections, stale association IDs, same-address reassociation, missing and
  revoked associations, and association-read exceptions.
- Default-off boundary input, disabled restoration, disarmed restoration, and
  re-enabling/rearming without an ignored event consuming throttle credit.
- A -> B -> A selection/request epochs: the old A request and completion remain
  invalid, while the new A epoch is valid. Null, empty, stale, and case-altered
  epochs are rejected; MAC matching remains case insensitive.
- Explicit `completedRequest` readback: current epoch/address, exact supplied ID,
  legacy absent ID, removed records, and wrong-address ID collisions. Validation
  alone must not request restoration.
- API below 31 ignores appearances without association reads or start requests;
  APIs 31/32 require matching string addresses; APIs 33/34/35/36 require the
  current ID, permit ID-only events, and reject conflicting supplied addresses.
- Duplicate throttling at time zero, just before and exactly at 10,000 ms;
  per-ID/address identity; clock rollback; disabled/disarmed/revoked state checked
  before throttling; failed/restricted starts also consuming throttle credit.
- `requestControlsRestore()` returning false or throwing runtime exceptions,
  permission-like `SecurityException`, background-restriction-like
  `IllegalStateException`, read failures, and later recovery.
- Disappearance produces no boundary calls, no restoration requests, and no
  throttle reset.
- `mayObserve` checks API, non-null association, enabled restoration, selected
  address, and fresh ID/address readback. Observation itself does **not** require
  `restoreEligible`; an observed but disarmed association still cannot restore.

For the current interface, `appeared` maps runtime failures inside its guarded
boundary operations to `UNAVAILABLE`. `selectedAssociation`, `completedRequest`,
and `mayObserve` propagate association-read failures to their callers instead of
inventing success; the tests assert that distinction. `api()` is a deterministic
fake value, matching the platform's SDK-level lookup, not a simulated failing
operation.

## Negative-control sensitivity

`--negative-control` first runs the unchanged production policy. It then removes
only `currentRequest`'s epoch guard from a **disposable source copy**, preserving
the address check, compiles that copy into a separate classes directory, and
executes `epoch_aba`. The required failure is:

```text
java.lang.AssertionError: EPOCH_ABA_STALE_REQUEST_REJECTED: expected=false, actual=true
```

The mutant JVM must exit 1 with that exact assertion, not a compile error or an
unrelated failure. The wrapper exits 0 only if the baseline passes and this
expected rejection is observed. Canonical production bytes are never modified.
If the production guard changes shape, update the runner's explicit mutation
anchor rather than weakening the expected behavioral failure.

## Evidence boundary

This is **changed-worktree ad-hoc host verification**, not the whole Android
suite. It proves policy decisions, readback fences, and calls to a fake boundary.
It does not prove Android default preference storage, association chooser UI,
CompanionDeviceManager callback dispatch/signatures, API 36 Android integration,
permissions, persistence across actual process death, foreground-service launch
eligibility, intent contents, service epoch revalidation, Bluetooth ownership,
threading, RF recovery, real device presence/disappearance, physical buttons,
audio, or battery behavior. In particular, a fake accepted restore request is
not evidence that an Android service or capture session started. The parent
adapter/service/UI integration and physical acceptance require separate checks.
