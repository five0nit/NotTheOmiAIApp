#!/usr/bin/env python3
"""Inspect built APKs without installing: ABI, models, licenses and 16KB ELF/ZIP alignment.
Usage: python tests/diarization-native/verify_apks.py app/build/outputs/apk/debug/*.apk
This proves packaging properties, not Android device execution or missing unrelated models.
"""
import hashlib
import json
from pathlib import Path
import struct
import sys
import zipfile

ROOT=Path(__file__).resolve().parents[2]
sys.path.insert(0,str(ROOT/'scripts'))
from prepare_diarization import elf_loads, sha256  # pyright: ignore[reportMissingImports]


def verify(paths):
    lock=json.loads((ROOT/'verification/diarization-native/dependencies.lock.json').read_text())
    expected={x['name']:x for x in lock['artifacts'] if x['group'] in ('model','license')}
    rows=[]
    for path in paths:
        path=Path(path)
        with zipfile.ZipFile(path) as archive,path.open('rb') as source:
            libs=[]
            for entry in archive.infolist():
                if not entry.filename.endswith('.so'):
                    continue
                source.seek(entry.header_offset+26)
                name_length,extra_length=struct.unpack('<HH',source.read(4))
                offset=entry.header_offset+30+name_length+extra_length
                data=archive.read(entry)
                loads=elf_loads(data)
                row={'name':entry.filename,'compression':entry.compress_type,'dataOffset':offset,
                     'zip16kb':offset%16384==0,'elf16kb':all(s['align']>=16384 and
                        (s['vaddr']-s['offset'])%16384==0 for s in loads),
                     'sha256':hashlib.sha256(data).hexdigest()}
                assert row['elf16kb'],row
                assert entry.compress_type!=0 or row['zip16kb'],row
                libs.append(row)
            abis=sorted({row['name'].split('/')[1] for row in libs})
            assert abis and set(abis)<=set(['arm64-v8a','x86_64']),abis
            for abi in abis:
                for name in ['libsherpa-onnx-jni.so','libonnxruntime.so']:
                    assert f'lib/{abi}/{name}' in archive.namelist()
            assets=[]
            for item in expected.values():
                prefix='assets/diarization/' if item['group']=='model' else 'assets/licenses/diarization/'
                data=archive.read(prefix+item['name'])
                digest=hashlib.sha256(data).hexdigest()
                assert len(data)==item['bytes'] and digest==item['sha256'],item['name']
                assets.append({'name':prefix+item['name'],'bytes':len(data),'sha256':digest})
            rows.append({'apk':str(path),'bytes':path.stat().st_size,'sha256':sha256(path),
                         'abis':abis,'libraries':libs,'verifiedAssets':assets})
    assert rows,'Provide at least one built APK'
    (ROOT/'verification/diarization-native/debug-apk-inspection.json').write_text(json.dumps(rows,indent=2)+'\n')
    print(json.dumps({'apks':len(rows),'allPackagedELFs16kb':True,'allUncompressedSoZipOffsets16kb':True,
                      'lockedModelsAndLicensesMatch':True}))


if __name__=='__main__':
    verify(sys.argv[1:])
