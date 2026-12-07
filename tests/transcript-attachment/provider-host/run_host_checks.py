#!/usr/bin/env python3
"""Compile complete, unchanged production classes and exercise explicit host doubles.

No Gradle, network, device, or third-party Python/Java dependency is used. The Android
SDK jar provides unexecuted UI signatures; all exercised Android and JNA methods are
explicit stubs in this subtree. An unexpected UI call fails, rather than silently succeeding.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
SOURCE = ROOT / "app/src/main/java/app/nottheomi/ai"
PRODUCTION = ("TranscriptShareProvider.java", "TranscriptEmail.java", "TranscriptAttachmentSnapshot.java")
SCENARIOS = (
    "immutable_metadata", "labeled_selection", "deleted_query", "deleted_open",
    "permissions_tampering", "expiry_boundary", "scheduled_expiry", "revoke_backpressure",
    "cancel_backpressure", "expiry_backpressure", "cancel_before_open", "pipe_flags", "pipe_setup_failures", "writer_capacity",
    "lease_success_partial", "lease_write_failure", "lease_metadata_failure", "closed_recipient",
    "single_preparation", "grant_capacity", "preparation_failures", "empty_recreate",
    "invalid_requests", "attachment_intent", "saved_reader_action",
)
NEGATIVE_CONTROLS = (
    ("unknown_size", "TranscriptShareProvider.java", "values[i] = grant.snapshot.size;", "values[i] = null;", "immutable_metadata"),
    ("labeled_fallback", "TranscriptShareProvider.java", "if (labeled) store.exportLabeledText(id, out);", "if (labeled) store.exportText(id, out);", "labeled_selection"),
    ("bypass_lease", "TranscriptShareProvider.java", "grant.store.withSavedReader(grant.id, () -> grant.snapshot.writeTo(output, check));", "grant.snapshot.writeTo(output, check);", "lease_success_partial"),

    ("wrong_clip_mime", "TranscriptEmail.java", 'new String[]{"text/plain"}', 'new String[]{"application/octet-stream"}', "attachment_intent"),
    ("discard_pipe_flags", "TranscriptShareProvider.java", "flags | OsConstants.O_NONBLOCK", "OsConstants.O_NONBLOCK", "pipe_flags"),
    ("ignore_setfl_failure", "TranscriptShareProvider.java", "flags | OsConstants.O_NONBLOCK}) < 0)", "flags | OsConstants.O_NONBLOCK}) < -1)", "pipe_setup_failures"),
)


def digest(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def android_jar(explicit: str | None) -> Path:
    if explicit:
        path = Path(explicit)
    else:
        sdk = Path(os.environ.get("ANDROID_HOME", os.environ.get("ANDROID_SDK_ROOT",
                   str(Path.home() / ".openclaw/workspace/.android-sdk"))))
        jars = list((sdk / "platforms").glob("android-*/android.jar"))
        if not jars:
            raise SystemExit("No Android SDK jar: supply --android-jar (compile-only UI signatures).")
        path = max(jars, key=lambda jar: int(jar.parent.name.split("-")[-1]))
    if not path.is_file():
        raise SystemExit(f"Android jar not found: {path}")
    return path


def java_tool(name: str) -> str:
    home = os.environ.get("JAVA_HOME")
    if home:
        path = Path(home) / "bin" / name
        if not path.is_file():
            raise SystemExit(f"JAVA_HOME has no {name}: {path}")
        return str(path)
    path = shutil.which(name)
    if not path:
        raise SystemExit(f"{name} not found: set JAVA_HOME to Java 17 or newer")
    return path


def saved_reader_source() -> str:
    """Execute the exact production callback body against controlled metadata/lease primitives."""
    source = (SOURCE / "Recordings.java").read_text()
    start = source.index("    interface ReaderAction {")
    end = source.index("    private Metadata acquireReader(String id)", start)
    return source[start:end]


def compile_sources(work: Path, jar: Path, sources: list[Path]) -> Path:
    classes = work / "classes"
    classes.mkdir(parents=True)
    store_source = work / "Recordings.java"
    template = HERE / "stubs/app/nottheomi/ai/Recordings.java"
    store_source.write_text(template.read_text().replace("    /* PRODUCTION_SAVED_READER */", saved_reader_source()))
    stubs = sorted(path for path in (HERE / "stubs").rglob("*.java") if path != template)
    subprocess.run([java_tool("javac"), "--release", "17", "-encoding", "UTF-8",
                    "-cp", str(jar), "-d", str(classes),
                    *map(str, stubs), str(store_source),
                    str(HERE / "ProviderHostTest.java"), *map(str, sources)],
                   check=True, timeout=90)
    return classes


def run_scenario(classes: Path, jar: Path, scenario: str, cache: Path) -> subprocess.CompletedProcess:
    return subprocess.run([java_tool("java"), "-ea", "-Xmx256m", "-cp", os.pathsep.join((str(classes), str(jar))),
                           "app.nottheomi.ai.ProviderHostTest", scenario, str(cache)],
                          capture_output=True, text=True, timeout=30)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--android-jar")
    parser.add_argument("--scenario", choices=SCENARIOS)
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("--negative-controls", action="store_true",
                        help="also prove tests reject explicitly labeled disposable source mutations")
    parser.add_argument("--receipt", type=Path, help="optional machine-readable output, normally stdout only")
    args = parser.parse_args()
    if args.repeat < 1:
        parser.error("--repeat must be positive")
    jar = android_jar(args.android_jar)
    sources = [SOURCE / name for name in PRODUCTION]
    hashes = {name: digest(SOURCE / name) for name in (*PRODUCTION, "Recordings.java")}
    verification_paths = [Path(__file__).resolve(), HERE / "ProviderHostTest.java", ROOT / "app/build.gradle",
                          *sorted((HERE / "stubs").rglob("*.java"))]
    verification_hashes = {str(path.relative_to(ROOT)): digest(path) for path in verification_paths}
    saved_reader_source()
    scenarios = (args.scenario,) if args.scenario else SCENARIOS
    results, negative_results = [], []
    # tempfile honors TMPDIR; all synthetic cache/compile products are removed at exit.
    with tempfile.TemporaryDirectory(prefix="transcript-provider-host-") as temporary:
        work = Path(temporary)
        classes = compile_sources(work / "current", jar, sources)
        for iteration in range(args.repeat):
            for scenario in scenarios:
                result = run_scenario(classes, jar, scenario, work / f"cache-{iteration}-{scenario}")
                print(result.stdout, end="", flush=True)
                if result.stderr:
                    print(result.stderr, end="", flush=True)
                result.check_returncode()
                matches = re.findall(rf"ProviderHostTest PASS {re.escape(scenario)}: (\d+) assertions", result.stdout)
                if len(matches) != 1:
                    raise AssertionError(f"missing/duplicate scenario receipt: {scenario}")
                results.append({"scenario": scenario, "iteration": iteration + 1, "assertions": int(matches[0])})
        if args.negative_controls:
            for label, filename, old, new, scenario in NEGATIVE_CONTROLS:
                original = (SOURCE / filename).read_text()
                if original.count(old) != 1:
                    raise AssertionError(f"negative-control anchor changed: {label}")
                mutation_dir = work / f"negative-{label}"
                mutation_dir.mkdir()
                mutation = mutation_dir / filename
                mutation.write_text(original.replace(old, new))
                mutated_sources = [mutation if source.name == filename else source for source in sources]
                mutated_classes = compile_sources(mutation_dir, jar, mutated_sources)
                result = run_scenario(mutated_classes, jar, scenario, mutation_dir / "cache")
                if result.returncode == 0 or "AssertionError" not in result.stderr:
                    raise AssertionError(f"negative control was not rejected by assertion: {label}\n{result.stdout}\n{result.stderr}")
                reason = next(line for line in result.stderr.splitlines() if "AssertionError" in line)
                negative_results.append({"mutation": label, "scenario": scenario, "rejected": True, "reason": reason})
                print(f"NEGATIVE CONTROL rejected {label}: {reason}", flush=True)
    if hashes != {name: digest(SOURCE / name) for name in hashes}:
        raise AssertionError("Production source changed during verification; rerun against final bytes")
    if verification_hashes != {str(path.relative_to(ROOT)): digest(path) for path in verification_paths}:
        raise AssertionError("Verification source changed during execution; rerun against final bytes")
    receipt = {
        "scope": "full production classes on Java 17; explicit Android/JNA/store doubles; real AES-GCM snapshot",
        "source_sha256": hashes,
        "verification_sha256": verification_hashes,
        "android_jar": str(jar),
        "android_jar_sha256": digest(jar),
        "scenario_runs": len(results),
        "assertions": sum(result["assertions"] for result in results),
        "results": results,
        "negative_controls": negative_results,
        "limitations": ["No real Android Binder, Uri grants, kernel pipe, Os.write/poll, or cancellation dispatch",
                        "JNA/libc is an explicit boundary double; native loading, ABI and fcntl execution are not verified",
                        "Recordings is a contract double, not real encrypted store/Keystore/metadata authentication",
                        "Only TranscriptEmail.attachmentIntent executes; UI chooser/lifecycle/client behavior is not exercised",
                        "No device, email-client, network, installation, or commit actions"],
    }
    if args.receipt:
        args.receipt.parent.mkdir(parents=True, exist_ok=True)
        args.receipt.write_text(json.dumps(receipt, indent=2) + "\n")
    print("SOURCE SHA256 " + json.dumps(hashes, sort_keys=True), flush=True)
    print(f"Provider host PASS: {len(results)} scenario runs; {receipt['assertions']} assertions; "
          f"{len(negative_results)} negative controls rejected; full unchanged provider + email + AES-GCM helper.", flush=True)


if __name__ == "__main__":
    main()
