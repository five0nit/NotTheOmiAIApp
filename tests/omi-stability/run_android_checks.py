#!/usr/bin/env python3
"""Exact-source acceptance on the task-owned emulator, never a physical phone."""
import argparse
import hashlib
import importlib.util
import json
import re
import subprocess
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PACKAGE = 'app.nottheomi.ai.speechtest'


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def inventory():
    paths = [p for p in (ROOT / 'app/src').rglob('*') if p.is_file()]
    paths += [p for p in (ROOT / 'tests').rglob('*') if p.is_file()
              and '__pycache__' not in p.parts and p.suffix in ('.py', '.java')]
    paths += [ROOT / name for name in ('app/build.gradle', 'build.gradle', 'gradle.properties')]
    return {str(p.relative_to(ROOT)): digest(p) for p in sorted(paths)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--classes', nargs='+', required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    adb = [str(args.sdk / 'platform-tools/adb'), '-H', '127.0.0.1', '-P', '5037', '-s', 'emulator-5580']
    receipt = {'result': 'RUNNING', 'target': str(ROOT), 'scope': 'Owned API33 emulator, synthetic Android checks; no physical wearable proof',
               'source_sha256': inventory(), 'classes': [], 'installed': []}

    def save():
        (args.output / 'receipt.json').write_text(json.dumps(receipt, indent=2) + '\n')

    def run(*parts, timeout=90):
        result = subprocess.run([*adb, *map(str, parts)], text=True, capture_output=True, timeout=timeout)
        if result.returncode:
            raise RuntimeError('ADB command failed: ' + str(parts[0]) + ': ' + (result.stdout + result.stderr)[-2000:])
        return result.stdout + result.stderr

    def shell(*parts, **kw):
        return run('shell', *parts, **kw).strip()

    def installed_hash(package):
        paths = [s[8:] for s in shell('pm', 'path', package).splitlines() if s.startswith('package:')]
        assert len(paths) == 1, 'Expected one APK'
        return shell('sha256sum', paths[0]).split()[0]

    save()
    try:
        assert shell('getprop', 'ro.kernel.qemu') == '1', 'Emulator required'
        assert shell('getprop', 'ro.hardware') in ('ranchu', 'goldfish'), 'Synthetic hardware required'
        assert shell('getprop', 'ro.boot.qemu.avd_name') == 'omi_stability34_g1', 'Exact task-owned emulator required'
        assert shell('getprop', 'sys.boot_completed') == '1', 'Boot incomplete'
        assert shell('getprop', 'ro.build.version.sdk') == '33', 'Exact owned API33 image required'
        services = shell('dumpsys', 'activity', 'services', PACKAGE)
        assert not any(s in services for s in ('CaptureService', 'RefinementJobService')), 'Capture/refinement active'
        methods_by_class = {}
        for name in args.classes:
            assert re.fullmatch(r'[A-Za-z][A-Za-z0-9]*Test', name), 'Invalid test class'
            source = ROOT / ('app/src/androidTest/java/app/nottheomi/ai/' + name + '.java')
            methods = sorted(re.findall(r'public\s+void\s+(test\w+)\s*\(', source.read_text()))
            assert methods and len(methods) == len(set(methods)), 'Missing/duplicate test methods'
            methods_by_class[name] = methods
        for package, path in [(PACKAGE, ROOT / 'app/build/outputs/apk/debug/app-x86_64-debug.apk'),
                              (PACKAGE + '.test', ROOT / 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk')]:
            badging = subprocess.check_output([str(args.sdk / 'build-tools/35.0.0/aapt'), 'dump', 'badging', str(path)], text=True)
            assert f"package: name='{package}'" in badging, 'Wrong acceptance package; rebuild with -PstabilityAcceptance'
            assert 'application-debuggable' in badging, 'Expected debug acceptance APK'
            expected = digest(path)
            output = run('install', '--no-streaming', '-r', '-t', path, timeout=900)
            assert 'Success' in output and installed_hash(package) == expected, 'Installed bytes mismatch'
            receipt['installed'].append({'package': package, 'path': str(path), 'sha256': expected, 'installed_bytes_verified': True})
            save()
        shell('pm', 'grant', PACKAGE, 'android.permission.POST_NOTIFICATIONS')
        spec = importlib.util.spec_from_file_location('canonical_android_results', ROOT / 'tests/buttons/run_android_checks.py')
        assert spec is not None and spec.loader is not None, 'Canonical result parser unavailable'
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        for name, methods in methods_by_class.items():
            start = time.monotonic()
            output = run('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', 'app.nottheomi.ai.' + name,
                         PACKAGE + '.test/android.test.InstrumentationTestRunner', timeout=600)
            (args.output / (name + '.log')).write_text(output)
            result = module.instrumentation_result(output, methods)
            result.update({'class': name, 'seconds': round(time.monotonic() - start, 2)})
            receipt['classes'].append(result)
            save()
            print(json.dumps(result), flush=True)
            assert result['result'] == 'PASS', 'Instrumentation failed: ' + name
        after = inventory()
        assert after == receipt['source_sha256'], 'Source changed during acceptance'
        receipt['source_unchanged'] = True
        receipt['result'] = 'PASS'
    except BaseException as error:
        receipt['result'] = 'FAIL'
        receipt['error'] = str(error)
        raise
    finally:
        save()
    print(json.dumps({'result': receipt['result'], 'classes': len(receipt['classes']),
                      'tests': sum(c['passed_tests'] for c in receipt['classes']), 'receipt': str(args.output / 'receipt.json')}))


if __name__ == '__main__':
    main()
