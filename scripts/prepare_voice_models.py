#!/usr/bin/env python3
"""Prepare the pinned PocketTTS build inputs; Android never downloads a model.

Run normally to acquire missing public inputs, or with --offline to prohibit
network use. A complete bundled checkout needs no cache/archive, even offline.
Only the seven model files and the declared license/provenance files are copied.
Reference WAVs are neither extracted nor modified. Python 3.10+, Linux/WSL.
"""
import argparse
from contextlib import contextmanager
import hashlib
import io
import json
import os
from pathlib import Path
import secrets
import stat
import tarfile
import urllib.parse
import urllib.request

ROOT = Path(__file__).absolute().parents[1]
MODEL_ID = 'pocket-int8-2026-01-26'
PREFIX = 'sherpa-onnx-pocket-tts-int8-2026-01-26'
ARCHIVE_URL = ('https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/'
               + PREFIX + '.tar.bz2')
ARCHIVE_BYTES = 98336520
ARCHIVE_SHA256 = '2f3b88823cbbb9bf0b2477ec8ae7b3fec417b3a87b6bb5f256dba66f2ad967cb'
LOCK_SHA256 = '201f0db90dbd168957bf8301a01c469344b55676c18c2166ff31dfb69a087c74'
MANIFEST_SHA256 = '6de32702e7c7457bf2e0155315b03642b47978528e394bfa0863664dd38a4be5'
MODEL_NAMES = ('lm_flow.int8.onnx', 'lm_main.int8.onnx', 'encoder.onnx',
               'decoder.int8.onnx', 'text_conditioner.onnx', 'vocab.json',
               'token_scores.json')
# Source URLs are code-owned, not user/lock-controlled download instructions.
LICENSE_URLS = {
    'kyutai-pocket-tts-model-card.md': 'https://huggingface.co/kyutai/pocket-tts/resolve/db04f0e653473e5c7333c69686ac92b7460b0c1d/README.md',
    'kyutai-pocket-tts-code-MIT.txt': 'https://raw.githubusercontent.com/kyutai-labs/pocket-tts/f5fa328a582e45a9f0e995a0461be78b6b43a388/LICENSE',
    'pocket-tts-onnx-model-card.md': 'https://huggingface.co/KevinAHM/pocket-tts-onnx/resolve/58a6d00cf13d239b6748cb0769f35c580a8f606c/README.md',
}
ARCHIVE_LICENSES = {'LICENSE': 'pocket-tts-model-CC-BY-4.0.txt',
                    'README.md': 'sherpa-pocket-tts-archive-README.md'}
NOTICE = '''PocketTTS model attribution and provenance

Model: Pocket TTS by Kyutai, https://huggingface.co/kyutai/pocket-tts
ONNX export: KevinAHM, https://github.com/KevinAHM/pocket-tts-onnx-export
Distribution/INT8 conversion: k2-fsa/sherpa-onnx, tts-models release,
sherpa-onnx-pocket-tts-int8-2026-01-26.tar.bz2 (asset 353678269).
Changes represented by these assets: ONNX export and INT8 quantization upstream;
this application bundles the seven model/tokenizer files without modification.

The bundled model archive LICENSE is Creative Commons Attribution 4.0
International (CC-BY-4.0), https://creativecommons.org/licenses/by/4.0/ .
Its exact text is in pocket-tts-model-CC-BY-4.0.txt. Both the pinned Kyutai
and KevinAHM Hugging Face model cards declare license: cc-by-4.0.
The MIT permission text in kyutai-pocket-tts-code-MIT.txt is the Kyutai
software repository license, NOT a replacement model-weight license.

Upstream inconsistency retained for transparency: the archive README says
"It is for non-commercial." Its linked LICENSE and the shipped LICENSE are
CC-BY-4.0, whose text does not contain a NonCommercial restriction. We retain
the unmodified README and model cards; we do not relabel the model MIT.
No endorsement by Kyutai, KevinAHM or k2-fsa is claimed.

The archive's test_wavs are not extracted or bundled by this preparer.
Reference voice recordings have separate provenance/licensing and are outside
this model preparer's scope. Runtime dependency notices remain separately
bundled under licenses/diarization; this script does not modify them.

Pinned source revisions:
Kyutai model card: db04f0e653473e5c7333c69686ac92b7460b0c1d
KevinAHM model card: 58a6d00cf13d239b6748cb0769f35c580a8f606c
Kyutai code license: f5fa328a582e45a9f0e995a0461be78b6b43a388
Exact hashes, lengths, source URLs and archive members: verification/voices/model-lock.json.
'''.encode('utf-8')
CHUNK = 1024 * 1024


