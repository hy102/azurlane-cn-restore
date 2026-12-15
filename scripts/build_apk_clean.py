#!/usr/bin/env python3
"""
AzurLane CN 9.8.3 Feature-Restore Edition (功能还原版) APK Builder.

Assembles:
  - User-supplied official CN 9.8.3 APK
  - Patched AndroidManifest.xml (original signature meta-data)
  - Patched classes3.dex (libazurlane_fix.so loader + PmsHook.killPM trigger)
  - Added classes4_pms_only.dex -> classes4.dex (PmsHook signature bypass ONLY; no mod menu / no cheat libs)
  - Added lib/{arm64-v8a,x86_64,x86}/libazurlane_fix.so (REQ-1~REQ-7)
  - Optional staged AssetBundles (ZIP_STORED)
  - Signs & zipaligns via uber-apk-signer
"""

import argparse
import os
import shutil
import subprocess
import time
import zipfile
from pathlib import Path


def build_clean_apk(
    src_apk: Path,
    manifest_patch: Path,
    dex3: Path,
    dex4_pms_only: Path,
    so_root: Path,
    stage_apk: Path | None,
    signer_jar: Path,
    out_apk: Path,
    work_dir: Path,
) -> Path:
    t0 = time.time()
    work_dir.mkdir(parents=True, exist_ok=True)
    out_apk.parent.mkdir(parents=True, exist_ok=True)

    overrides: dict[str, tuple[Path, int]] = {
        "AndroidManifest.xml": (manifest_patch, zipfile.ZIP_DEFLATED),
        "classes3.dex": (dex3, zipfile.ZIP_DEFLATED),
        "classes4.dex": (dex4_pms_only, zipfile.ZIP_DEFLATED),
    }

    for abi in ("arm64-v8a", "x86_64", "x86"):
        so = so_root / abi / "libazurlane_fix.so"
        if not so.exists():
            raise SystemExit(f"Missing libazurlane_fix.so: {so}")
        overrides[f"lib/{abi}/libazurlane_fix.so"] = (so, zipfile.ZIP_DEFLATED)

    if stage_apk and stage_apk.exists():
        for f in sorted(stage_apk.rglob("*")):
            if f.is_file():
                rel = f.relative_to(stage_apk).as_posix()
                overrides[f"assets/AssetBundles/{rel}"] = (f, zipfile.ZIP_STORED)

    unsigned_apk = work_dir / "azurlane_cn_9.8.3_restore_unsigned.apk"
    written: set[str] = set()
    with zipfile.ZipFile(src_apk, "r") as zin, zipfile.ZipFile(unsigned_apk, "w", allowZip64=True) as zout:
        for item in zin.infolist():
            name = item.filename
            if name.startswith("META-INF/") and (
                name.endswith(".SF") or name.endswith(".RSA") or name.endswith(".DSA")
                or name.endswith(".EC") or name == "META-INF/MANIFEST.MF"
            ):
                continue
            if name in overrides:
                local_p, ctype = overrides[name]
                zout.write(local_p, arcname=name, compress_type=ctype)
                written.add(name)
            else:
                data = zin.read(name)
                zi = zipfile.ZipInfo(filename=name, date_time=item.date_time)
                zi.compress_type = item.compress_type
                zi.external_attr = item.external_attr
                zout.writestr(zi, data, compress_type=item.compress_type)

        for name, (local_p, ctype) in sorted(overrides.items()):
            if name not in written:
                zout.write(local_p, arcname=name, compress_type=ctype)

    print(f"Unsigned APK assembled in {time.time() - t0:.1f}s -> {unsigned_apk}")

    sign_out = work_dir / "signed_tmp"
    if sign_out.exists():
        shutil.rmtree(sign_out)
    sign_out.mkdir(parents=True, exist_ok=True)

    res = subprocess.run(
        ["java", "-jar", str(signer_jar), "--apks", str(unsigned_apk), "--out", str(sign_out)],
        capture_output=True, text=True, encoding="utf-8", errors="replace",
    )
    print(res.stdout)
    if res.returncode != 0:
        print(res.stderr)
        raise SystemExit(f"uber-apk-signer failed (rc={res.returncode})")

    signed = list(sign_out.glob("*-aligned-debugSigned.apk")) or list(sign_out.glob("*.apk"))
    if not signed:
        raise SystemExit("No signed APK produced!")

    if out_apk.exists():
        out_apk.unlink()
    shutil.move(str(signed[0]), str(out_apk))
    unsigned_apk.unlink(missing_ok=True)
    print(f"Signed APK ready -> {out_apk} ({out_apk.stat().st_size:,} B)")
    return out_apk


def main():
    p = argparse.ArgumentParser(description="Build AzurLane CN 9.8.3 Feature-Restore Edition APK")
    p.add_argument("--src-apk", type=Path, required=True, help="Official CN 9.8.3 APK")
    p.add_argument("--manifest", type=Path, required=True, help="Patched binary AndroidManifest.xml")
    p.add_argument("--dex3", type=Path, required=True, help="Patched classes3.dex")
    p.add_argument("--dex4", type=Path, required=True, help="PmsHook-only classes4_pms_only.dex")
    p.add_argument("--so-root", type=Path, required=True, help="Directory containing {arm64-v8a,x86_64,x86}/libazurlane_fix.so")
    p.add_argument("--stage-apk", type=Path, default=None, help="Optional staged AssetBundles directory")
    p.add_argument("--signer-jar", type=Path, required=True, help="Path to uber-apk-signer.jar")
    p.add_argument("--out-apk", type=Path, required=True, help="Output signed APK path")
    p.add_argument("--work-dir", type=Path, default=Path("./work_build"), help="Temporary build directory")
    args = p.parse_args()

    build_clean_apk(
        src_apk=args.src_apk,
        manifest_patch=args.manifest,
        dex3=args.dex3,
        dex4_pms_only=args.dex4,
        so_root=args.so_root,
        stage_apk=args.stage_apk,
        signer_jar=args.signer_jar,
        out_apk=args.out_apk,
        work_dir=args.work_dir,
    )


if __name__ == "__main__":
    main()
