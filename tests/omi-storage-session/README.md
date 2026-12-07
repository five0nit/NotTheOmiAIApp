# Historical-import coordinator host checks

Run from the repository root:

```sh
python3 tests/omi-storage-session/run_host_checks.py
python3 tests/omi-storage-session/run_host_checks.py cancelled_batch refresh_generation mismatch_sequence mismatch_ring mismatch_generation stale_batch secondary_while_saving
python3 tests/capture/run_host_checks.py --service-only
python3 tests/omi-capture/run_host_checks.py
python3 tests/hybrid/run_job_checks.py
```

The coordinator runner compiles **the complete, unchanged production
`OmiStorageSession.java`**. Each scenario runs in a fresh Java 17 JVM. It writes
an external JSON receipt containing the exact source/harness SHA-256 values,
commands, complete output, individual results, counts and a source-unchanged
check. `--receipt /absolute/path/outside/repository.json` selects the receipt.

## Boundary doubles and evidence limits

- `OmiBle.java` records bounded commands and exposes explicit transport generation,
  storage readiness and controls mode. A rejected read emits a terminal failure
  callback. It is not a second BLE/protocol implementation.
- `OmiStorageImporter.java` blocks on a controlled latch before returning a
  synthetic committed/duplicate result or raising a configured exception. The
  test joins the actual coordinator worker, rather than assuming that importer
  return means teardown completed. This does **not** prove encryption, real
  decoding, archive durability or real importer behavior.
- Small Android/service doubles observe application-context use, bounded wake
  ownership and refinement exclusion/resumption. They provide no Android runtime,
  native lifecycle or physical-device acceptance evidence.
- The importer payload and identity are explicitly synthetic; no recording or
  private account data is used. No test commands reach a device or network.

The coordinator tests cover explicit first refresh, inactive/status-only states,
phone/wearable-live exclusion, controls mode, exact packet bounds (including the
unsigned cursor high range), queued/in-flight cancellation, already committed
cancellation outcomes, failure/retry, duplicate cursor progress, lifecycle/source
replacement, generation and ring identity, rejected transfers, stale response
scrubbing and terminal mismatched-response disposition. Controlled latches and
bounded joins replace sleeps in this new harness.

Firmware compatibility is owned by production `OmiBle` and its separate protocol
harness. The coordinator deliberately consumes `StorageState.canImport`; it does
not fabricate protocol compatibility from firmware strings or duplicate the
`3.0.24`/`0F` decision here. Unknown/future firmware is represented as status-only.

## Failure interpretation

All coordinator scenarios run even after a failure, and any failure returns a
nonzero exit code. Assertions remain enabled for unsafe/undesired behavior; this
runner does not whitelist known bugs. In particular:

- A refresh submission alone must not authenticate a prior-generation snapshot
  or preserve its connection-local continuation cursor.
- A mismatched response for the current pending request must release busy and
  expose a terminal outcome, not wait forever for a transfer already delivered.
- Rejected/retired/extra response bytes must be scrubbed without advancing or
  cancelling a successor source or corrupting the active writer's payload.

Service integration checks separately assert exact attach/detach/update/batch/
failure dispatch, old-listener epoch fencing and live Start refusal while import
is busy. The hybrid job runner checks that import exclusion blocks schedule,
retry and native/store dispatch, then restores eligibility after import ends.
