#!/usr/bin/env python3
"""Offline Linux/JDK17 real-Whisper host lifecycle probe (not Android acceptance).

Only pinned public inputs are read. Each run copies verified dependencies into a
unique directory under $TMPDIR, builds actual production CMake/JNI/Java sources,
and retains receipt.json plus command logs. No ADB, microphone, services, Gradle,
private stores, downloads, or package installation. Requires local libseccomp,
cmake, g++, make, and JDK17. Network syscalls are denied for this process and all
children; inability to install the filter is a hard failure, not a fallback.

Example:
  python3 tests/whisper-native/run_real_lifecycle_probe.py --offline \
      --cache-dir /path/to/verified/.cache --timeout-seconds 900
"""
import argparse
import ctypes
import ctypes.util
import errno
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import platform
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import traceback

ROOT = Path(__file__).resolve().parents[2]
TESTS = Path(__file__).resolve().parent
JAVA = ROOT / "app/src/main/java/app/nottheomi/ai"
CPP = ROOT / "app/src/main/cpp"
JFK = ROOT / "app/src/androidTest/assets/jfk.wav"
JFK_SHA = "59dfb9a4acb36fe2a2affc14bacbee2920ff435cb13cc314a08c13f66ba7860e"
SOURCE_COMMIT = "6e4ab854f67f743900934a703d5603419384c961"
SOURCE_SHA = "55b585aec5e1bc03e2a5cea61da97c6406fa833996cf7daeed704972273cc039"
MODEL_SHA = "bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30"


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def deny_network():
    """Kernel-enforced denylist, inherited across exec; AF_UNIX socketpair allowed."""
    require(platform.system() == "Linux", "Linux seccomp required")
    libpath = ctypes.util.find_library("seccomp")
    require(libpath is not None, "Local libseccomp required; no automatic installation")
    lib = ctypes.CDLL(libpath, use_errno=True)
    lib.seccomp_init.argtypes = [ctypes.c_uint32]
    lib.seccomp_init.restype = ctypes.c_void_p
    lib.seccomp_syscall_resolve_name.argtypes = [ctypes.c_char_p]
    lib.seccomp_syscall_resolve_name.restype = ctypes.c_int
    lib.seccomp_rule_add.argtypes = [ctypes.c_void_p, ctypes.c_uint32, ctypes.c_int, ctypes.c_uint]
    lib.seccomp_rule_add.restype = ctypes.c_int
    lib.seccomp_load.argtypes = [ctypes.c_void_p]
    lib.seccomp_load.restype = ctypes.c_int
    lib.seccomp_release.argtypes = [ctypes.c_void_p]
    context = lib.seccomp_init(0x7FFF0000)  # SCMP_ACT_ALLOW
    require(bool(context), "seccomp_init failed")
    denied = []
    try:
        for name in ("socket", "connect", "bind", "listen", "accept", "accept4",
                     "sendto", "sendmsg", "sendmmsg", "recvfrom", "recvmsg", "recvmmsg",
                     "io_uring_setup", "io_uring_enter", "io_uring_register"):
            syscall = lib.seccomp_syscall_resolve_name(name.encode("ascii"))
            require(syscall >= 0, f"Unresolved required syscall: {name}")
            require(lib.seccomp_rule_add(context, 0x00050000 | errno.EPERM, syscall, 0) == 0,
                    f"seccomp_rule_add failed: {name}")
            denied.append(name)
        require(lib.seccomp_load(context) == 0, "seccomp_load failed")
    finally:
        lib.seccomp_release(context)
    probes = []
    for family in (socket.AF_INET, socket.AF_INET6, socket.AF_UNIX):
        try:
            candidate = socket.socket(family, socket.SOCK_STREAM)
        except PermissionError as error:
            require(error.errno == errno.EPERM, "Wrong socket rejection")
            probes.append({"family": int(family), "errno": error.errno})
        else:
            candidate.close()
            raise AssertionError("Network filter did not reject socket creation")
    return {"mechanism": "Linux seccomp EPERM inherited by subprocesses; close_fds=True",
            "denied_syscalls": denied, "negative_controls": probes,
            "socketpair": "allowed; not Internet access"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true", required=True,
                        help="Required acknowledgement: no downloads or network fallback")
    parser.add_argument("--cache-dir", type=Path, default=ROOT / ".cache",
                        help="Read-only cache containing pinned archive, source and model")
    parser.add_argument("--java-home", type=Path, default=Path("/usr/lib/jvm/java-17-openjdk-amd64"))
    parser.add_argument("--timeout-seconds", type=int, default=900,
                        help="One overall monotonic deadline for verification/build/JVM")
    parser.add_argument("--jobs", type=int, default=4)
    args = parser.parse_args()
    require(args.timeout_seconds >= 1 and 1 <= args.jobs <= 8, "Invalid timeout/jobs")
    scratch_value = os.environ.get("TMPDIR")
    if not scratch_value:
        raise ValueError("Set TMPDIR to an explicitly approved scratch directory")
    scratch = Path(scratch_value).resolve()
    require(scratch.is_dir(), "TMPDIR must already exist")
    output = Path(tempfile.mkdtemp(prefix="real-whisper-lifecycle-", dir=scratch))
    began = time.monotonic()
    deadline = began + args.timeout_seconds
    receipt = {"result": "RUNNING", "scope": "host real-Whisper JNI lifecycle; in-memory checkpoint only",
               "offline": True, "repo": str(ROOT), "output_dir": str(output),
               "timeout_seconds": args.timeout_seconds, "commands": [],
               "not_verified": ["Android encrypted-store persistence", "Android device/runtime acceptance",
                                "JobService lifecycle", "process-death durability", "private audio"]}
    receipt_path = output / "receipt.json"

    def save():
        receipt_path.write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n")

    def remaining():
        value = deadline - time.monotonic()
        require(value > 0, "Overall probe deadline exceeded")
        return value

    environment = {k: v for k, v in os.environ.items() if k not in (
        "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH",
        "LD_PRELOAD", "LD_LIBRARY_PATH", "CMAKE_TOOLCHAIN_FILE", "CMAKE_PREFIX_PATH",
        "CFLAGS", "CXXFLAGS", "CPPFLAGS", "LDFLAGS")}
    environment.update({"JAVA_HOME": str(args.java_home), "TMPDIR": str(output),
                        "HOME": str(output / "home"), "XDG_CACHE_HOME": str(output / "home/cache"),
                        "SOURCE_DATE_EPOCH": "0", "LC_ALL": "C", "PYTHONDONTWRITEBYTECODE": "1"})
    (output / "home").mkdir()

    def run(name, command):
        command = [str(x) for x in command]
        log = output / f"{name}.log"
        item = {"name": name, "argv": command, "cwd": str(ROOT), "log": str(log)}
        receipt["commands"].append(item)
        save()
        started = time.monotonic()
        with log.open("w") as stream:
            process = subprocess.Popen(command, cwd=ROOT, env=environment, stdout=stream,
                                       stderr=subprocess.STDOUT, start_new_session=True, close_fds=True)
            try:
                code = process.wait(timeout=remaining())
            except BaseException:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
                item["terminated_process_group"] = True
                raise
            finally:
                item["seconds"] = round(time.monotonic() - started, 6)
                item["returncode"] = process.returncode
                save()
        require(code == 0, f"{name} failed ({code}); see {log}")
        return log.read_text()

    print(f"REAL_WHISPER_RECEIPT={receipt_path}", flush=True)
    save()
    try:
        receipt["network"] = deny_network()
        sys.dont_write_bytecode = True
        spec = importlib.util.spec_from_file_location("pinned_whisper_dependencies", ROOT / "scripts/prepare_whisper.py")
        if spec is None or spec.loader is None:
            raise ValueError("Pinned preparation module unavailable")
        prepare = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(prepare)
        require((prepare.COMMIT, prepare.SOURCE_SHA, prepare.MODEL_SHA) ==
                (SOURCE_COMMIT, SOURCE_SHA, MODEL_SHA), "Dependency pins changed; explicit probe review required")
        cache = args.cache_dir.resolve()
        archive = cache / prepare.ARCHIVE_NAME
        source = cache / prepare.SOURCE.name
        model = cache / "whisper-models" / prepare.MODEL
        prepare.require_hash(archive, SOURCE_SHA)
        prepare.require_hash(model, MODEL_SHA)
        require(model.stat().st_size == prepare.MODEL_BYTES, "Model size differs")
        verified = prepare.verify_source(archive, source, repair_missing=False)
        prepare.require_hash(JFK, JFK_SHA)
        require((source / "samples/jfk.wav").read_bytes() == JFK.read_bytes(), "JFK differs from pinned upstream archive")
        receipt["dependencies"] = {"read_only_cache": str(cache), "source_commit": SOURCE_COMMIT,
                                   "source_archive_sha256": SOURCE_SHA, "source_files_verified": verified,
                                   "model_sha256": MODEL_SHA, "model_bytes": model.stat().st_size,
                                   "model_revision": prepare.REVISION, "jfk_sha256": JFK_SHA}
        # Never build inside a cache another lane is preparing, or mutate baseline inputs.
        deps = output / "dependencies"
        deps.mkdir()
        copied_archive = deps / archive.name
        copied_source = deps / source.name
        copied_model = deps / model.name
        shutil.copyfile(archive, copied_archive)
        shutil.copytree(source, copied_source)
        shutil.copyfile(model, copied_model)
        prepare.require_hash(copied_archive, SOURCE_SHA)
        prepare.require_hash(copied_model, MODEL_SHA)
        prepare.verify_source(copied_archive, copied_source, repair_missing=False)
        sources = [ROOT / "scripts/prepare_whisper.py", CPP / "CMakeLists.txt", CPP / "whisper_jni.cpp",
                   CPP / "whisper_safety.h", CPP / "exports.map", JAVA / "WhisperModel.java",
                   JAVA / "WhisperNative.java", JAVA / "RefinementEngine.java",
                   TESTS / "RealWhisperLifecycleProbe.java", Path(__file__).resolve(), JFK]
        before = {str(path.relative_to(ROOT)): sha(path) for path in sources}
        receipt["source_sha256"] = before
        receipt["git_head"] = run("git-head", ["git", "rev-parse", "HEAD"]).strip()
        receipt["java_version"] = run("java-version", [args.java_home / "bin/java", "-version"]).strip()
        require('version "17.' in receipt["java_version"], "JDK17 required")
        receipt["cmake_version"] = run("cmake-version", ["cmake", "--version"]).splitlines()[0]
        receipt["compiler_version"] = run("compiler-version", ["g++", "--version"]).splitlines()[0]
        build = output / "build-real-lifecycle"
        run("cmake-configure", ["cmake", "-S", CPP, "-B", build, "-DCMAKE_BUILD_TYPE=Release",
                                "-DNOTTHEOMI_HOST_TEST=ON", f"-DWHISPER_SOURCE={copied_source}",
                                "-DFETCHCONTENT_FULLY_DISCONNECTED=ON", "-DCMAKE_C_COMPILER=/usr/bin/gcc",
                                "-DCMAKE_CXX_COMPILER=/usr/bin/g++"])
        run("cmake-build", ["cmake", "--build", build, "--parallel", args.jobs, "--target", "nottheomi-whisper"])
        library = build / "libnottheomi-whisper.so"
        require(library.is_file(), "Production JNI library missing")
        cmake_cache = (build / "CMakeCache.txt").read_text()
        for option in ("GGML_CUDA", "GGML_METAL", "GGML_VULKAN", "GGML_RPC", "WHISPER_CURL", "GGML_OPENMP"):
            require(f"{option}:BOOL=OFF" in cmake_cache, f"Unexpected enabled backend: {option}")
        receipt["build"] = {"production_cmake": True, "cpu_only": True, "fake_backend": False,
                            "library_sha256": sha(library), "library_path": str(library),
                            "cmake_cache_sha256": sha(build / "CMakeCache.txt")}
        classes = output / "classes"
        classes.mkdir()
        run("javac", [args.java_home / "bin/javac", "-encoding", "UTF-8", "-d", classes,
                      JAVA / "WhisperNative.java", JAVA / "WhisperModel.java", JAVA / "RefinementEngine.java",
                      TESTS / "RealWhisperLifecycleProbe.java"])
        receipt["class_sha256"] = {str(p.relative_to(classes)): sha(p) for p in sorted(classes.rglob("*.class"))}
        text = run("java-probe", [args.java_home / "bin/java", "-Xcheck:jni", "-Xms64m", "-Xmx512m",
                                  "-XX:+DisableAttachMechanism", "-XX:+PerfDisableSharedMem",
                                  f"-Djava.io.tmpdir={output}", f"-Djava.library.path={build}", "-cp", classes,
                                  "app.nottheomi.ai.RealWhisperLifecycleProbe", copied_model, JFK])
        # A single JSON object is also a no-unexpected-native/JNI-logging assertion.
        proof = json.loads(text)
        require(proof["result"] == "PASS_REAL_WHISPER_HOST_LIFECYCLE", "Wrong JVM probe verdict")
        require(len(proof["commits"]) == 3 and proof["decoder_attempts"] == 4, "Wrong lifecycle counts")
        receipt["probe"] = proof
        after = {str(path.relative_to(ROOT)): sha(path) for path in sources}
        require(before == after, "Production/test sources changed during probe")
        prepare.verify_source(copied_archive, copied_source, repair_missing=False)
        prepare.require_hash(copied_model, MODEL_SHA)
        # Re-read original inputs too: the read-only cache must remain byte-identical.
        prepare.verify_source(archive, source, repair_missing=False)
        prepare.require_hash(model, MODEL_SHA)
        remaining()
        receipt["source_and_dependency_hashes_unchanged"] = True
        receipt["result"] = "PASS_REAL_WHISPER_HOST_LIFECYCLE"
        returncode = 0
    except BaseException as error:
        receipt["result"] = "FAIL_REAL_WHISPER_HOST_LIFECYCLE"
        receipt["error"] = f"{type(error).__name__}: {error}"
        (output / "failure.log").write_text(traceback.format_exc())
        returncode = 1
    finally:
        receipt["elapsed_seconds"] = round(time.monotonic() - began, 6)
        receipt["log_sha256"] = {p.name: sha(p) for p in sorted(output.glob("*.log"))}
        save()
        print(json.dumps({"result": receipt["result"], "receipt": str(receipt_path),
                          "receipt_sha256": sha(receipt_path), "elapsed_seconds": receipt["elapsed_seconds"],
                          "error": receipt.get("error")}, indent=2), flush=True)
    return returncode


if __name__ == "__main__":
    sys.exit(main())
