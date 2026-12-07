#!/usr/bin/env python3
"""Compose unchanged OmiCaptureService + OmiBle + vendored Concentus on a JVM.

Only fixture dictionaries are extracted from sibling scripts via ast.literal_eval;
neither script is imported/executed. No Android SDK, Gradle, ADB or dependencies.
"""
import argparse
import ast
import pathlib
import re
import subprocess
import tempfile
import textwrap

ROOT = pathlib.Path(__file__).resolve().parents[2]
HERE = pathlib.Path(__file__).resolve().parent
SOURCE = ROOT / 'app/src/main/java'
ARCHIVE_SCENARIOS = ('startup_retry', 'sequence_loss', 'malformed_opus', 'link_recovery', 'disconnect_backoff',
                     'recovery_before_deadline', 'recovery_long_absence', 'startup_at_deadline', 'diagnostics',
                     'queue_overload_recovery', 'radio_gap_capacity_overlap')
CONTROLS_SCENARIOS = ('controls_battery', 'controls_idle', 'controls_start_exit', 'controls_toggle_exit',
                      'controls_stop_standby', 'controls_disconnect_drain', 'controls_disconnect_transition',
                      'controls_stop_backoff', 'controls_stale_gatt', 'controls_stale_listener',
                      'controls_live_buttons', 'controls_prepcm_stop', 'controls_fatal_stop')
CONTROLS_SCENARIOS += ('controls_media', 'capture_media')
CONTROLS_SCENARIOS += ('controls_triple', 'capture_triple', 'controls_triple_stale')
CONTROLS_SCENARIOS += ('controls_configuration_queue', 'capture_configuration_queue')
CONTROLS_SCENARIOS += ('controls_multi_taps', 'capture_multi_taps', 'controls_smart', 'capture_smart',
                       'controls_pause_start', 'capture_pause_start', 'controls_flashlight', 'capture_flashlight')
CONTROLS_SCENARIOS += ('controls_reject_phone', 'controls_reject_permission', 'controls_reject_notification',
                       'controls_stop_transition', 'controls_stop_intent_transition')
RESTORATION_SCENARIOS = ('restore_no_consent', 'restore_optin_unarmed', 'restore_null_armed',
    'restore_intent_armed', 'restore_capture_death', 'restore_capture_unarmed_death',
    'restore_failed_disarm_death', 'restore_destroy', 'restore_disconnect_stale', 'restore_toggle_aba',
    'restore_selection_mismatch', 'restore_duplicate_active', 'restore_commit_failure', 'restore_sync_failure', 'restore_sync_null',
    'restore_start_permission', 'restore_start_foreground', 'restore_start_notifications', 'restore_start_create', 'restore_bad_token',
    'restore_retiring_owner', 'restore_retiring_revoked', 'restore_retiring_denied', 'restore_no_owner_disconnect')
SEEDS = {'restore_null_armed': 'seed_controls', 'restore_intent_armed': 'seed_controls',
    'restore_capture_death': 'seed_capture', 'restore_capture_unarmed_death': 'seed_capture_unarmed',
    'restore_failed_disarm_death': 'seed_failed_disarm'}
SCENARIOS = ARCHIVE_SCENARIOS + CONTROLS_SCENARIOS + RESTORATION_SCENARIOS


