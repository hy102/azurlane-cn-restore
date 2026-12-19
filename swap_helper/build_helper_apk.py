#!/usr/bin/env python3
"""
Build script for 碧蓝航线_免重下换包助手.apk v2.0.0 (com.al.swaphelper)
- Uses permanent tools under 02_工具/07_APK逆向与Unity打包/android_helper_sdk/
- Embeds the 14 active overlay files from 03_结果文件/02_9.8.3新版交付/差异文件包/AssetBundles/
  (omitting redundant dependencies_patched since native libazurlane_fix.so patches dynamically)
- Embeds signing/debug_cert.p12 (same debug cert as uber-apk-signer)
- Compiles with Shizuku 13.1.5 + apksig.jar + smali_deps.jar (ZERO JMBQ payloads bundled!)
"""

import os
import shutil
import subprocess
import tempfile
import zipfile
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
PROJ_ROOT = SCRIPT_DIR.parents[2]
WORK_ROOT = PROJ_ROOT.parents[1]
TOOLS_ROOT = WORK_ROOT / "02_工具" / "07_APK逆向与Unity打包"
SDK_ROOT = Path(os.environ.get("AL_HELPER_SDK", str(TOOLS_ROOT / "android_helper_sdk")))

OVERLAY_SRC = PROJ_ROOT / "03_结果文件" / "02_9.8.3新版交付" / "差异文件包" / "AssetBundles"
OUT_APK = PROJ_ROOT / "03_结果文件" / "02_9.8.3新版交付" / "碧蓝航线_免重下换包助手.apk"
SIGNER_BAT = TOOLS_ROOT / "signer" / "uber-apk-signer.bat"

ANDROID_TOOLS = SDK_ROOT / "android_tools"
AAPT2 = ANDROID_TOOLS / "aapt2.exe"
ANDROID_JAR = ANDROID_TOOLS / "android.jar"
R8_JAR = ANDROID_TOOLS / "r8.jar"
SHIZUKU_DIR = SDK_ROOT / "shizuku_libs"
EXTRA_LIBS_DIR = SDK_ROOT / "libs"
DEBUG_PK8 = SDK_ROOT / "signing" / "debug_key.pk8"
DEBUG_DER = SDK_ROOT / "signing" / "debug_cert.der"

# Pure-ASCII build dir for aapt2/uber-apk-signer compatibility on Windows
BUILD_DIR = Path(tempfile.gettempdir()) / "al_swap_helper_v2_build"


