#!/usr/bin/env python3
"""Unchanged production OmiStorageSession with explicit host boundary doubles.

No Android, BLE, encrypted-store, Opus or device-acceptance claims. Every case
gets its own JVM; controlled latches and bounded thread joins, no timed sleeps.
All cases run even if a prior assertion fails, retaining source-bound receipts.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
SOURCE = ROOT / 'app/src/main/java/app/nottheomi/ai/OmiStorageSession.java'
SCENARIOS = (
    'readiness', 'live_refusal', 'bounds_one', 'bounds_exact', 'bounds_over', 'bounds_high',
    'cancel_queued', 'cancelled_batch', 'committed', 'duplicate_committed',
    'cancel_saving', 'cancel_after_commit', 'save_failure', 'linkage_failure',
    'transfer_failure', 'rejected_transfer', 'replace_queued', 'replace_saving',
    'detach_saving', 'generation_saving', 'stale_view', 'refresh_generation',
    'ring_change', 'mismatch_sequence', 'mismatch_ring', 'mismatch_generation',
    'stale_batch', 'secondary_while_saving',
)
STUBS = {
    'android/content/Context.java': '''package android.content;
public class Context {
 public final Context application; public int applicationCalls;
 public Context(){application=new Context(true);} private Context(boolean app){application=this;}
 public Context getApplicationContext(){applicationCalls++;return application;}
 public <T>T getSystemService(Class<T> type){
  if(type!=android.os.PowerManager.class)throw new AssertionError("unexpected system service");
  return type.cast(new android.os.PowerManager());
 }
}''',
    'android/os/PowerManager.java': '''package android.os;
public class PowerManager {
 public static final int PARTIAL_WAKE_LOCK=1;public static volatile int held,acquires,releases;
 public static volatile long timeout;
 public WakeLock newWakeLock(int kind,String tag){
  if(kind!=PARTIAL_WAKE_LOCK||!tag.equals("NotTheOmiAIApp:storage-import"))throw new AssertionError("unexpected wake lease");
  return new WakeLock();
 }
 public static class WakeLock {
  private boolean held,referenceCounted=true;
  public void setReferenceCounted(boolean value){referenceCounted=value;}
  public void acquire(long millis){
   if(referenceCounted||held||millis!=120000)throw new AssertionError("unbounded or duplicate wake ownership");
   held=true;PowerManager.held++;acquires++;timeout=millis;
  }
  public boolean isHeld(){return held;}
  public void release(){if(!held)throw new AssertionError("double release");held=false;PowerManager.held--;releases++;}
 }
}''',
    'app/nottheomi/ai/CaptureService.java': 'package app.nottheomi.ai; public class CaptureService { public static volatile boolean active; }',
    'app/nottheomi/ai/OmiCaptureService.java': 'package app.nottheomi.ai; public class OmiCaptureService { public static volatile boolean active; }',
    'app/nottheomi/ai/RefinementJobService.java': '''package app.nottheomi.ai;
public final class RefinementJobService {
 public static volatile int pauses,schedules;
 public static void pauseForCapture(){
  if(!OmiStorageSession.busy())throw new AssertionError("pause without import ownership");pauses++;
 }
 public static void schedule(android.content.Context context){
  if(OmiStorageSession.busy()||android.os.PowerManager.held!=0)throw new AssertionError("resume before writer teardown");schedules++;
 }
}''',
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('scenarios', nargs='*')
    parser.add_argument('--receipt', type=Path, help='write JSON receipt outside repository')
    args = parser.parse_args()
    chosen = args.scenarios or list(SCENARIOS)
    unknown = set(chosen) - set(SCENARIOS)
    if unknown:
        parser.error(f'unknown scenarios: {sorted(unknown)}')
    if len(chosen) != len(set(chosen)):
        parser.error('duplicate scenarios are not allowed')
    if args.receipt and args.receipt.resolve().is_relative_to(ROOT):
        parser.error('receipt must be outside repository')
    receipt_path = args.receipt or Path(tempfile.mkdtemp(prefix='hermes-verify-omi-storage-session-receipt-')) / 'receipt.json'
    files = [SOURCE, *sorted(HERE.glob('*.java')), Path(__file__).resolve()]
    snapshots = {path: path.read_bytes() for path in files}
    receipt = {
        'scope': 'host coordinator only; explicit Android, transport, importer and service doubles; not device/storage acceptance',
        'source_sha256': {str(path.relative_to(ROOT)): hashlib.sha256(data).hexdigest() for path, data in snapshots.items()},
        'scenarios': [], 'status': 'failed', 'commands': [],
    }
    def command(argv):
        result = subprocess.run(list(map(str, argv)), capture_output=True, text=True, timeout=20)
        receipt['commands'].append({'argv': list(map(str, argv)), 'returncode': result.returncode,
                                    'stdout': result.stdout, 'stderr': result.stderr})
        return result
    try:
        with tempfile.TemporaryDirectory(prefix='hermes-verify-omi-storage-session-') as directory:
            directory = Path(directory)
            sources = []
            for name, text in STUBS.items():
                path = directory / 'src' / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text)
                sources.append(path)
            # Complete production source is passed unchanged to javac, not rewritten/extracted.
            result = command(['javac', '--release', '17', '-d', directory / 'classes',
                              *sources, SOURCE, *sorted(HERE.glob('*.java'))])
            if result.returncode:
                raise AssertionError('compilation failed:\n' + result.stdout + result.stderr)
            for case in chosen:
                result = command(['java', '-cp', directory / 'classes', 'app.nottheomi.ai.OmiStorageSessionHostTest', case])
                match = re.fullmatch(r'OmiStorageSessionHostTest PASS ' + re.escape(case) + r': (\d+) assertions\n', result.stdout)
                passed = result.returncode == 0 and match is not None and not result.stderr
                receipt['scenarios'].append({'name': case, 'passed': passed,
                    'assertions': int(match[1]) if match else None, 'stdout': result.stdout, 'stderr': result.stderr})
                print(result.stdout, end='')
                if not passed:
                    print(f'FAIL {case}:\n{result.stderr}', end='')
            receipt['passed'] = sum(row['passed'] for row in receipt['scenarios'])
            receipt['failed'] = sum(not row['passed'] for row in receipt['scenarios'])
            receipt['count'] = len(receipt['scenarios'])
            if receipt['count'] != len(chosen):
                raise AssertionError('incomplete scenario execution')
            receipt['status'] = 'passed' if not receipt['failed'] else 'failed'
    finally:
        receipt['sources_unchanged'] = all(path.read_bytes() == data for path, data in snapshots.items())
        if not receipt['sources_unchanged']:
            receipt['status'] = 'failed'
            receipt['source_error'] = 'bound source changed during verification; rerun against final source'
        receipt_path.parent.mkdir(parents=True, exist_ok=True)
        receipt_path.write_text(json.dumps(receipt, indent=2) + '\n')
        print('Source-bound receipt: ' + str(receipt_path))
    print(f"OmiStorageSession host: {receipt['passed']} passed, {receipt['failed']} failed / {receipt['count']} scenarios; source unchanged={receipt['sources_unchanged']}")
    return 0 if receipt['status'] == 'passed' else 1


if __name__ == '__main__':
    raise SystemExit(main())
