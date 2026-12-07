#!/usr/bin/env python3
"""HOST ONLY: production storage protocol/transport, shared single-flight BLE fakes."""
from pathlib import Path
import importlib.util
import subprocess
import sys
import tempfile
import textwrap
sys.dont_write_bytecode = True
ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('omi_ble_fakes', ROOT / 'tests/omi/run_button_ble_tests.py')
assert spec is not None and spec.loader is not None
fakes = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fakes)


def main():
    src = ROOT / 'app/src/main/java'
    with tempfile.TemporaryDirectory(prefix='omi-storage-host-') as tmp:
        work = Path(tmp)
        stubs = []
        for name, text in fakes.SOURCES.items():
            path = work / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(textwrap.dedent(text))
            stubs.append(path)
        production = [src / 'app/nottheomi/ai' / name for name in
                      ('OmiBle.java', 'OmiStorageProtocol.java', 'ButtonEvent.java', 'ButtonGestures.java', 'HapticPatterns.java')]
        production += sorted((src / 'org/concentus').glob('*.java'))
        tests = sorted(Path(__file__).parent.glob('*Test.java'))
        subprocess.run(['javac', '--release', '17', '-d', str(work), *map(str, stubs + production + tests)],
                       check=True, timeout=120)
        for test in tests:
            subprocess.run(['java', '-cp', str(work), 'app.nottheomi.ai.' + test.stem], check=True, timeout=60)
    print('HOST ONLY PASS: production storage protocol + BLE transport; no hardware acceptance')


if __name__ == '__main__':
    main()