def literal(path, name):
    tree = ast.parse(path.read_text())
    return ast.literal_eval(next(node.value for node in tree.body
        if isinstance(node, ast.Assign) and any(isinstance(t, ast.Name) and t.id == name for t in node.targets)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--scenario', choices=SCENARIOS + ('stop_backoff',), help='run one focused scenario (stop_backoff aliases disconnect_backoff)')
    parser.add_argument('--service-ref', help='negative-control service source from this local Git ref (read-only)')
    parser.add_argument('--restoration-only', action='store_true', help='run all lifecycle restoration regressions')
    parser.add_argument('--mutate-restoration', choices=('ignore-epoch', 'restore-capture', 'trust-failed-commit'),
                        help='disposable negative control; never changes the checkout')
    args = parser.parse_args()
    scenario = 'disconnect_backoff' if args.scenario == 'stop_backoff' else args.scenario
    scenarios = (scenario,) if scenario else (ARCHIVE_SCENARIOS if args.service_ref else SCENARIOS)
    if args.restoration_only and not scenario:
        scenarios = RESTORATION_SCENARIOS
    if args.service_ref and scenario in CONTROLS_SCENARIOS + RESTORATION_SCENARIOS:
        parser.error('--service-ref covers historical archive scenarios only; controls requires the current service API')
    stubs = literal(ROOT / 'tests/capture/run_host_checks.py', 'STUBS')
    stubs = {key: value for key, value in stubs.items() if not key.startswith('android/media/')}
    stubs.pop('app/nottheomi/ai/OmiCaptureService.java')  # Use the production composition owner.
    tree = ast.parse((ROOT / 'tests/omi-capture/run_host_checks.py').read_text())
    updates = next(node.value.args[0] for node in tree.body if isinstance(node, ast.Expr)
        and isinstance(node.value, ast.Call) and isinstance(node.value.func, ast.Attribute)
        and isinstance(node.value.func.value, ast.Name) and node.value.func.value.id == 'STUBS'
        and node.value.func.attr == 'update')
    stubs.update(ast.literal_eval(updates))
    stubs.update(literal(ROOT / 'tests/omi/run_button_ble_tests.py', 'SOURCES'))
    # Merge order: capture base -> Omi capture -> BLE -> composition overrides.
    # Context/PowerManager/clock must be overridden together below: the BLE-only
    # doubles have neither capture-owner counters nor this threaded Handler clock.

    stubs['android/app/Service.java'] = stubs['android/app/Service.java'].replace(
        'public void startForeground(int id,Notification n,int type){foregroundStarts++;}',
        'public void startForeground(int id,Notification n,int type){if(type!=16)throw new AssertionError("wrong FGS type");foregroundStarts++;}')
    for path in (HERE / 'stubs').rglob('*.java'):
        stubs[path.relative_to(HERE / 'stubs').as_posix()] = path.read_text()
    for path in (ROOT / 'tests/omi-capture/stubs').rglob('*.java'):
        stubs[path.relative_to(ROOT / 'tests/omi-capture/stubs').as_posix()] = path.read_text()
    stubs['android/app/Service.java'] = stubs['android/app/Service.java'].replace('START_NOT_STICKY=2', 'START_STICKY=1, START_NOT_STICKY=2')
    production = [SOURCE / 'app/nottheomi/ai' / name for name in
        ('OmiCaptureService.java', 'OmiBle.java', 'OmiStorageProtocol.java', 'ButtonEvent.java', 'ButtonGestures.java', 'HapticPatterns.java', 'OmiPcmQueue.java', 'LiveTranscript.java', 'CallVibrations.java', 'NativeCallState.java', 'PhoneCallReceiver.java', 'OmiControlsPersistence.java')]
    production += sorted((SOURCE / 'org/concentus').glob('*.java'))
    with tempfile.TemporaryDirectory(prefix='omi-composition-') as tmp:
        work = pathlib.Path(tmp)
        java, classes = work / 'src', work / 'classes'
        classes.mkdir()
        for name, value in stubs.items():
            target = java / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(textwrap.dedent(value))
        if args.service_ref:
            original = subprocess.run(['git', 'show',
                f'{args.service_ref}:app/src/main/java/app/nottheomi/ai/OmiCaptureService.java'],
                cwd=ROOT, check=True, capture_output=True, text=True, timeout=15).stdout
            replacement = work / 'negative-control' / 'OmiCaptureService.java'
            replacement.parent.mkdir()
            replacement.write_text(original)
            production[0] = replacement
            production = [p for p in production if p.name != 'OmiControlsPersistence.java']
            print(f'NEGATIVE CONTROL: service from {args.service_ref}; all other production sources from working tree.', flush=True)
        tests = [HERE / 'OmiCompositionHostTest.java']
        if any(s in CONTROLS_SCENARIOS + RESTORATION_SCENARIOS for s in scenarios):
            tests.append(HERE / 'ControlsCompositionHostTest.java')
        if any(s in RESTORATION_SCENARIOS for s in scenarios):
            tests.append(HERE / 'RestorationCompositionHostTest.java')
        if args.mutate_restoration:
            if args.mutate_restoration == 'restore-capture':
                filename = 'OmiCaptureService.java'
                old = 'return startSession(ACTION_CONTROLS, restore.getStringExtra("address"));'
                new = 'return startSession(ACTION_START, restore.getStringExtra("address"));'
            else:
                filename = 'OmiControlsPersistence.java'
                if args.mutate_restoration == 'ignore-epoch':
                    old = '&& preferences.getString(EPOCH, "").equals(intent.getStringExtra(EXTRA_EPOCH))'
                    new = '&& true'
                else:
                    old = 'return !persistenceFault && !inhibitor(context).exists() && '
                    new = 'inhibitor(context); return '
            index = next(i for i, p in enumerate(production) if p.name == filename)
            original = production[index].read_text()
            assert original.count(old) == 1, 'negative-control mutation anchor drift'
            replacement = work / 'negative-control' / filename
            replacement.parent.mkdir(exist_ok=True)
            replacement.write_text(original.replace(old, new))
            production[index] = replacement
            print(f'NEGATIVE CONTROL: {args.mutate_restoration} in disposable {filename}', flush=True)
        subprocess.run(['javac', '--release', '17', '-d', str(classes),
            *map(str, sorted(java.rglob('*.java'))), *map(str, production),
            *map(str, tests)], check=True, timeout=120)
        doubles_class = 'app.nottheomi.ai.CompositionDoublesHostTest'
        contract = subprocess.run(['java', '-cp', str(classes), doubles_class],
            capture_output=True, text=True, timeout=25)
        print(contract.stdout, end='', flush=True)
        if contract.stderr:
            print(contract.stderr, end='', flush=True)
        contract.check_returncode()
        counts = re.findall(r'CompositionDoublesHostTest PASS: (\d+) assertions;', contract.stdout)
        if len(counts) != 1:
            raise AssertionError('missing/duplicate composition-double contract receipt')
        doubles_assertions = int(counts[0])
        assertions = seed_assertions = 0
        for scenario in scenarios:
            test_class = ('RestorationCompositionHostTest' if scenario in RESTORATION_SCENARIOS else
                          'ControlsCompositionHostTest' if scenario in CONTROLS_SCENARIOS else 'OmiCompositionHostTest')
            fixture = work / scenario
            fixture.mkdir()
            if scenario in SEEDS:
                seed = subprocess.run(['java', f'-Domi.fixture.dir={fixture}', '-cp', str(classes),
                    'app.nottheomi.ai.RestorationCompositionHostTest', SEEDS[scenario]],
                    capture_output=True, text=True, timeout=25)
                print(seed.stdout, end='', flush=True)
                if seed.stderr: print(seed.stderr, end='', flush=True)
                seed.check_returncode()
                counts = re.findall(r'Restoration seed PASS \w+: (\d+) assertions;', seed.stdout)
                if len(counts) != 1: raise AssertionError('missing process-death setup receipt')
                seed_assertions += int(counts[0])
            result = subprocess.run(['java', f'-Domi.fixture.dir={fixture}', '-cp', str(classes), doubles_class, f'app.nottheomi.ai.{test_class}', scenario],
                capture_output=True, text=True, timeout=25)
            print(result.stdout, end='', flush=True)
            if result.stderr:
                print(result.stderr, end='', flush=True)
            result.check_returncode()
            counts = re.findall(rf'{test_class} PASS {re.escape(scenario)}: (\d+) assertions;', result.stdout)
            if len(counts) != 1:
                raise AssertionError(f'missing/duplicate assertion receipt for {scenario}')
            assertions += int(counts[0])
            lease_counts = re.findall(rf'Composition wake ownership PASS {re.escape(scenario)}: (\d+) assertions;', result.stdout)
            if len(lease_counts) != 1:
                raise AssertionError(f'missing/duplicate wake-ownership receipt for {scenario}')
            doubles_assertions += int(lease_counts[0])
    print(f'Omi composition host PASS: {len(scenarios)} scenarios; {assertions} assertions; '
        f'{doubles_assertions} additional double/lease assertions; {seed_assertions} process-death setup assertions; '
        'real service + BLE + Concentus; fake Android/GATT/storage/preview.')


if __name__ == '__main__':
    main()
