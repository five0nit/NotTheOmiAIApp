#!/usr/bin/env python3
"""Compile unchanged Phone-call controller with deterministic state/clock/dependency inputs."""
import ast
import pathlib
import subprocess
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
SOURCE = ROOT / 'app/src/main/java/app/nottheomi/ai'


def literal(path, name):
    tree = ast.parse(path.read_text())
    return ast.literal_eval(next(node.value for node in tree.body if isinstance(node, ast.Assign)
        and any(isinstance(target, ast.Name) and target.id == name for target in node.targets)))


def main():
    stubs = literal(ROOT / 'tests/capture/run_host_checks.py', 'STUBS')
    tree = ast.parse((ROOT / 'tests/omi-capture/run_host_checks.py').read_text())
    update = next(node.value.args[0] for node in tree.body if isinstance(node, ast.Expr)
        and isinstance(node.value, ast.Call) and isinstance(node.value.func, ast.Attribute)
        and isinstance(node.value.func.value, ast.Name) and node.value.func.value.id == 'STUBS'
        and node.value.func.attr == 'update')
    stubs.update(ast.literal_eval(update))
    keep = ('android/Manifest.java', 'android/content/Context.java', 'android/content/SharedPreferences.java',
            'android/content/pm/PackageManager.java', 'android/telephony/TelephonyManager.java',
            'android/content/Intent.java', 'android/content/BroadcastReceiver.java',
            'android/os/Build.java', 'android/telephony/SubscriptionInfo.java',
            'android/telephony/SubscriptionManager.java', 'android/telephony/PhoneStateListener.java',
            'android/os/Handler.java', 'android/os/Looper.java', 'android/os/PowerManager.java', 'android/os/SystemClock.java')
    stubs = {path: stubs[path] for path in keep}
    stubs['app/nottheomi/ai/OmiCaptureService.java'] = '''package app.nottheomi.ai;
public class OmiCaptureService {
 public static boolean active,controlsActive; public static int refreshes;
 public static void refreshCallVibrations(){refreshes++;}
}'''
    with tempfile.TemporaryDirectory(prefix='omi-calls-') as tmp:
        work = pathlib.Path(tmp)
        sources = []
        for path, text in stubs.items():
            target = work / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text)
            sources.append(str(target))
        classes = work / 'classes'
        classes.mkdir()
        subprocess.run(['javac', '--release', '17', '-d', str(classes), *sources,
            str(SOURCE / 'CallVibrations.java'), str(SOURCE / 'NativeCallState.java'), str(SOURCE / 'PhoneCallReceiver.java'),
            str(ROOT / 'tests/calls/CallVibrationsHostTest.java'),
            str(ROOT / 'tests/calls/NativeCallStateHostTest.java')], check=True, timeout=60)
        subprocess.run(['java', '-cp', str(classes), 'app.nottheomi.ai.CallVibrationsHostTest'], check=True, timeout=30)
        subprocess.run(['java', '-cp', str(classes), 'app.nottheomi.ai.NativeCallStateHostTest'], check=True, timeout=30)


if __name__ == '__main__':
    main()
