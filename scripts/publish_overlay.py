#!/usr/bin/env python3
"""
Publish a new versioned overlay + clean APK patch release to hy102/azurlane-cn-restore.
Updates releases/index.json, commits & pushes, and uploads overlay.zip + patch.zip via gh CLI.
"""

import argparse
import datetime
import hashlib
import json
import subprocess
import sys
import zipfile
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
PROJ_ROOT = SCRIPT_DIR.parents[2]
OVERLAY_AB_DIR = PROJ_ROOT / "03_结果文件" / "02_9.8.3新版交付" / "差异文件包" / "AssetBundles"
PUBLIC_REPO = PROJ_ROOT / "03_结果文件" / "03_GitHub开源发布" / "azurlane-cn-restore"
BUILD_APK_SCRIPT = SCRIPT_DIR / "build_apk_983.py"
STAGE_OUT = PROJ_ROOT / "02_过程文件" / "03_9.8.3分析与构建过程" / "release_stage"


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def build_overlay_zip(out_zip: Path) -> tuple[Path, int]:
    out_zip.parent.mkdir(parents=True, exist_ok=True)
    manifest = []
    with zipfile.ZipFile(out_zip, "w", compression=zipfile.ZIP_DEFLATED) as zout:
        for f in sorted(OVERLAY_AB_DIR.rglob("*")):
            if not f.is_file():
                continue
            rel = f.relative_to(OVERLAY_AB_DIR).as_posix()
            # Exclude static dependencies / dependencies_patched (native so patches dynamically on-device)
            if rel in ("dependencies", "dependencies_patched", "dependencies_patched.meta"):
                continue
            zout.write(f, arcname=f"AssetBundles/{rel}")
            manifest.append(rel)
        loc_file = OVERLAY_AB_DIR.parent / "localization.txt"
        if loc_file.exists():
            zout.write(loc_file, arcname="localization.txt")
        zout.writestr("overlay_manifest.txt", "\n".join(manifest) + "\n")
    print(f"Built overlay.zip -> {out_zip} ({out_zip.stat().st_size:,} B, {len(manifest)} AssetBundles + localization.txt)")
    return out_zip, len(manifest)


def run(cmd: list[str], cwd: Path | None = None):
    print("[run]", " ".join(cmd))
    res = subprocess.run(cmd, cwd=str(cwd) if cwd else None)
    if res.returncode != 0:
        raise SystemExit(f"Command failed (rc={res.returncode}): {cmd}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tag", required=True, help="Release tag, e.g. overlay-9.8.3-r1")
    parser.add_argument("--game-version", default="9.8.3")
    parser.add_argument("--notes", required=True, help="Short Chinese changelog notes")
    parser.add_argument("--min-helper", default="2.0.0")
    parser.add_argument("--dry-run", action="store_true", help="Build artifacts and update index.json without pushing")
    args = parser.parse_args()

    stage_dir = STAGE_OUT / args.tag
    stage_dir.mkdir(parents=True, exist_ok=True)

    overlay_zip = stage_dir / "overlay.zip"
    patch_zip = stage_dir / "patch.zip"

    _, ov_count = build_overlay_zip(overlay_zip)
    run([sys.executable, str(BUILD_APK_SCRIPT), "--mode", "clean", "--export-patch", str(patch_zip)])

    ov_sha, ov_sz = sha256_file(overlay_zip), overlay_zip.stat().st_size
    pa_sha, pa_sz = sha256_file(patch_zip), patch_zip.stat().st_size

    index_path = PUBLIC_REPO / "releases" / "index.json"
    index_path.parent.mkdir(parents=True, exist_ok=True)
    if index_path.exists():
        index_data = json.loads(index_path.read_text(encoding="utf-8"))
    else:
        index_data = {"schema": 1, "repo": "hy102/azurlane-cn-restore", "latest": args.tag, "packs": []}

    entry = {
        "tag": args.tag,
        "game_version": args.game_version,
        "date": datetime.date.today().isoformat(),
        "notes": args.notes,
        "min_helper": args.min_helper,
        "overlay_count": ov_count,
        "assets": {
            "overlay.zip": {
                "size": ov_sz,
                "sha256": ov_sha,
                "url": f"https://github.com/hy102/azurlane-cn-restore/releases/download/{args.tag}/overlay.zip",
            },
            "patch.zip": {
                "size": pa_sz,
                "sha256": pa_sha,
                "url": f"https://github.com/hy102/azurlane-cn-restore/releases/download/{args.tag}/patch.zip",
            },
        },
    }

    packs = [p for p in index_data.get("packs", []) if p.get("tag") != args.tag]
    packs.insert(0, entry)
    index_data["latest"] = args.tag
    index_data["packs"] = packs
    index_path.write_text(json.dumps(index_data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"Updated {index_path}")

    if args.dry_run:
        print("Dry-run complete.")
        return

    run(["git", "add", "releases/index.json"], cwd=PUBLIC_REPO)
    run(["git", "commit", "-m", f"release: publish {args.tag} ({args.game_version})"], cwd=PUBLIC_REPO)
    run(["git", "push", "origin", "main"], cwd=PUBLIC_REPO)

    # Create or replace GitHub release
    chk = subprocess.run(["gh", "release", "view", args.tag, "--repo", "hy102/azurlane-cn-restore"], capture_output=True)
    if chk.returncode == 0:
        run(["gh", "release", "upload", args.tag, str(overlay_zip), str(patch_zip), "--clobber", "--repo", "hy102/azurlane-cn-restore"])
    else:
        run([
            "gh", "release", "create", args.tag,
            str(overlay_zip), str(patch_zip),
            "--repo", "hy102/azurlane-cn-restore",
            "--title", f"{args.tag} (CN {args.game_version})",
            "--notes", f"{args.notes}\n\n- `overlay.zip`: {ov_count} 个差异资源文件 (`SHA256: {ov_sha[:16]}...`)\n- `patch.zip`: 功能还原版 APK 补丁载荷 (`SHA256: {pa_sha[:16]}...`)",
        ])
    print(f"Published {args.tag} successfully!")


if __name__ == "__main__":
    main()
