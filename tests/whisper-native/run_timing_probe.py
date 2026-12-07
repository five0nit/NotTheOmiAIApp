#!/usr/bin/env python3
"""Build/run production JNI and real pinned Whisper on the public upstream JFK fixture.

Offline; no Android/device, private audio, Gradle, installs or fake inference.
Requires the verified cache populated by scripts/prepare_whisper.py.
All compiled outputs and the temporary public-fixture PCM are removed on exit.
"""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import wave

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
from prepare_whisper import SOURCE, CACHE, ARCHIVE_NAME, MODEL, MODEL_SHA, require_hash, verify_source  # pyright: ignore[reportMissingImports]


def run(args, **kwargs):
    result = subprocess.run(list(map(str, args)), cwd=ROOT, text=True, capture_output=True, **kwargs)
    if result.returncode:
        print(result.stdout, end='')
        print(result.stderr, end='', file=sys.stderr)
        raise subprocess.CalledProcessError(result.returncode, args)
    return result


def main():
    count = verify_source(CACHE / ARCHIVE_NAME, repair_missing=False)
    model = CACHE / 'whisper-models' / MODEL
    require_hash(model, MODEL_SHA)
    javac = shutil.which('javac')
    if javac is None:
        raise RuntimeError('Java 17 javac is required')
    java_home = Path(javac).resolve().parents[1]
    env = dict(os.environ, JAVA_HOME=str(java_home), GIT_CEILING_DIRECTORIES=str(SOURCE.parent))
    inputs = [ROOT / 'app/src/main/cpp/whisper_jni.cpp', ROOT / 'app/src/main/cpp/exports.map']
    inputs += [ROOT / 'app/src/main/java/app/nottheomi/ai' / name
               for name in ('WhisperNative.java', 'WhisperModel.java', 'TimedTranscript.java')]
    hashes = {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest() for p in inputs}
    with tempfile.TemporaryDirectory(prefix='nottheomi-real-timing-') as temporary:
        work = Path(temporary)
        build = work / 'build'
        run(['cmake', '-S', ROOT / 'app/src/main/cpp', '-B', build,
             '-DNOTTHEOMI_HOST_TEST=ON', '-DCMAKE_BUILD_TYPE=Release', f'-DWHISPER_SOURCE={SOURCE}'], env=env, timeout=120)
        run(['cmake', '--build', build, '--target', 'nottheomi-whisper', '--parallel', '4'], env=env, timeout=300)
        symbols = run(['nm', '-D', '--defined-only', build / 'libnottheomi-whisper.so']).stdout
        expected = {f'Java_app_nottheomi_ai_WhisperNative_{name}' for name in ('openFile', 'transcribe', 'transcribeTimed', 'cancel', 'close')}
        if {line.split()[-1] for line in symbols.splitlines() if line.strip()} != expected:
            raise AssertionError('Unexpected real JNI exports')
        with wave.open(str(SOURCE / 'samples/jfk.wav'), 'rb') as fixture:
            if (fixture.getnchannels(), fixture.getsampwidth(), fixture.getframerate()) != (1, 2, 16000):
                raise AssertionError('Unexpected public fixture audio format')
            (work / 'jfk.pcm').write_bytes(fixture.readframes(fixture.getnframes()))
        run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', work,
             *inputs[2:], ROOT / 'tests/whisper-native/TimedRealProbe.java'], timeout=60)
        started = time.monotonic()
        result = run(['java', '-Xcheck:jni', f'-Djava.library.path={build}', '-cp', work,
                      'app.nottheomi.ai.TimedRealProbe', model, work / 'jfk.pcm'], timeout=300)
        if result.stderr:
            raise AssertionError('Unexpected runtime JNI diagnostics: ' + result.stderr)
        receipt = json.loads(result.stdout)
        if receipt.get('result') != 'PASS_REAL_TIMED_WHISPER_HOST':
            raise AssertionError('Real native timing probe did not pass')
        receipt.update(inference_wall_seconds=round(time.monotonic() - started, 3),
                       source_files_verified=count, model_sha256=MODEL_SHA, source_sha256=hashes,
                       exports=sorted(expected), scope='real host JNI and pinned Whisper; public fixture, not device or diarization accuracy')
        if hashes != {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest() for p in inputs}:
            raise AssertionError('Production source changed during verification')
    receipt['temporary_outputs_removed'] = not work.exists()
    print(json.dumps(receipt, indent=2))


if __name__ == '__main__':
    main()