def run(cmd, env=None):
    print(">>", " ".join(str(c) for c in cmd))
    res = subprocess.run(cmd, env=env, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if res.stdout:
        print(res.stdout.strip())
    if res.stderr:
        print(res.stderr.strip())
    if res.returncode != 0:
        raise SystemExit(f"Command failed with exit code {res.returncode}")


def main():
    for req in (AAPT2, ANDROID_JAR, R8_JAR, DEBUG_PK8, DEBUG_DER, EXTRA_LIBS_DIR / "apksig.jar", EXTRA_LIBS_DIR / "smali_deps.jar"):
        if not req.exists():
            raise SystemExit(f"Missing build dependency: {req}")

    if BUILD_DIR.exists():
        shutil.rmtree(BUILD_DIR)
    BUILD_DIR.mkdir(parents=True, exist_ok=True)

    # 1. Stage assets/overlay (14 active files, no static dependencies_patched) + signing/debug_cert.p12
    assets_dir = BUILD_DIR / "assets"
    overlay_dst = assets_dir / "overlay"
    overlay_dst.mkdir(parents=True, exist_ok=True)

    manifest_lines = []
    for f in sorted(OVERLAY_SRC.rglob("*")):
        if not f.is_file():
            continue
        rel = f.relative_to(OVERLAY_SRC).as_posix()
        if rel in ("dependencies", "dependencies_patched", "dependencies_patched.meta"):
            continue
        dp = overlay_dst / rel
        dp.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(f, dp)
        manifest_lines.append(rel)

    (assets_dir / "overlay_manifest.txt").write_text("\n".join(manifest_lines) + "\n", encoding="utf-8")
    loc_src = OVERLAY_SRC.parent / "localization.txt"
    if loc_src.exists():
        shutil.copy2(loc_src, assets_dir / "localization.txt")
    signing_dst = assets_dir / "signing"
    signing_dst.mkdir(parents=True, exist_ok=True)
    shutil.copy2(DEBUG_PK8, signing_dst / "debug_key.pk8")
    shutil.copy2(DEBUG_DER, signing_dst / "debug_cert.der")
    print(f"Staged {len(manifest_lines)} built-in overlay files + localization.txt + debug_key.pk8/debug_cert.der.")

    # 2. Copy AndroidManifest.xml and Java sources to pure-ASCII dir
    manifest_ascii = BUILD_DIR / "AndroidManifest.xml"
    shutil.copy2(SCRIPT_DIR / "AndroidManifest.xml", manifest_ascii)
    src_ascii = BUILD_DIR / "src"
    shutil.copytree(SCRIPT_DIR / "src", src_ascii)

    # 3. Link manifest + assets with aapt2 (stage aapt2.exe & android.jar to pure-ASCII path for Windows compatibility)
    ascii_tools = BUILD_DIR / "tools"
    ascii_tools.mkdir(parents=True, exist_ok=True)
    aapt2_ascii = ascii_tools / "aapt2.exe"
    android_jar_ascii = ascii_tools / "android.jar"
    shutil.copy2(AAPT2, aapt2_ascii)
    shutil.copy2(ANDROID_JAR, android_jar_ascii)

    base_apk = BUILD_DIR / "helper_unsigned.apk"
    run([
        str(aapt2_ascii), "link",
        "--manifest", str(manifest_ascii),
        "-I", str(android_jar_ascii),
        "-A", str(assets_dir),
        "-o", str(base_apk),
    ])

    # 4. Compile Java sources -> .class
    shizuku_jars = sorted(str(p) for p in SHIZUKU_DIR.glob("*.jar"))
    extra_jars = [str(EXTRA_LIBS_DIR / "apksig.jar"), str(EXTRA_LIBS_DIR / "smali_deps.jar")]
    cp_javac = os.pathsep.join([str(ANDROID_JAR), *shizuku_jars, *extra_jars])

    classes_dir = BUILD_DIR / "classes"
    classes_dir.mkdir(parents=True, exist_ok=True)
    java_files = [str(p) for p in sorted(src_ascii.rglob("*.java"))]
    run([
        "javac", "--release", "11",
        "-encoding", "UTF-8",
        "-Xlint:unchecked",
        "-cp", cp_javac,
        "-d", str(classes_dir),
        *java_files,
    ])

    # 5. Convert .class + JARs -> classes.dex (multi-dex safe) via D8
    dex_dir = BUILD_DIR / "dex"
    dex_dir.mkdir(parents=True, exist_ok=True)
    class_files = [str(p) for p in classes_dir.rglob("*.class")]
    d8_jars = [p for p in shizuku_jars if not p.endswith("annotation.jar")] + extra_jars
    run([
        "java", "-cp", str(R8_JAR), "com.android.tools.r8.D8",
        "--min-api", "26",
        "--lib", str(ANDROID_JAR),
        "--output", str(dex_dir),
        *class_files,
        *d8_jars,
    ])

    # 6. Inject all classes*.dex into helper_unsigned.apk
    dex_files = sorted(dex_dir.glob("classes*.dex"))
    if not dex_files:
        raise SystemExit("D8 did not produce any classes*.dex!")
    with zipfile.ZipFile(base_apk, "a", compression=zipfile.ZIP_DEFLATED) as zf:
        for df in dex_files:
            zf.write(df, arcname=df.name)
            print(f"Added {df.name} ({df.stat().st_size:,} B)")
    print(f"Unsigned helper APK size: {base_apk.stat().st_size:,} B")

    # 7. Sign & zipalign via uber-apk-signer
    signed_dir = BUILD_DIR / "signed"
    signed_dir.mkdir(parents=True, exist_ok=True)
    env = os.environ.copy()
    tmp_dir = BUILD_DIR / "tmp"
    tmp_dir.mkdir(parents=True, exist_ok=True)
    env["TEMP"] = str(tmp_dir)
    env["TMP"] = str(tmp_dir)
    env["JAVA_TOOL_OPTIONS"] = f"-Djava.io.tmpdir={tmp_dir}"

    run([
        "cmd.exe", "/c", str(SIGNER_BAT),
        "--apks", str(base_apk),
        "--out", str(signed_dir),
    ], env=env)

    signed_apks = list(signed_dir.glob("*.apk"))
    if not signed_apks:
        raise SystemExit("uber-apk-signer produced no APK!")

    OUT_APK.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(signed_apks[0], OUT_APK)
    print(f"SUCCESS! Signed helper APK -> {OUT_APK} ({OUT_APK.stat().st_size:,} B)")


if __name__ == "__main__":
    main()
