#!/usr/bin/env python3
"""Real bounded AES-GCM/filesystem checks; no Android, network or device required."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
SOURCE = ROOT / "app/src/main/java/app/nottheomi/ai/TranscriptAttachmentSnapshot.java"
TEST = HERE / "TranscriptAttachmentSnapshotTest.java"
JAVA = Path(os.environ.get("JAVA_HOME", "/usr/lib/jvm/java-17-openjdk-amd64")) / "bin"


def main():
    hashes = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in (SOURCE, TEST)}
    with tempfile.TemporaryDirectory(prefix="transcript-snapshot-") as temporary:
        work = Path(temporary)
        subprocess.run([str(JAVA / "javac"), "--release", "17", "-encoding", "UTF-8",
                        "-d", str(work), str(SOURCE), str(TEST)], check=True, timeout=60)
        result = subprocess.run([str(JAVA / "java"), "-ea", "-Xmx48m", "-cp", str(work),
                                 "app.nottheomi.ai.TranscriptAttachmentSnapshotTest", str(work)],
                                capture_output=True, text=True, timeout=90)
        print(result.stdout, end="")
        if result.stderr:
            print(result.stderr, end="")
        result.check_returncode()
        match = re.search(r"SNAPSHOT PASS scenarios=(\d+) assertions=(\d+)", result.stdout)
        if not match:
            raise AssertionError("Missing test receipt")
    if hashes != {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in (SOURCE, TEST)}:
        raise AssertionError("Sources changed during verification")
    print(json.dumps({"scenarios": int(match[1]), "assertions": int(match[2]),
                      "max_heap": "48 MiB", "sha256": hashes,
                      "scope": "actual production helper, host JCE/filesystem; not Android runtime"}, sort_keys=True))


if __name__ == "__main__":
    main()
