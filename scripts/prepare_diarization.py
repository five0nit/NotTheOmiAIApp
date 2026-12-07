#!/usr/bin/env python3
"""Prepare hash-locked PUBLIC build inputs. No runtime network dependency.

Default: Android AAR, Kotlin runtime, models, license assets. --host also installs
Linux JNI, --fixtures downloads the public AMI proof source. --offline refuses
network access and verifies already cached/installed files. Never fetches private audio.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
EVIDENCE = ROOT / 'verification/diarization-native'
CACHE = ROOT / '.cache/diarization'
LOCK = EVIDENCE / 'dependencies.lock.json'


def sha256(path):
    digest = hashlib.sha256()
    with Path(path).open('rb') as source:
        for block in iter(lambda: source.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def valid(path, item):
    return path.is_file() and path.stat().st_size == item['bytes'] and sha256(path) == item['sha256']


def obtain(item, offline=False):
    dest = CACHE / item['name']
    if valid(dest, item):
        return dest
    # Bundled license files can seed the verified cache on a new checkout.
    bundled = ROOT / 'app/src/main/assets/licenses/diarization' / item['name']
    if item['group'] == 'license' and valid(bundled, item):
        shutil.copyfile(bundled, dest)
        return dest
    if offline:
        raise RuntimeError('Missing or invalid offline dependency: ' + item['name'])
    # Known length and SHA-256 checked before atomically publishing; partial downloads
    # and oversized responses never become usable build inputs. Redirects must stay TLS.
    staging = dest.with_suffix(dest.suffix + '.part')
    try:
        request = urllib.request.Request(item['url'], headers={'User-Agent': 'nottheomi-public-build/1'})
        with urllib.request.urlopen(request, timeout=120) as response, staging.open('wb') as out:
            if not response.url.startswith('https://'):
                raise RuntimeError('Non-TLS dependency redirect')
            count = 0
            while block := response.read(1024 * 1024):
                count += len(block)
                if count > item['bytes']:
                    raise RuntimeError('Oversized dependency: ' + item['name'])
                out.write(block)
            out.flush()
            os.fsync(out.fileno())
        if not valid(staging, item):
            raise RuntimeError('SHA-256/length mismatch: ' + item['name'])
        staging.replace(dest)
        return dest
    finally:
        staging.unlink(missing_ok=True)


def publish(source, destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.is_file() and sha256(destination) == sha256(source):
        return
    staging = destination.with_suffix(destination.suffix + '.installing')
    shutil.copyfile(source, staging)
    staging.replace(destination)


def elf_loads(data):
    if data[:6] != b'\x7fELF\x02\x01':
        raise RuntimeError('Expected little-endian ELF64')
    offset = struct.unpack_from('<Q', data, 32)[0]
    size, count = struct.unpack_from('<HH', data, 54)
    result = []
    for i in range(count):
        kind, flags, file_offset, address, _, file_size, memory_size, alignment = struct.unpack_from(
            '<IIQQQQQQ', data, offset + i * size)
        if kind == 1:
            result.append({'offset': file_offset, 'vaddr': address, 'align': alignment,
                           'filesz': file_size, 'memsz': memory_size})
    if not result:
        raise RuntimeError('Missing ELF load segments')
    return result


def prepare(host=False, fixtures=False, offline=False):
    CACHE.mkdir(parents=True, exist_ok=True)
    items = json.loads(LOCK.read_text())['artifacts']
    selected = [i for i in items if i['group'] not in ('host', 'fixture')
                or i['group'] == 'host' and host or i['group'] == 'fixture' and fixtures]
    acquired = {i['name']: obtain(i, offline) for i in selected}
    aar = acquired['sherpa-onnx-2.0.1.aar']
    binary_checks = []
    with zipfile.ZipFile(aar) as archive:
        classes = CACHE / 'android/classes.jar'
        classes.parent.mkdir(parents=True, exist_ok=True)
        classes.write_bytes(archive.read('classes.jar'))
        for abi in ('arm64-v8a', 'x86_64'):
            names = [n for n in archive.namelist() if n.startswith(f'jni/{abi}/') and n.endswith('.so')]
            required = {f'jni/{abi}/libonnxruntime.so', f'jni/{abi}/libsherpa-onnx-jni.so'}
            if not required.issubset(names):
                raise RuntimeError('Missing required native ABI: ' + abi)
            for name in names:
                content = archive.read(name)
                loads = elf_loads(content)
                aligned = all(s['align'] >= 16384 and
                              (s['vaddr'] - s['offset']) % 16384 == 0 for s in loads)
                if not aligned:
                    raise RuntimeError('Native dependency is not 16KB aligned: ' + name)
                binary_checks.append({'path': name, 'sha256': hashlib.sha256(content).hexdigest(),
                                      'loads': loads, 'compatible_16kb': aligned})
    publish(aar, ROOT / 'app/libs' / aar.name)
    kotlin = acquired['kotlin-stdlib-2.2.0.jar']
    publish(kotlin, ROOT / 'app/libs' / kotlin.name)
    for item in selected:
        if item['group'] == 'model':
            publish(acquired[item['name']], ROOT / 'app/src/main/assets/diarization' / item['name'])
        elif item['group'] == 'license':
            publish(acquired[item['name']], ROOT / 'app/src/main/assets/licenses/diarization' / item['name'])
    if host:
        with zipfile.ZipFile(acquired['sherpa-onnx-native-lib-linux-x64-2.0.1.jar']) as archive:
            for name in archive.namelist():
                if name.endswith('.so') and 'linux-x64/' in name:
                    # Flatten only exact library basenames; never extract arbitrary archive paths.
                    dest = CACHE / 'host/lib' / Path(name).name
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    dest.write_bytes(archive.read(name))
    receipt = {'source_commit': 'af2d8d81dbfa61c4cea4c568da78f3982edca005',
               'artifacts': selected, 'android_elf': binary_checks, 'host_prepared': host,
               'public_fixtures_prepared': fixtures,
               'note': 'ELF alignment is not final APK zip alignment or a device test.'}
    (EVIDENCE / 'preparation.json').write_text(json.dumps(receipt, indent=2) + '\n')
    print(json.dumps({'verified_artifacts': len(selected), 'android_elf_16kb': True,
                      'host': host, 'public_fixtures': fixtures}))
    return receipt


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--host', action='store_true')
    parser.add_argument('--fixtures', action='store_true')
    parser.add_argument('--offline', action='store_true')
    arguments = parser.parse_args()
    prepare(arguments.host, arguments.fixtures, arguments.offline)
