#!/usr/bin/env python3
"""Build script for SCR Overview (com.sec.android.app.launcher v0.4.8).

Uses JDK 17, Android SDK platforms/android-34, and build-tools/35.0.0.
Never stores or commits any keystore inside the repository.
"""

import hashlib
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
SRC_MAIN = ROOT / "src" / "main"
JAVA_SRC = SRC_MAIN / "java"
RES_DIR = SRC_MAIN / "res"
MANIFEST = SRC_MAIN / "AndroidManifest.xml"
OUT_APK = ROOT / "build" / "SCROverview.apk"


def find_sdk() -> Path:
    for env in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        val = os.environ.get(env)
        if val and Path(val).is_dir():
            return Path(val)
    default = Path.home() / "AppData" / "Local" / "Android" / "Sdk"
    if default.is_dir():
        return default
    raise FileNotFoundError("Android SDK not found. Set ANDROID_SDK_ROOT.")


def find_tool(directory: Path, name: str) -> str:
    for ext in (".exe", ".bat", ""):
        candidate = directory / f"{name}{ext}"
        if candidate.is_file():
            return str(candidate)
    raise FileNotFoundError(f"Tool {name} not found in {directory}")


def run(cmd: list[str], cwd: Path | None = None) -> None:
    print("+", " ".join(cmd))
    subprocess.check_call(cmd, cwd=cwd)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(1024 * 1024):
            h.update(chunk)
    return h.hexdigest()


def build() -> Path:
    sdk = find_sdk()
    android_jar = sdk / "platforms" / "android-34" / "android.jar"
    if not android_jar.is_file():
        raise FileNotFoundError(f"Missing {android_jar}")

    build_tools = sdk / "build-tools" / "35.0.0"
    aapt2 = find_tool(build_tools, "aapt2")
    d8 = find_tool(build_tools, "d8")
    zipalign = find_tool(build_tools, "zipalign")
    apksigner = find_tool(build_tools, "apksigner")

    javac = shutil.which("javac")
    if not javac:
        raise FileNotFoundError("javac not found on PATH")

    keystore = Path(
        os.environ.get("SCROVERVIEW_KEYSTORE")
        or (Path.home() / ".android" / "debug.keystore")
    )
    if not keystore.is_file():
        raise FileNotFoundError(f"Keystore not found: {keystore}")
    ks_pass = os.environ.get("SCROVERVIEW_STORE_PASSWORD", "android")
    key_alias = os.environ.get("SCROVERVIEW_KEY_ALIAS", "androiddebugkey")
    key_pass = os.environ.get("SCROVERVIEW_KEY_PASSWORD", "android")

    OUT_APK.parent.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="scroverview_build_") as td:
        tmp = Path(td)
        res_zip = tmp / "compiled_res.zip"
        gen_java = tmp / "gen"
        classes_dir = tmp / "classes"
        dex_dir = tmp / "dex"
        unsigned_apk = tmp / "unsigned.apk"
        aligned_apk = tmp / "aligned.apk"
        gen_java.mkdir()
        classes_dir.mkdir()
        dex_dir.mkdir()

        # 1. Compile resources
        run([aapt2, "compile", "--dir", str(RES_DIR), "-o", str(res_zip)])

        # 2. Link resources & generate R.java
        run([
            aapt2, "link",
            "--proto-format" if False else "--auto-add-overlay",
            "-I", str(android_jar),
            "--manifest", str(MANIFEST),
            "--java", str(gen_java),
            "--min-sdk-version", "30",
            "--target-sdk-version", "30",
            "-o", str(unsigned_apk),
            str(res_zip),
        ])

        # 3. Compile Java 17 sources (target bytecode 11 for d8 compatibility)
        java_files = sorted(str(p) for p in JAVA_SRC.rglob("*.java"))
        java_files += sorted(str(p) for p in gen_java.rglob("*.java"))
        if not java_files:
            raise RuntimeError("No Java source files found")

        sources_list = tmp / "sources.txt"
        sources_list.write_text("\n".join(java_files), encoding="utf-8")

        run([
            javac,
            "--release", "11",
            "-encoding", "UTF-8",
            "-Xlint:-deprecation",
            "-classpath", str(android_jar),
            "-d", str(classes_dir),
            f"@{sources_list}",
        ])

        # 4. Dex with d8
        class_files = sorted(str(p) for p in classes_dir.rglob("*.class"))
        d8_list = tmp / "classes.txt"
        d8_list.write_text("\n".join(class_files), encoding="utf-8")
        # d8 on Windows accepts jar or class list; zip classes into jar for clean arg length
        classes_jar = tmp / "classes.jar"
        with zipfile.ZipFile(classes_jar, "w", compression=zipfile.ZIP_STORED) as zf:
            for cf in classes_dir.rglob("*.class"):
                zf.write(cf, cf.relative_to(classes_dir).as_posix())

        run([
            d8,
            "--release",
            "--min-api", "30",
            "--lib", str(android_jar),
            "--output", str(dex_dir),
            str(classes_jar),
        ])

        # 5. Add classes.dex to unsigned APK
        dex_file = dex_dir / "classes.dex"
        if not dex_file.is_file():
            raise RuntimeError("d8 did not produce classes.dex")
        with zipfile.ZipFile(unsigned_apk, "a", compression=zipfile.ZIP_DEFLATED) as zf:
            zf.write(dex_file, "classes.dex")

        # 6. Zipalign (4-byte alignment)
        run([zipalign, "-f", "-p", "4", str(unsigned_apk), str(aligned_apk)])

        # 7. Sign with apksigner (v1+v2+v3)
        run([
            apksigner, "sign",
            "--ks", str(keystore),
            "--ks-pass", f"pass:{ks_pass}",
            "--ks-key-alias", key_alias,
            "--key-pass", f"pass:{key_pass}",
            "--v1-signing-enabled", "true",
            "--v2-signing-enabled", "true",
            "--v3-signing-enabled", "true",
            "--out", str(OUT_APK),
            str(aligned_apk),
        ])

        # 8. Verify
        run([apksigner, "verify", "--verbose", str(OUT_APK)])

    digest = sha256_file(OUT_APK)
    size = OUT_APK.stat().st_size
    print(f"BUILT: {OUT_APK} ({size} bytes) sha256={digest}")
    return OUT_APK


if __name__ == "__main__":
    build()