class PreparationError(RuntimeError):
    pass


def require(condition, message):
    if not condition:
        raise PreparationError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def json_bytes(value):
    return (json.dumps(value, indent=2) + '\n').encode('utf-8')


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, 'Duplicate JSON key: ' + key)
        result[key] = value
    return result


@contextmanager
def directory(path, create=False):
    """Walk every component with dirfds/O_NOFOLLOW; never follow a symlink."""
    path = Path(path).absolute()
    require('..' not in path.parts, 'Parent traversal in local path')
    flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
    fd = os.open(path.anchor, flags)
    try:
        for component in path.parts[1:]:
            if create:
                try:
                    os.mkdir(component, mode=0o755, dir_fd=fd)
                except FileExistsError:
                    pass
            child = os.open(component, flags, dir_fd=fd)
            os.close(fd)
            fd = child
        yield fd
    finally:
        os.close(fd)


def regular_info(fd, name):
    try:
        info = os.stat(name, dir_fd=fd, follow_symlinks=False)
    except FileNotFoundError:
        return None
    require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1,
            'Not a single-link regular file: ' + name)
    return info


@contextmanager
def regular_file(path):
    path = Path(path)
    with directory(path.parent) as parent:
        fd = os.open(path.name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=parent)
        try:
            info = os.fstat(fd)
            require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1,
                    'Not a single-link regular file: ' + str(path))
            with os.fdopen(fd, 'rb', closefd=False) as stream:
                yield stream
        finally:
            os.close(fd)


def valid_file(path, item):
    try:
        with regular_file(path) as stream:
            if os.fstat(stream.fileno()).st_size != item['bytes']:
                return False
            h = hashlib.sha256()
            total = 0
            while block := stream.read(CHUNK):
                total += len(block)
                if total > item['bytes']:
                    return False
                h.update(block)
            return total == item['bytes'] and h.hexdigest() == item['sha256']
    except FileNotFoundError:
        return False


def read_small(path, limit=128 * 1024):
    with regular_file(path) as stream:
        data = stream.read(limit + 1)
    require(len(data) <= limit, 'Oversized metadata: ' + str(path))
    return data


def atomic_stream(destination, source, item):
    """Hash/length-check before atomic replace; never open the destination to write."""
    destination = Path(destination)
    with directory(destination.parent, create=True) as parent:
        regular_info(parent, destination.name)
        temporary = '.prepare-' + secrets.token_hex(16)
        fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                     0o600, dir_fd=parent)
        try:
            with os.fdopen(fd, 'wb') as out:
                h = hashlib.sha256()
                total = 0
                while block := source.read(CHUNK):
                    total += len(block)
                    require(total <= item['bytes'], 'Oversized input: ' + destination.name)
                    h.update(block)
                    out.write(block)
                require(total == item['bytes'] and h.hexdigest() == item['sha256'],
                        'SHA-256/length mismatch: ' + destination.name)
                out.flush()
                os.fchmod(out.fileno(), 0o644)
                os.fsync(out.fileno())
            regular_info(parent, destination.name)
            os.replace(temporary, destination.name, src_dir_fd=parent, dst_dir_fd=parent)
            os.fsync(parent)
        finally:
            try:
                os.unlink(temporary, dir_fd=parent)
            except FileNotFoundError:
                pass


def publish_bytes(path, data):
    item = {'bytes': len(data), 'sha256': digest(data)}
    if not valid_file(path, item):
        atomic_stream(path, io.BytesIO(data), item)


def validate_lock(data):
    # Authenticate all names/URLs/lengths/hashes before using ANY as a path or source.
    require(digest(data) == LOCK_SHA256, 'Untrusted model-lock.json SHA-256')
    lock = json.loads(data, object_pairs_hook=unique_object)
    require(set(lock) == {'schema', 'model_id', 'archive', 'members', 'files', 'licenses'},
            'Unexpected lock fields')
    require(type(lock['schema']) is int and lock['schema'] == 1 and
            lock['model_id'] == MODEL_ID, 'Invalid lock identity')
    require(lock['archive'] == {'name': PREFIX + '.tar.bz2', 'url': ARCHIVE_URL,
                               'bytes': ARCHIVE_BYTES, 'sha256': ARCHIVE_SHA256,
                               'asset_id': 353678269, 'prefix': PREFIX}, 'Invalid archive source')
    require(tuple(x['name'] for x in lock['files']) == MODEL_NAMES, 'Invalid model file names/order')
    for item in lock['files'] + lock['members']:
        require(set(item) == {'name', 'bytes', 'sha256'} and
                type(item['bytes']) is int and item['bytes'] > 0 and
                len(item['sha256']) == 64 and
                all(c in '0123456789abcdef' for c in item['sha256']), 'Invalid file pin')
    expected_members = {PREFIX + '/' + n for n in MODEL_NAMES + ('LICENSE', 'README.md',
                        'test_wavs/loona.wav', 'test_wavs/bria.wav',
                        'test_wavs/sample_fr_hibiki_crepes.wav')}
    members = {x['name']: x for x in lock['members']}
    require(len(members) == len(lock['members']) and set(members) == expected_members,
            'Invalid or duplicate archive member pins')
    for item in lock['files']:
        require(members[PREFIX + '/' + item['name']] == dict(item, name=PREFIX + '/' + item['name']),
                'Manifest/member pins disagree')
    require(len(lock['licenses']) == len(LICENSE_URLS) and
            {x['name']: x['url'] for x in lock['licenses']} == LICENSE_URLS,
            'Invalid license sources')
    return lock


