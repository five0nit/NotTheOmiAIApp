#!/usr/bin/env python3
"""Run exact production Java adapter against pinned Linux JNI on PUBLIC AMI audio.

Requires Java 17+, Linux x86_64. No Android emulation, no private recordings, no
mock neural outputs. Android Context/AssetManager/Looper alone are host shims.
Repro: python scripts/prepare_diarization.py --host --fixtures
       python scripts/test_diarization_inference.py --offline
"""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
import wave

from prepare_diarization import CACHE, EVIDENCE, ROOT, prepare, sha256

# Independent nonoverlapping annotated utterances: A -> B -> A in source time.
# Each crop has exactly one annotated active speaker throughout; no repeated samples.
CROPS = [('A1', 'FEE013', 84.1), ('B', 'FEE016', 505.0), ('A2', 'FEE013', 675.2)]
RATE = 16000
DURATION = 6


def run(command, output, env=None):
    completed = subprocess.run(command, cwd=ROOT, env=env, text=True, capture_output=True, timeout=600)
    output.write_text('COMMAND ' + json.dumps(command) + '\n' + completed.stdout + completed.stderr)
    if completed.returncode:
        raise RuntimeError(f'Command failed ({completed.returncode}); see {output}')
    return completed


def centroid(turns):
    usable = [t for t in turns if t['embedding'] is not None and not t['overlap']]
    if not usable:
        raise AssertionError('No genuine speech embedding returned')
    vector = [sum(t['embedding'][i] * (t['endMs'] - t['startMs']) for t in usable) for i in range(192)]
    norm = math.sqrt(sum(v*v for v in vector))
    return [v/norm for v in vector]


