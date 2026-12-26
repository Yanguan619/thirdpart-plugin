#!/usr/bin/env python3
"""Compile and run the offline pixivic plugin tests against the host source API.

Usage (from anywhere):
    python tests/pixivic/run_tests.py --host-classes <vbz sharedandroiddebug kotlin-output dir>

The host classes directory is produced by `kotlin build -m androidApp` in the vbz
workspace (build/artifacts/CompiledJvmArtifact/sharedandroiddebug/kotlin-output).
No network access is used; every HTTP response comes from fixtures/ or fakes.
"""

from __future__ import annotations

import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
PLUGIN_SRC = ROOT / "plugins" / "pixivic"
TEST_SRC = ROOT / "tests" / "pixivic"
FIXTURES = TEST_SRC / "fixtures"
BUILD = TEST_SRC / "build" / "offline-tests" / "pixivic"


def java_dependency(group_path: str, artifact: str, version: str) -> Path:
    home = Path.home()
    base = home / ".gradle" / "caches" / "modules-2" / "files-2.1" / group_path / artifact / version
    matches = sorted(base.glob("*/*.jar"))
    if matches:
        return matches[-1]
    local = os.environ.get("LOCALAPPDATA")
    if local:
        m2 = (
            Path(local)
            / "JetBrains"
            / "Kotlin"
            / ".m2.cache"
            / group_path.replace(".", "/")
            / artifact
            / version
        )
        jars = sorted(m2.glob("*.jar"))
        if jars:
            return jars[0]
    raise SystemExit(f"missing dependency: {group_path}:{artifact}:{version}")


def find_java() -> str:
    candidates = []
    java_home = os.environ.get("JAVA_HOME", "").strip()
    if java_home:
        candidates.append(Path(java_home) / "bin" / "java.exe")
        candidates.append(Path(java_home) / "bin" / "java")
    jdks = Path.home() / ".jdks"
    if jdks.is_dir():
        for jdk in sorted(jdks.iterdir(), reverse=True):
            candidates.append(jdk / "bin" / "java.exe")
            candidates.append(jdk / "bin" / "java")
    local = os.environ.get("LOCALAPPDATA", "")
    if local:
        candidates.append(Path(local) / "Programs" / "Android Studio" / "jbr" / "bin" / "java.exe")
    for candidate in candidates:
        if candidate.is_file():
            version = subprocess.run(
                [str(candidate), "-version"],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            text = version.stderr + version.stdout
            match = re.search(r'version "(\d+)', text)
            if match and int(match.group(1)) >= 25:
                return str(candidate)
    found = shutil.which("java")
    if found:
        return found
    raise SystemExit("java not found")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--host-classes", default=os.environ.get("VBZ_HOST_CLASSES", ""))
    args = parser.parse_args()
    host_classes = Path(args.host_classes) if args.host_classes else None
    if host_classes is None or not host_classes.is_dir():
        raise SystemExit(
            "missing --host-classes pointing to sharedandroiddebug/kotlin-output "
            "(build the vbz android shared module first)"
        )

    local = Path(os.environ.get("LOCALAPPDATA", ""))
    m2_kotlin = local / "JetBrains" / "Kotlin" / ".m2.cache" / "org" / "jetbrains" / "kotlin"
    compiler_jar = (
        m2_kotlin
        / "kotlin-compiler-embeddable"
        / "2.4.20"
        / "kotlin-compiler-embeddable-2.4.20.jar"
    )
    stdlib = m2_kotlin / "kotlin-stdlib" / "2.4.20" / "kotlin-stdlib-2.4.20.jar"
    if not compiler_jar.is_file() or not stdlib.is_file():
        cli_root = local / "JetBrains" / "Kotlin" / "cli"
        cli_dirs = sorted(cli_root.glob("kotlin-cli-*"))
        if not cli_dirs:
            raise SystemExit("kotlin compiler jars not found")
        cli_dir = cli_dirs[-1]
        compiler_jars = sorted((cli_dir / "extra" / "jars").glob("kotlin-compiler-*.jar"))
        compiler_jar = next(
            (j for j in compiler_jars if "embeddable" not in j.name), compiler_jars[-1]
        )
        stdlib_candidates = sorted((cli_dir / "lib").glob("kotlin-stdlib-*.jar"))
        if not stdlib_candidates:
            raise SystemExit("kotlin stdlib not found")
        stdlib = stdlib_candidates[0]
    compiler_cp_parts = [
        str(compiler_jar),
        str(stdlib),
        str(m2_kotlin / "kotlin-script-runtime" / "2.4.20" / "kotlin-script-runtime-2.4.20.jar"),
        str(local / "JetBrains" / "Kotlin" / "cli" / "kotlin-cli-0.13.0" / "lib" / "*"),
    ]
    runtime_jars = [
        stdlib,
        java_dependency("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.11.0"),
        java_dependency("com.squareup.okhttp3", "okhttp", "4.12.0"),
        java_dependency("com.squareup.okio", "okio-jvm", "3.8.0"),
        java_dependency("org.jetbrains.kotlinx", "kotlinx-serialization-json-jvm", "1.13.0"),
        java_dependency("org.jetbrains.kotlinx", "kotlinx-serialization-core-jvm", "1.13.0"),
    ]
    annotation = (
        local
        / "JetBrains/Kotlin/.m2.cache/androidx/annotation/annotation-jvm/1.9.1/annotation-jvm-1.9.1.jar"
    )
    if annotation.is_file():
        runtime_jars.append(annotation)

    android_home_env = os.environ.get("ANDROID_HOME", "").strip()
    android_home = Path(android_home_env) if android_home_env else local / "Android" / "Sdk"
    platforms = sorted((android_home / "platforms").glob("android-*"))
    if platforms:
        runtime_jars.append(platforms[-1] / "android.jar")

    if BUILD.exists():
        shutil.rmtree(BUILD)
    classes = BUILD / "classes"
    classes.mkdir(parents=True)

    sources = sorted(PLUGIN_SRC.rglob("*.kt")) + [TEST_SRC / "PixivicOfflineTest.kt"]
    compile_cp = os.pathsep.join(
        [str(host_classes)] + [str(jar) for jar in runtime_jars]
    )
    java = find_java()
    compile_cmd = [
        java,
        "-cp",
        os.pathsep.join(compiler_cp_parts),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-no-stdlib",
        "-no-reflect",
        "-jvm-target",
        "17",
        "-classpath",
        compile_cp,
        "-d",
        str(classes),
        *[str(path) for path in sources],
    ]
    result = subprocess.run(compile_cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if result.returncode != 0:
        print(result.stdout)
        print(result.stderr, file=sys.stderr)
        raise SystemExit("kotlinc failed for pixivic offline tests")

    run_cp = os.pathsep.join(
        [str(classes), str(host_classes)] + [str(jar) for jar in runtime_jars]
    )
    result = subprocess.run(
        [java, "-cp", run_cp, "PixivicOfflineTestKt", str(FIXTURES)],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    print(result.stdout, end="")
    if result.stderr:
        print(result.stderr, file=sys.stderr, end="")
    return result.returncode


if __name__ == "__main__":
    raise SystemExit(main())