def manifest_bytes(lock):
    data = json_bytes({'schema': 1, 'model_id': MODEL_ID, 'files': lock['files']})
    require(digest(data) == MANIFEST_SHA256, 'Untrusted generated model manifest')
    return data


def validate_manifest(data, lock):
    value = json.loads(data, object_pairs_hook=unique_object)
    require(digest(data) == MANIFEST_SHA256 and value == json.loads(manifest_bytes(lock)),
            'Untrusted bundled model-manifest.json')


def allowed_url(url):
    value = urllib.parse.urlsplit(url)
    require(value.scheme == 'https' and value.username is None and value.password is None and
            value.port in (None, 443) and value.hostname in {
                'github.com', 'release-assets.githubusercontent.com',
                'raw.githubusercontent.com', 'huggingface.co'}, 'Unapproved download/redirect URL')


class SafeRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        allowed_url(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def obtain(cache, item, offline):
    require((item['name'] == PREFIX + '.tar.bz2' and item['url'] == ARCHIVE_URL and
             item['bytes'] == ARCHIVE_BYTES and item['sha256'] == ARCHIVE_SHA256) or
            (item['name'] in LICENSE_URLS and LICENSE_URLS[item['name']] == item['url']),
            'Unapproved source')
    destination = cache / item['name']
    if valid_file(destination, item):
        return destination
    require(not offline, 'Missing or invalid offline input: ' + item['name'])
    allowed_url(item['url'])
    request = urllib.request.Request(item['url'], headers={'User-Agent': 'nottheomi-public-build/1'})
    with urllib.request.build_opener(SafeRedirect()).open(request, timeout=120) as response:
        allowed_url(response.url)
        require(response.status == 200, 'Unexpected download status')
        atomic_stream(destination, response, item)
    return destination


def archive_outputs(lock):
    outputs = {PREFIX + '/' + x['name']: x['name'] for x in lock['files']}
    outputs.update({PREFIX + '/' + source: dest for source, dest in ARCHIVE_LICENSES.items()})
    return outputs


def unpack_verified(archive_path, cache, lock):
    # Never extract/extractall: even ignored WAVs must have exact names, sizes, hashes,
    # and regular types. The archive digest is checked on this SAME open file handle.
    with regular_file(archive_path) as source:
        h = hashlib.sha256()
        size = 0
        while block := source.read(CHUNK):
            size += len(block)
            require(size <= lock['archive']['bytes'], 'Oversized archive')
            h.update(block)
        require(size == lock['archive']['bytes'] and h.hexdigest() == lock['archive']['sha256'],
                'Untrusted archive SHA-256/length')
        source.seek(0)
        with tarfile.open(fileobj=source, mode='r|bz2') as archive:
            unpack_members(archive, cache, lock)


def unpack_members(archive, cache, lock):
    """Parser seam for adversarial tiny-tar tests; production authenticates first."""
    pins = {x['name']: x for x in lock['members']}
    outputs = archive_outputs(lock)
    directories = {PREFIX, PREFIX + '/test_wavs'}
    seen = set()
    for member in archive:
        name = member.name
        require(name not in seen, 'Duplicate archive entry: ' + name)
        seen.add(name)
        require(not member.linkname and not member.pax_headers and member.sparse is None,
                'Archive links/extensions are forbidden: ' + name)
        if name in directories:
            require(member.isdir() and member.size == 0, 'Invalid archive directory: ' + name)
            continue
        require(name in pins and member.isreg(), 'Unexpected archive entry/type: ' + name)
        item = pins[name]
        require(member.size == item['bytes'], 'Invalid archive member size: ' + name)
        stream = archive.extractfile(member)
        require(stream is not None, 'Missing archive member: ' + name)
        with stream:
            if name in outputs:
                atomic_stream(cache / outputs[name], stream, item)
            else:
                # Hash, but do not extract the unowned reference WAVs.
                h = hashlib.sha256()
                count = 0
                while block := stream.read(CHUNK):
                    count += len(block)
                    require(count <= item['bytes'], 'Oversized ignored member')
                    h.update(block)
                require(count == item['bytes'] and h.hexdigest() == item['sha256'],
                        'Invalid ignored archive member hash: ' + name)
    require(seen == set(pins) | directories, 'Missing archive entries')


def prepare(offline=False, root=ROOT):
    root = Path(root).absolute()
    lock = validate_lock(read_small(root / 'verification/voices/model-lock.json'))
    manifest = manifest_bytes(lock)
    assets = root / 'app/src/main/assets'
    model = assets / 'voices/model'
    licenses = assets / 'licenses/voices'
    manifest_path = assets / 'voices/model-manifest.json'
    cache = root / '.cache/voices'
    try:
        validate_manifest(read_small(manifest_path), lock)
    except FileNotFoundError:
        pass
    # Fail on unexpected files instead of silently packaging stale/arbitrary data.
    try:
        with directory(model) as fd:
            require(set(os.listdir(fd)) <= set(MODEL_NAMES), 'Unexpected bundled model entry')
    except FileNotFoundError:
        pass
    targets = [(model / x['name'], x, x['name']) for x in lock['files']]
    members = {x['name']: x for x in lock['members']}
    for source, name in ARCHIVE_LICENSES.items():
        targets.append((licenses / name, members[PREFIX + '/' + source], name))
    targets += [(licenses / x['name'], x, x['name']) for x in lock['licenses']]
    # Check every target before making changes; invalid content may be repaired,
    # but symlinks, hardlinks, directories and device nodes always fail closed.
    missing = [(dest, pin, name) for dest, pin, name in targets if not valid_file(dest, pin)]
    notice_path = licenses / 'NOTICE.txt'
    valid_file(notice_path, {'bytes': len(NOTICE), 'sha256': digest(NOTICE)})
    archive_used = False
    if missing:
        with directory(cache, create=True):
            pass
        archive_needed = any('url' not in pin and not valid_file(cache / name, pin)
                             for _, pin, name in missing)
        if archive_needed:
            archive_path = obtain(cache, lock['archive'], offline)
            unpack_verified(archive_path, cache, lock)
            archive_used = True
        for destination, pin, name in missing:
            source = obtain(cache, pin, offline) if 'url' in pin else cache / name
            require(valid_file(source, pin), 'Invalid prepared input: ' + name)
            with regular_file(source) as stream:
                atomic_stream(destination, stream, pin)
    publish_bytes(notice_path, NOTICE)
    # All seven assets and licenses must verify before publishing readiness metadata.
    for destination, pin, _ in targets:
        require(valid_file(destination, pin), 'Final verification failed: ' + str(destination))
    publish_bytes(manifest_path, manifest)
    validate_manifest(read_small(manifest_path), lock)
    receipt = {'schema': 1, 'model_id': MODEL_ID, 'offline': offline,
               'archive_used': archive_used, 'network_allowed': not offline,
               'model_files': len(MODEL_NAMES), 'model_bytes': sum(x['bytes'] for x in lock['files']),
               'lock_sha256': LOCK_SHA256, 'manifest_sha256': MANIFEST_SHA256,
               'archive': lock['archive'], 'files': lock['files'],
               'licenses': [dict(name=dest.name, bytes=pin['bytes'], sha256=pin['sha256'])
                            for dest, pin, _ in targets if dest.parent == licenses] +
                           [{'name': 'NOTICE.txt', 'bytes': len(NOTICE), 'sha256': digest(NOTICE)}],
               'reference_wavs_touched': False}
    mode = 'offline' if offline else 'online'
    publish_bytes(root / ('verification/voices/preparation-' + mode + '.json'), json_bytes(receipt))
    return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--offline', action='store_true', help='Never use the network')
    args = parser.parse_args()
    try:
        result = prepare(offline=args.offline)
    except (PreparationError, OSError, ValueError, tarfile.TarError) as error:
        parser.exit(1, 'PocketTTS preparation failed: ' + str(error) + '\n')
    print(json.dumps({key: result[key] for key in ('model_id', 'offline', 'archive_used',
                                                'model_files', 'model_bytes', 'manifest_sha256')}))


if __name__ == '__main__':
    main()
