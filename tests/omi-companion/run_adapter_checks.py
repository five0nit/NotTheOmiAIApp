#!/usr/bin/env python3
"""Run real Omi companion adapter/service/policy against handcrafted host boundaries."""
import argparse
import hashlib
import json
import pathlib
import re
import subprocess
import sys
import tempfile

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
PRODUCTION = [ROOT / "app/src/main/java/app/nottheomi/ai" / name for name in (
    "OmiCompanion.java", "OmiCompanionService.java", "OmiCompanionPolicy.java",
)]
MAIN = "app.nottheomi.ai.OmiCompanionAdapterHostTest"


def inventory(paths):
    return {str(path.relative_to(ROOT)): hashlib.sha256(path.read_bytes()).hexdigest()
            for path in sorted(paths)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", help="execute one named Java scenario instead of all")
    parser.add_argument("--sdk-jar", type=pathlib.Path,
                        help="optionally compile production against this real android.jar; never execute it")
    args = parser.parse_args()
    android = sorted((HERE / "android-stubs").rglob("*.java"))
    app = sorted((HERE / "app-stubs").rglob("*.java"))
    test = HERE / "OmiCompanionAdapterHostTest.java"
    owned = [path for path in HERE.rglob("*") if path.is_file()]
    before = inventory([*PRODUCTION, *owned])
    sdk = {"status": "not_requested"}
    print(f"Target: {ROOT}", flush=True)
    with tempfile.TemporaryDirectory(prefix="hermes-verify-omi-adapter-") as tmp:
        work = pathlib.Path(tmp)
        classes, empty = work / "host-classes", work / "empty-sourcepath"
        classes.mkdir(); empty.mkdir()
        common = ["javac", "--release", "17", "-proc:none", "-sourcepath", str(empty)]
        subprocess.run([*common, "-classpath", str(classes), "-d", str(classes),
                        *map(str, android + app + PRODUCTION + [test])],
                       cwd=ROOT, check=True, timeout=90)
        command = ["java", "-ea", "-cp", str(classes), MAIN]
        if args.scenario:
            command.append(args.scenario)
        result = subprocess.run(command, cwd=ROOT, capture_output=True, text=True, timeout=60)
        print(result.stdout, end="", flush=True)
        if result.stderr:
            print(result.stderr, end="", flush=True)
        cases = re.findall(r"^(PASS|FAIL) ([a-z0-9_]+): (\d+) assertions(?:;.*)?$",
                           result.stdout, re.MULTILINE)
        totals = re.findall(r"^OmiCompanionAdapterHostTest RESULT: (\d+) passed; (\d+) failed; (\d+) assertions$",
                            result.stdout, re.MULTILINE)
        if len(totals) != 1 or not cases:
            raise AssertionError("Missing or duplicate JVM scenario receipt")
        passed, failed, assertions = map(int, totals[0])
        if (passed + failed != len(cases) or len({name for _, name, _ in cases}) != len(cases)
                or passed != sum(status == "PASS" for status, _, _ in cases)
                or failed != sum(status == "FAIL" for status, _, _ in cases)
                or assertions != sum(int(count) for _, _, count in cases)
                or result.returncode != (1 if failed else 0)):
            raise AssertionError("JVM exit/counts disagree with enumerated scenario results")
        if args.sdk_jar:
            sdk_jar = args.sdk_jar.resolve(strict=True)
            sdk_hash = hashlib.sha256(sdk_jar.read_bytes()).hexdigest()
            sdk_classes = work / "sdk-classes"
            sdk_classes.mkdir()
            # No handcrafted android.* sources or host test in this compile: verify actual SDK signatures.
            compilation = subprocess.run([*common, "-classpath", str(sdk_jar), "-d", str(sdk_classes),
                                          *map(str, app + PRODUCTION)],
                                         cwd=ROOT, capture_output=True, text=True, timeout=90)
            print(compilation.stdout, end="", flush=True)
            print(compilation.stderr, end="", flush=True)
            sdk = {"status": "passed" if compilation.returncode == 0 else "failed",
                   "exit_code": compilation.returncode, "path": str(sdk_jar), "sha256": sdk_hash,
                   "executed": False}
            if sdk_hash != hashlib.sha256(sdk_jar.read_bytes()).hexdigest():
                raise AssertionError("SDK jar changed during signature compile")
    if work.exists():
        raise AssertionError("Temporary host/SDK class directories not removed")
    after = inventory([*PRODUCTION, *(path for path in HERE.rglob("*") if path.is_file())])
    if before != after:
        raise AssertionError("Production or test input drift during adapter verification; rerun on stable input")
    status = "failed" if failed or sdk["status"] == "failed" else "passed"
    print(json.dumps({
        "verification": "ad-hoc", "target": str(ROOT), "status": status,
        "scenarios": len(cases), "passed": passed, "failed": failed,
        "assertions_executed": assertions,
        "failed_scenarios": [name for state, name, _ in cases if state == "FAIL"],
        "host_jvm_exit": result.returncode, "sdk_signature_compile": sdk,
        "input_sha256": before, "inputs_unchanged": before == after,
        "temporary_artifacts_removed": not work.exists(),
        "scope": "production adapter/service/policy; handcrafted Android and sibling-app boundaries; no Android runtime proof",
    }, sort_keys=True))
    return 1 if status == "failed" else 0


if __name__ == "__main__":
    sys.exit(main())
