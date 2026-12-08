#!/usr/bin/env python3
"""Lightweight local Wi-Fi OTA update server for CarrotHUD 3D Android app.

Serves:
  GET /latest.json          -> {"versionCode": ..., "versionName": "...", "apkUrl": "...", "notes": "..."}
  GET /carrothud-latest.apk -> latest built app-debug.apk (or release APK)

Usage:
  py -3.11 tools/serve_ota_update.py --port 8090
Then tap [업데이트 확인] inside CarrotHUD 3D Settings!
"""
from __future__ import annotations

import argparse
import http.server
import json
import pathlib
import re
import socket

ROOT = pathlib.Path(__file__).resolve().parent.parent
GRADLE_FILE = ROOT / "android-app" / "app" / "build.gradle.kts"
DEFAULT_APK = ROOT / "android-app" / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"


def read_gradle_version() -> tuple[int, str]:
    text = GRADLE_FILE.read_text("utf-8")
    code_m = re.search(r"versionCode\s*=\s*(\d+)", text)
    name_m = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    return (int(code_m.group(1)) if code_m else 1, name_m.group(1) if name_m else "1.0.0")


def detect_lan_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def main() -> None:
    parser = argparse.ArgumentParser(description="CarrotHUD 3D local Wi-Fi OTA server")
    parser.add_argument("--port", type=int, default=8090)
    parser.add_argument("--apk", type=pathlib.Path, default=DEFAULT_APK)
    parser.add_argument("--notes", type=str, default="최신 빌드 업데이트")
    args = parser.parse_args()

    apk_path: pathlib.Path = args.apk.resolve()
    if not apk_path.exists():
        raise SystemExit(f"APK not found: {apk_path}")

    lan_ip = detect_lan_ip()

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self) -> None:
            path = self.path.split("?", 1)[0]
            if path in ("/", "/latest.json"):
                v_code, v_name = read_gradle_version()
                host = self.headers.get("Host") or f"{lan_ip}:{args.port}"
                payload = json.dumps({
                    "versionCode": v_code,
                    "versionName": v_name,
                    "apkUrl": f"http://{host}/carrothud-latest.apk",
                    "notes": args.notes,
                }, ensure_ascii=False).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
            elif path in ("/carrothud-latest.apk", "/app-debug.apk"):
                data = apk_path.read_bytes()
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.android.package-archive")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            else:
                self.send_error(404, "Not found")

    v_code, v_name = read_gradle_version()
    print(f"CarrotHUD 3D OTA Server listening on http://{lan_ip}:{args.port}/latest.json")
    print(f"Serving APK: {apk_path} (v{v_name}, versionCode={v_code})")
    http.server.ThreadingHTTPServer(("0.0.0.0", args.port), Handler).serve_forever()


if __name__ == "__main__":
    main()
