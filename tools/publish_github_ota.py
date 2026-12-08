"""Publish CarrotHUD 3D APK to GitHub Releases & update ota/latest.json for 24/7 in-app OTA."""

from __future__ import annotations

import argparse
import json
import pathlib
import subprocess
import sys
import urllib.error
import urllib.request

OWNER = "aabc88"
REPO = "carrot-hud-3d"
ROOT = pathlib.Path(__file__).resolve().parent.parent


def get_github_token() -> str:
    p = subprocess.run(
        ["git", "credential", "fill"],
        input="protocol=https\nhost=github.com\n\n",
        text=True,
        capture_output=True,
        check=True,
    )
    kv = dict(line.split("=", 1) for line in p.stdout.splitlines() if "=" in line)
    tok = kv.get("password", "").strip()
    if not tok:
        raise RuntimeError("No GitHub token available from Git Credential Manager.")
    return tok


def gh_api(
    token: str,
    method: str,
    url: str,
    data: bytes | None = None,
    content_type: str = "application/json",
) -> tuple[int, dict]:
    req = urllib.request.Request(
        url,
        data=data,
        method=method,
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": "application/vnd.github+json",
            "User-Agent": "CarrotHUD-3D-Publisher",
            "Content-Type": content_type,
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=180) as resp:
            raw = resp.read().decode("utf-8", errors="ignore")
            return resp.status, (json.loads(raw) if raw.strip() else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="ignore")
        try:
            body = json.loads(raw) if raw.strip() else {}
        except Exception:
            body = {"raw": raw}
        return e.code, body


def ensure_repo(token: str) -> None:
    code, _ = gh_api(token, "GET", f"https://api.github.com/repos/{OWNER}/{REPO}")
    if code == 200:
        return
    payload = json.dumps(
        {
            "name": REPO,
            "description": "CarrotHUD 3D - Native Android 60fps 3D Bird's-Eye View HUD & OTA Releases for CarrotPilot (k8)",
            "private": False,
            "has_issues": True,
            "has_projects": False,
            "has_wiki": False,
        }
    ).encode("utf-8")
    code, body = gh_api(token, "POST", "https://api.github.com/user/repos", data=payload)
    if code not in (200, 201):
        raise RuntimeError(f"Failed to create GitHub repo ({code}): {body}")
    print(f"Created GitHub repository: https://github.com/{OWNER}/{REPO}")


def ensure_release(token: str, tag: str, version_name: str, notes: str) -> dict:
    code, rel = gh_api(token, "GET", f"https://api.github.com/repos/{OWNER}/{REPO}/releases/tags/{tag}")
    if code == 200:
        # Update release notes
        patch = json.dumps({"name": f"CarrotHUD 3D {tag}", "body": notes, "prerelease": False}).encode("utf-8")
        _, rel = gh_api(token, "PATCH", f"https://api.github.com/repos/{OWNER}/{REPO}/releases/{rel['id']}", data=patch)
        return rel
    payload = json.dumps(
        {
            "tag_name": tag,
            "target_commitish": "main",
            "name": f"CarrotHUD 3D {tag}",
            "body": notes,
            "draft": False,
            "prerelease": False,
        }
    ).encode("utf-8")
    code, rel = gh_api(token, "POST", f"https://api.github.com/repos/{OWNER}/{REPO}/releases", data=payload)
    if code not in (200, 201):
        raise RuntimeError(f"Failed to create release {tag} ({code}): {rel}")
    return rel


def upload_asset(token: str, release: dict, apk_path: pathlib.Path, asset_name: str) -> str:
    # Remove any existing asset with the same name so re-runs are idempotent
    for existing in release.get("assets", []):
        if existing.get("name") == asset_name:
            gh_api(token, "DELETE", f"https://api.github.com/repos/{OWNER}/{REPO}/releases/assets/{existing['id']}")

    upload_base = release["upload_url"].split("{", 1)[0]
    url = f"{upload_base}?name={asset_name}"
    apk_bytes = apk_path.read_bytes()
    code, body = gh_api(token, "POST", url, data=apk_bytes, content_type="application/vnd.android.package-archive")
    if code not in (200, 201):
        raise RuntimeError(f"Failed to upload {asset_name} ({code}): {body}")
    return body["browser_download_url"]


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--apk", required=True)
    parser.add_argument("--notes", required=True)
    args = parser.parse_args()

    apk_path = pathlib.Path(args.apk).resolve()
    if not apk_path.exists():
        raise FileNotFoundError(apk_path)

    tag = f"v{args.version_name}"
    versioned_name = f"CarrotHUD_3D_{tag}.apk"
    latest_name = "CarrotHUD_3D.apk"

    manifest_path = ROOT / "ota" / "latest.json"
    manifest_path.parent.mkdir(parents=True, exist_ok=True)
    manifest = {
        "versionCode": args.version_code,
        "versionName": args.version_name,
        "apkUrl": f"https://github.com/{OWNER}/{REPO}/releases/download/{tag}/{versioned_name}",
        "permanentApkUrl": f"https://github.com/{OWNER}/{REPO}/releases/latest/download/{latest_name}",
        "notes": args.notes,
    }
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    token = get_github_token()
    ensure_repo(token)

    # Initialize & push git main branch cleanly
    if not (ROOT / ".git").exists():
        subprocess.run(["git", "init", "-b", "main"], cwd=ROOT, check=True)
    remotes = subprocess.run(["git", "remote"], cwd=ROOT, text=True, capture_output=True, check=True).stdout.split()
    remote_url = f"https://github.com/{OWNER}/{REPO}.git"
    if "origin" not in remotes:
        subprocess.run(["git", "remote", "add", "origin", remote_url], cwd=ROOT, check=True)
    else:
        subprocess.run(["git", "remote", "set-url", "origin", remote_url], cwd=ROOT, check=True)

    subprocess.run(["git", "add", "-A"], cwd=ROOT, check=True)
    diff = subprocess.run(["git", "diff", "--cached", "--quiet"], cwd=ROOT)
    if diff.returncode != 0:
        subprocess.run(["git", "commit", "-m", f"Release {tag}: {args.notes}"], cwd=ROOT, check=True)
    subprocess.run(["git", "push", "-u", "origin", "main"], cwd=ROOT, check=True)

    release = ensure_release(token, tag, args.version_name, args.notes)
    url_versioned = upload_asset(token, release, apk_path, versioned_name)
    url_permanent = upload_asset(token, release, apk_path, latest_name)

    print("PUBLISHED_SUCCESS")
    print("MANIFEST_URL:", f"https://raw.githubusercontent.com/{OWNER}/{REPO}/main/ota/latest.json")
    print("VERSIONED_APK_URL:", url_versioned)
    print("PERMANENT_APK_URL:", f"https://github.com/{OWNER}/{REPO}/releases/latest/download/{latest_name}")
    print("PERMANENT_ASSET_URL:", url_permanent)


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print("PUBLISH_ERROR:", exc, file=sys.stderr)
        sys.exit(1)
