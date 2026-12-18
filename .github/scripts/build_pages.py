#!/usr/bin/env python3
"""Generate static GitHub Pages files (APKs, icons, index.json, index.min.json, repo.json) for DropSauce / Mihon."""

from __future__ import annotations

import html
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

CONTENT_WARNING_MAP = {
    1: "SAFE",
    2: "MIXED",
    3: "NSFW",
}


def find_apksigner() -> str | None:
    android_home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if android_home:
        build_tools = Path(android_home) / "build-tools"
        if build_tools.is_dir():
            candidates = sorted(build_tools.glob("*/apksigner"), reverse=True)
            if candidates:
                return str(candidates[0])
    return shutil.which("apksigner")


def extract_sha256_fingerprint(apk_path: Path) -> str:
    apksigner = find_apksigner()
    if apksigner:
        proc = subprocess.run(
            [apksigner, "verify", "--print-certs", str(apk_path)],
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode == 0:
            match = re.search(r"SHA-256 digest:\s*([0-9a-fA-F]+)", proc.stdout)
            if match:
                return match.group(1).lower()

    keytool = shutil.which("keytool")
    if keytool:
        proc = subprocess.run(
            [keytool, "-printcert", "-jarfile", str(apk_path)],
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode == 0:
            match = re.search(r"SHA256:\s*([0-9A-Fa-f:]+)", proc.stdout)
            if match:
                return match.group(1).replace(":", "").lower()

    return ""


def main() -> int:
    if len(sys.argv) != 4:
        print("Usage: build_pages.py <repo_root> <site_dir> <base_pages_url>", file=sys.stderr)
        return 1

    repo_root = Path(sys.argv[1]).resolve()
    site_dir = Path(sys.argv[2]).resolve()
    base_url = sys.argv[3].rstrip("/")
    repo_slug = os.environ.get("GITHUB_REPOSITORY", "K0travan/TentacleMonster")
    repo_name = repo_slug.split("/")[-1]
    repo_url = f"https://github.com/{repo_slug}"

    apk_out_dir = site_dir / "apk"
    icon_out_dir = site_dir / "icon"
    apk_out_dir.mkdir(parents=True, exist_ok=True)
    icon_out_dir.mkdir(parents=True, exist_ok=True)

    store_extensions = []
    legacy_entries = []
    fingerprints: list[str] = []

    for info_file in sorted(repo_root.glob("src/*/*/build/keiyoushi-source-info.json")):
        info = json.loads(info_file.read_text(encoding="utf-8"))
        module_dir = info_file.parent.parent
        apk_candidates = sorted((info_file.parent / "outputs" / "apk" / "release").glob("*.apk"))
        if not apk_candidates:
            raise FileNotFoundError(f"No release APK found for {info['packageName']} in {info_file.parent}")
        apk_src = apk_candidates[0]
        apk_dst = apk_out_dir / apk_src.name
        shutil.copy2(apk_src, apk_dst)

        fp = extract_sha256_fingerprint(apk_dst)
        if fp:
            fingerprints.append(fp)

        pkg_name = info["packageName"]
        icon_src = module_dir / "res" / "mipmap-xxxhdpi" / "ic_launcher.png"
        if not icon_src.is_file():
            icon_src = repo_root / "core" / "src" / "main" / "res" / "mipmap-xxxhdpi" / "ic_launcher.png"
        icon_url = ""
        if icon_src.is_file():
            shutil.copy2(icon_src, icon_out_dir / f"{pkg_name}.png")
            icon_url = f"{base_url}/icon/{pkg_name}.png"

        apk_url = f"{base_url}/apk/{apk_src.name}"
        cw_int = int(info.get("contentWarning", 1))
        cw_str = CONTENT_WARNING_MAP.get(cw_int, "SAFE")
        sources = info.get("sources", [])
        langs = sorted({s["lang"] for s in sources if s.get("lang")})
        primary_lang = langs[0] if len(langs) == 1 else "all"

        store_extensions.append(
            {
                "name": info["name"],
                "packageName": pkg_name,
                "resources": {
                    "apkUrl": apk_url,
                    "iconUrl": icon_url,
                },
                "extensionLib": str(info["extensionLib"]),
                "versionCode": int(info["versionCode"]),
                "versionName": info["versionName"],
                "contentWarning": cw_str,
                "sources": [
                    {
                        "id": int(s["id"]),
                        "name": s["name"],
                        "language": s["lang"],
                        "homeUrl": s["baseUrl"],
                        "mirrorUrls": s.get("mirrorUrls", []),
                    }
                    for s in sources
                ],
            }
        )

        legacy_entries.append(
            {
                "name": f"Tachiyomi: {info['name']}",
                "pkg": pkg_name,
                "apk": apk_src.name,
                "lang": primary_lang,
                "code": int(info["versionCode"]),
                "version": info["versionName"],
                "nsfw": 0 if cw_int == 1 else 1,
                "sources": [
                    {
                        "id": str(s["id"]),
                        "name": s["name"],
                        "lang": s["lang"],
                        "baseUrl": s["baseUrl"],
                    }
                    for s in sources
                ],
            }
        )

    if not store_extensions:
        raise RuntimeError("No built extensions found (missing keiyoushi-source-info.json).")

    signing_key = fingerprints[0] if fingerprints else ""

    index_json = {
        "name": repo_name,
        "badgeLabel": "TM",
        "signingKey": signing_key,
        "contact": {
            "website": repo_url,
        },
        "extensionList": {
            "extensions": store_extensions,
        },
    }

    repo_json = {
        "meta": {
            "name": repo_name,
            "shortName": "TM",
            "website": repo_url,
            "signingKeyFingerprint": signing_key,
        }
    }

    (site_dir / "index.json").write_text(json.dumps(index_json, indent=2) + "\n", encoding="utf-8")
    (site_dir / "index.min.json").write_text(json.dumps(legacy_entries, separators=(",", ":")) + "\n", encoding="utf-8")
    (site_dir / "repo.json").write_text(json.dumps(repo_json, indent=2) + "\n", encoding="utf-8")

    links_html = "\n".join(
        f'      <li><a href="apk/{html.escape(entry["apk"])}">{html.escape(entry["name"])} ({html.escape(entry["version"])})</a></li>'
        for entry in legacy_entries
    )
    index_url_escaped = html.escape(f"{base_url}/index.min.json")
    store_url_escaped = html.escape(f"{base_url}/index.json")

    (site_dir / "index.html").write_text(
        f"""<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <title>{html.escape(repo_name)}</title>
  <style>
    body {{ font-family: system-ui, sans-serif; max-width: 720px; margin: 2rem auto; padding: 0 1rem; line-height: 1.5; }}
    code {{ background: #f2f2f2; padding: 0.2rem 0.4rem; border-radius: 4px; word-break: break-all; }}
  </style>
</head>
<body>
  <h1>{html.escape(repo_name)}</h1>
  <p>Add either URL below in <strong>DropSauce → Settings → Extensions → Add Repository</strong>:</p>
  <ul>
    <li>Store Index (recommended): <code>{store_url_escaped}</code></li>
    <li>Legacy Index: <code>{index_url_escaped}</code></li>
  </ul>
  <p>Signing SHA-256: <code>{html.escape(signing_key or "unknown")}</code></p>
  <h2>Available APKs</h2>
  <ul>
{links_html}
  </ul>
</body>
</html>
""",
        encoding="utf-8",
    )

    print(f"Generated repository site in {site_dir} with {len(store_extensions)} extension(s).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