def main(offline):
    if platform.system() != 'Linux' or platform.machine() not in ('x86_64', 'AMD64'):
        raise RuntimeError('The pinned proof JNI artifact targets Linux x86_64')
    prepare(host=True, fixtures=True, offline=offline)
    # Respect host-selected scratch; never hardcode /tmp.
    scratch_parent = Path(os.environ.get('TMPDIR', str(CACHE)))
    scratch_parent.mkdir(parents=True, exist_ok=True)
    scratch = Path(tempfile.mkdtemp(prefix='diarization-native-', dir=scratch_parent))
    try:
        annotations=[]
        for line in (CACHE/'ES2004a.rttm').read_text().splitlines():
            x=line.split()
            annotations.append((float(x[3]), float(x[3])+float(x[4]), x[7]))
        fixtures=[]
        combined=bytearray()
        android_fixture=ROOT/'app/src/androidTest/assets/automatic-aba.pcm'
        android_fixture.parent.mkdir(parents=True,exist_ok=True)
        android_windows=[]
        with wave.open(str(CACHE/'ES2004a.Mix-Headset.wav')) as source:
            assert (source.getnchannels(),source.getsampwidth(),source.getframerate())==(1,2,RATE)
            for name,speaker,start in CROPS:
                end=start+DURATION
                matching=[r for r in annotations if max(start,r[0])<min(end,r[1])]
                assert matching and all(r[2]==speaker for r in matching),matching
                assert any(r[0]<=start and r[1]>=end for r in matching)
                source.setpos(round(start*RATE))
                speech=source.readframes(DURATION*RATE)
                assert len(speech)==DURATION*RATE*2
                pcm=b'\0'*(RATE)+speech+b'\0'*(RATE)  # half-second silence either side
                (scratch/f'{name}.pcm').write_bytes(pcm)
                combined.extend(pcm)
                android_windows.append(pcm+bytes(960000-len(pcm)))
                fixtures.append({'name':name,'referenceSpeaker':speaker,'sourceStartSeconds':start,
                                 'sourceEndSeconds':end,'paddingSecondsEachSide':0.5,
                                 'pcmSha256':hashlib.sha256(pcm).hexdigest()})
        android_fixture.write_bytes(b''.join(android_windows))
        with wave.open(str(CACHE/'ES2004a.Mix-Headset.wav')) as source, (scratch/'meeting120.pcm').open('wb') as output:
            for _ in range(120):
                output.write(source.readframes(RATE))
        (scratch/'ABA.pcm').write_bytes(combined)
        (scratch/'silence30.pcm').write_bytes(bytes(480000*2))
        (scratch/'short.pcm').write_bytes(bytes(160*2))
        classes=scratch/'classes';classes.mkdir()
        classpath=os.pathsep.join(str(p) for p in [CACHE/'android/classes.jar',CACHE/'kotlin-stdlib-2.2.0.jar'])
        production=ROOT/'app/src/main/java/app/nottheomi/ai'
        sources=sorted((ROOT/'tests/diarization-native').rglob('*.java'))
        sources += [production/(name+'.java') for name in ['DiarizationModel','DiarizationInstaller','SpeakerReconciler','SpeakerTranscript','TimedTranscript']]
        run(['javac','--release','17','-Xlint:all','-cp',classpath,'-d',str(classes),
             *map(str,sources)],EVIDENCE/'host-compile.log')
        env=os.environ.copy()
        env['LD_LIBRARY_PATH']=str(CACHE/'host/lib')+os.pathsep+env.get('LD_LIBRARY_PATH','')
        command=['java','-Xmx768m','-Djava.library.path='+str(CACHE/'host/lib'),'-cp',
                 str(classes)+os.pathsep+classpath,'app.nottheomi.ai.NativeInferenceProof',
                 str(ROOT),str(EVIDENCE/'inference-raw.json'),str(scratch)]
        execution=run(command,EVIDENCE/'host-inference.log',env)
        raw=json.loads((EVIDENCE/'inference-raw.json').read_text())
        windows={w['name']:w for w in raw['windows']}
        vectors={name:centroid(windows[name]['turns']) for name,_,_ in CROPS}
        cosines={a+'_'+b:sum(x*y for x,y in zip(vectors[a],vectors[b]))
                 for a,b in [('A1','B'),('B','A2'),('A1','A2')]}
        margin=cosines['A1_A2']-max(cosines['A1_B'],cosines['B_A2'])
        # Official JNI unconditionally logs public model config, even with debug=false.
        # Never redirect process-wide stderr: that would hide unrelated diagnostics.
        allowed=(' config:', 'newFromFile config:', 'OfflineSpeakerDiarizationConfig(',
                 'SpeakerEmbeddingExtractorConfig(', 'No speakers found in the audio samples')
        gates={'recurrenceRanking':margin>0.15,
               'nativeDiagnosticsContainOnlyKnownConfigOrNoSpeech':all(
                   any(marker in line for marker in allowed) for line in execution.stderr.splitlines()),
               'silenceProducesNoTurns':not windows['silence30']['turns'],
               'independentSpeechWindowsProduceTurns':all(windows[name]['turns'] for name,_,_ in CROPS)}
        summary={'status':'passed' if all(gates.values()) else 'failed', 'gates':gates,
                 'publicSource':'AMI ES2004a Mix-Headset; annotations pyannote AMI only_words/test',
                 'fixtures':fixtures,'combinedPcmSha256':hashlib.sha256(combined).hexdigest(),
                 'cosineSimilarity':cosines,'recurrenceMargin':margin,'requiredRankingMargin':0.15,
                 'independentWindowCentroids':vectors,
                 'timedTurns':{name:[{k:v for k,v in t.items() if k!='embedding'}
                              for t in window['turns']] for name,window in windows.items()},
                 'elapsedMs':{name:window['elapsedMs'] for name,window in windows.items()},
                 'assertions':raw['assertions'],
                 'modelVersion':'sherpa-2.0.1-pyannote3-int8-campplus-v1',
                 'sourceSha256':{str(p.relative_to(ROOT)):sha256(p) for p in sources},
                 'host':{'platform':platform.platform(),
                         'java':subprocess.run(['java','-version'],capture_output=True,text=True).stderr.strip()},
                 'nativeStdout':execution.stdout.strip(),'nativeStderr':execution.stderr.strip(),
                 'limitations':[
                     'Three selected six-second public clean-speech crops, not a diarization accuracy benchmark.',
                     'A1 and A2 use independent samples, independent segmentation and embedding inference.',
                     'All windows run through the exact production Java adapter, AAR API and Linux JNI.',
                     'Host Android framework shims do not establish Android runtime/device compatibility.',
                     'No Android device, battery, thermal, peak RSS, or 16KB-page device inference measured.',
                     'No cross-recording identity; no calibrated global threshold; parent owns global reconciliation.',
                     'Overlap splitting tested synthetically; real overlap accuracy is not established.',
                     'Cancellation is checked after bounded JNI calls, not an immediate native interrupt.'
                 ]}
        (EVIDENCE/'inference-summary.json').write_text(json.dumps(summary,indent=2)+'\n')
        print(json.dumps({k:summary[k] for k in ['status','cosineSimilarity','recurrenceMargin','elapsedMs','assertions']},indent=2))
        assert all(gates.values()),'Native proof acceptance failed: '+json.dumps(gates)
    finally:
        shutil.rmtree(scratch)


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--offline',action='store_true')
    main(parser.parse_args().offline)
