#!/usr/bin/env python3
"""Drive real emulator telephony into CallStateTest; never targets a physical device."""
import argparse
import hashlib
import json
import re
import socket
import subprocess
import threading
from pathlib import Path

p = argparse.ArgumentParser()
p.add_argument('--adb', type=Path, required=True)
p.add_argument('--port', type=int, default=5043)
p.add_argument('--serial', default='emulator-5580')
p.add_argument('--receipt', type=Path, required=True)
a = p.parse_args()
assert re.fullmatch(r'emulator-\d+', a.serial), 'Synthetic emulator only'
base = [str(a.adb), '-P', str(a.port), '-s', a.serial]

def adb(*args):
    return subprocess.check_output(base + list(args), text=True, timeout=20)

assert adb('shell', 'getprop', 'ro.kernel.qemu').strip() == '1'
console = socket.create_connection(('127.0.0.1', int(a.serial.split('-')[1])), timeout=10)
console.settimeout(10)

def receive():
    data = b''
    while not data.rstrip().endswith(b'OK') and b'KO:' not in data:
        part = console.recv(4096)
        if not part:
            raise RuntimeError('Emulator console closed')
        data += part
    return data.decode()

def command(value):
    console.sendall((value + '\n').encode())
    result = receive()
    if 'KO:' in result:
        raise RuntimeError('Emulator console command failed')
    return result

banner = receive()
match = re.search(r"'([^']+\.emulator_console_auth_token)'", banner)
assert match, 'Expected emulator-local authentication path'
# No credential appears in logs or output.
command('auth ' + Path(match.group(1)).read_text().strip())
assert not re.search(r'\b(inbound|outbound)\b', command('gsm list')), 'Do not alter existing emulator calls'
permission = 'android.permission.READ_PHONE_STATE'
def permission_granted():
    found = re.search(re.escape(permission) + r': granted=(true|false)', adb('shell', 'dumpsys', 'package', 'app.nottheomi.ai'))
    assert found, 'Exact runtime permission missing from installed package'
    return found.group(1) == 'true'

was_granted = permission_granted()
number = '5550100'  # Emulator-local synthetic call, no carrier/network dial.
phases = []
lines = []
proc = None
deadline = None
try:
    adb('shell', 'pm', 'grant', 'app.nottheomi.ai', permission)
    proc = subprocess.Popen(base + ['shell', 'am', 'instrument', '-w', '-e', 'class',
        'app.nottheomi.ai.CallStateTest', 'app.nottheomi.ai.test/android.test.InstrumentationTestRunner'],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1)
    deadline = threading.Timer(110, proc.kill)
    deadline.start()
    actions = {'ring': 'call', 'answer': 'accept', 'end': 'cancel', 'ring_once': 'call', 'reject': 'cancel', 'complete': None}
    assert proc.stdout is not None
    for line in proc.stdout:
        lines.append(line)
        phase_match = re.search(r'INSTRUMENTATION_STATUS: call_test_phase=(\w+)', line)
        if phase_match:
            phase = phase_match.group(1)
            assert phase in actions and phase not in phases
            phases.append(phase)
            if actions[phase] is not None: command('gsm ' + actions[phase] + ' ' + number)
            print('emulator phase:', phase, flush=True)
    rc = proc.wait(timeout=10)
    deadline.cancel()
    output = ''.join(lines)
    a.receipt.parent.mkdir(parents=True, exist_ok=True)
    a.receipt.with_suffix('.log').write_text(output)
    assert rc == 0 and 'OK (1 test)' in output and 'FAILURES' not in output, output
    assert phases == ['ring', 'answer', 'end', 'ring_once', 'reject', 'complete'], phases
    assert not re.search(r'\b(inbound|outbound)\b', command('gsm list')), 'Synthetic call not cleared'
    path = adb('shell', 'pm', 'path', 'app.nottheomi.ai').strip().removeprefix('package:')
    apk_sha = hashlib.sha256(subprocess.check_output(base + ['exec-out', 'cat', path], timeout=20)).hexdigest()
    receipt = {'result': 'PASS_REAL_EMULATOR_TELEPHONY', 'tests': 1, 'phases': phases,
        'scope': 'Real Android subscription-scoped call state/broadcasts/Handler/lease, synthetic pulse sink; no physical BLE acceptance',
        'installed_apk_sha256': apk_sha}
finally:
    if proc and proc.poll() is None:
        proc.kill(); proc.wait(timeout=5)
    if deadline is not None: deadline.cancel()
    # Cancel only our exact local synthetic caller if an assertion interrupted the test.
    if number in command('gsm list'): command('gsm cancel ' + number)
    console.close()
    if not was_granted: adb('shell', 'pm', 'revoke', 'app.nottheomi.ai', permission)
assert permission_granted() == was_granted
receipt['permission_restored'] = True
a.receipt.write_text(json.dumps(receipt, indent=2) + '\n')
print(json.dumps(receipt))
