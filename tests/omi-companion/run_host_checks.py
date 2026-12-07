#!/usr/bin/env python3
"""Focused JVM policy checks; no Android SDK, Gradle, devices or downloads."""
import argparse
import hashlib
import json
import pathlib
import re
import subprocess
import tempfile

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
POLICY = ROOT / "app/src/main/java/app/nottheomi/ai/OmiCompanionPolicy.java"
TEST = HERE / "OmiCompanionPolicyHostTest.java"
MAIN = "app.nottheomi.ai.OmiCompanionPolicyHostTest"
EPOCH_GUARD = (
    "return epoch != null && !epoch.isEmpty() && epoch.equals(platform.requestEpoch())\n"
    "                && sameAddress(address, platform.selectedAddress());"
)
EPOCH_FAILURE = (
    "java.lang.AssertionError: EPOCH_ABA_STALE_REQUEST_REJECTED: "
    "expected=false, actual=true"
)


def inventory():
    paths = [POLICY, *(path for path in sorted(HERE.rglob("*")) if path.is_file())]
    return {str(path.relative_to(ROOT)): hashlib.sha256(path.read_bytes()).hexdigest()
            for path in paths}


def compile_java(source, classes, empty_sourcepath):
    classes.mkdir()
    subprocess.run([
        "javac", "--release", "17", "-proc:none", "-classpath", str(classes),
        "-sourcepath", str(empty_sourcepath), "-d", str(classes), str(source), str(TEST),
    ], check=True, cwd=ROOT, timeout=60)


def run_java(classes, scenario=None):
    command = ["java", "-ea", "-cp", str(classes), MAIN]
    if scenario:
        command.append(scenario)
    result = subprocess.run(command, cwd=ROOT, capture_output=True, text=True, timeout=30)
    print(result.stdout, end="", flush=True)
    if result.stderr:
        print(result.stderr, end="", flush=True)
    return result


def verify_counts(result):
    result.check_returncode()
    cases = re.findall(r"^PASS ([a-z0-9_]+): (\d+) assertions$", result.stdout, re.MULTILINE)
    totals = re.findall(
        r"^OmiCompanionPolicyHostTest PASS: (\d+) scenarios; (\d+) assertions$",
        result.stdout, re.MULTILINE,
    )
    if len(totals) != 1 or not cases:
        raise AssertionError("Missing or duplicate JVM test receipt")
    scenarios, assertions = map(int, totals[0])
    if (scenarios != len(cases) or scenarios != len({name for name, _ in cases})
            or assertions != sum(int(count) for _, count in cases)):
        raise AssertionError("Scenario/assertion counts disagree with JVM receipt")
    return scenarios, assertions


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", help="run one named Java scenario; default runs all")
    parser.add_argument("--negative-control", action="store_true",
                        help="also require a disposable epoch-guard mutant to fail epoch_aba")
    args = parser.parse_args()
    before = inventory()
    original = POLICY.read_text(encoding="utf-8")
    negative = {"status": "not_requested"}
    print(f"Target: {ROOT}", flush=True)
    print(f"Policy SHA-256: {before[str(POLICY.relative_to(ROOT))]}", flush=True)
    with tempfile.TemporaryDirectory(prefix="hermes-verify-omi-companion-") as tmp:
        work = pathlib.Path(tmp)
        empty = work / "empty-sourcepath"
        empty.mkdir()
        classes = work / "baseline-classes"
        # Baseline compiles the actual production path, not a reimplementation or copied stub.
        compile_java(POLICY, classes, empty)
        scenarios, assertions = verify_counts(run_java(classes, args.scenario))
        if args.negative_control:
            if original.count(EPOCH_GUARD) != 1:
                raise AssertionError("Epoch mutation anchor changed; update the disposable mutation explicitly")
            mutant = work / "mutant" / "OmiCompanionPolicy.java"
            mutant.parent.mkdir()
            mutant.write_text(original.replace(
                EPOCH_GUARD, "return sameAddress(address, platform.selectedAddress());", 1,
            ), encoding="utf-8")
            mutant_classes = work / "mutant-classes"
            compile_java(mutant, mutant_classes, empty)
            print("NEGATIVE CONTROL: disposable currentRequest epoch-guard removal", flush=True)
            failed = run_java(mutant_classes, "epoch_aba")
            if failed.returncode != 1 or EPOCH_FAILURE not in failed.stderr:
                raise AssertionError("Mutant did not fail at the intended A->B->A stale-epoch assertion")
            negative = {
                "status": "expected_assertion_failure",
                "scenario": "epoch_aba",
                "process_exit": failed.returncode,
                "assertion": "EPOCH_ABA_STALE_REQUEST_REJECTED",
            }
            print("Negative control PASS: mutant rejected by intended epoch assertion", flush=True)
    if work.exists():
        raise AssertionError(f"Temporary build/mutation directory was not removed: {work}")
    after = inventory()
    if before != after:
        raise AssertionError("Policy or owned test inputs changed during verification; rerun against a stable snapshot")
    print(json.dumps({
        "verification": "ad-hoc",
        "target": str(ROOT),
        "status": "passed",
        "scenarios": scenarios,
        "assertions": assertions,
        "negative_control": negative,
        "policy_sha256": before[str(POLICY.relative_to(ROOT))],
        "input_sha256": before,
        "inputs_unchanged": before == after,
        "temporary_artifacts_removed": not work.exists(),
        "scope": "production Java policy + fake Boundary; no Android or physical-device proof",
    }, sort_keys=True))


if __name__ == "__main__":
    main()
