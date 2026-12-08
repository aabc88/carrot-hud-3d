#!/usr/bin/env python3
"""Local CarrotPilot k8 Port-7000 (/ws/compact_state) Binary Replay Server.

Pre-encodes a real CarrotPilot k8 rlog segment using k8's ACTUAL compact_state.py
(CVS1/CVB1 little-endian binary protocol) and streams it at 20Hz on ws://0.0.0.0:7000/ws/compact_state
so the Android app's real port-7000 CompactStateDecoder can be tested live at home while Comma is offroad!
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import hashlib
import json
import pathlib
import struct
import sys
import time
from typing import Any, List, Set

import capnp
import zstandard as zstd

K8_ROOT = pathlib.Path(r"C:\Users\HONGE\Documents\Codex\2026-11-18\https-github-com-aabc88-openpilot-tree\work\k8-base")
sys.path.insert(0, str(K8_ROOT))
from openpilot.selfdrive.carrot.realtime.compact_state import (
    encode_carrot_state_batch,
    encode_carrot_state_frame,
)

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
SERVICES = ("carState", "selfdriveState", "carControl", "lateralPlan", "modelV2", "radarState", "liveTracks", "carrotMan")


def _encode_ws_frame(opcode: int, payload: bytes) -> bytes:
  hdr = bytearray([0x80 | (opcode & 0x0F)])
  n = len(payload)
  if n < 126:
    hdr.append(n)
  elif n < 65536:
    hdr.append(126)
    hdr.extend(struct.pack("!H", n))
  else:
    hdr.append(127)
    hdr.extend(struct.pack("!Q", n))
  return bytes(hdr) + payload


async def _read_ws_frame(reader: asyncio.StreamReader):
  try:
    h = await reader.readexactly(2)
  except (asyncio.IncompleteReadError, ConnectionError):
    return None
  op = h[0] & 0x0F
  masked = bool(h[1] & 0x80)
  n = h[1] & 0x7F
  if n == 126:
    n = struct.unpack("!H", await reader.readexactly(2))[0]
  elif n == 127:
    n = struct.unpack("!Q", await reader.readexactly(8))[0]
  mask = await reader.readexactly(4) if masked else b""
  data = bytearray(await reader.readexactly(n))
  if masked:
    for i in range(n):
      data[i] ^= mask[i & 3]
  return op, bytes(data)


def build_cvb1_timeline(rlog_path: pathlib.Path, schema_dir: pathlib.Path) -> List[bytes]:
  t0 = time.monotonic()
  log_capnp = capnp.load(str(schema_dir / "cereal" / "log.capnp"), imports=[str(schema_dir)])
  if rlog_path.suffix == ".zst":
    with open(rlog_path, "rb") as f:
      raw = zstd.ZstdDecompressor().stream_reader(f).read()
  else:
    raw = rlog_path.read_bytes()

  latest: dict[str, Any] = {}
  batches: List[bytes] = []
  seq = 0
  for ev in log_capnp.Event.read_multiple_bytes(raw):
    w = ev.which()
    if w in SERVICES:
      latest[w] = getattr(ev, w)
      if w == "modelV2" and "carState" in latest:
        seq += 1
        sub_frames = []
        for svc in SERVICES:
          if svc in latest:
            sub_frames.append(encode_carrot_state_frame(svc, latest[svc], seq))
        batches.append(encode_carrot_state_batch(sub_frames))

  dt = time.monotonic() - t0
  avg_b = sum(len(b) for b in batches) // max(1, len(batches))
  print(f"[Replay7000] Pre-encoded {len(batches)} real K8 CVB1 batches in {dt:.1f}s (avg {avg_b} B/frame)", flush=True)
  return batches


class CompactReplayServer:
  def __init__(
      self,
      batches: List[bytes],
      host: str = "0.0.0.0",
      port: int = 7000,
      hz: float = 20.0,
      live_navi_host: str = "100.96.185.76",
      live_navi_port: int = 7000,
  ) -> None:
    self.batches = batches
    self.host = host
    self.port = port
    self.hz = hz
    self.live_navi_host = live_navi_host
    self.live_navi_port = live_navi_port
    self.latest_live_navi_pkt: bytes | None = None
    self._clients: Set[tuple[asyncio.StreamWriter, float]] = set()

  async def _relay_live_carrot_navi(self) -> None:
    """Subscribe to real Comma 4 port 7000 carrotNavi (live Naver Navi!) and relay into local replay."""
    while True:
      try:
        reader, writer = await asyncio.wait_for(
            asyncio.open_connection(self.live_navi_host, self.live_navi_port), timeout=4.0
        )
        key = base64.b64encode(hashlib.sha1(str(time.time()).encode()).digest()[:16]).decode("ascii")
        req = (
            "GET /ws/compact_state?services=carrotNavi HTTP/1.1\r\n"
            f"Host: {self.live_navi_host}:{self.live_navi_port}\r\n"
            "Upgrade: websocket\r\nConnection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n"
        ).encode("ascii")
        writer.write(req)
        await writer.drain()
        await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=4.0)
        print(f"[Replay7000] Live carrotNavi relay connected to {self.live_navi_host}:{self.live_navi_port}", flush=True)
        while True:
          fr = await _read_ws_frame(reader)
          if fr is None:
            break
          op, pl = fr
          if op == 0x2 and len(pl) >= 8:
            self.latest_live_navi_pkt = pl
            # Immediately push live Naver Navi update to all connected phones!
            for c_writer, _ in list(self._clients):
              try:
                c_writer.write(_encode_ws_frame(0x2, pl))
                await c_writer.drain()
              except Exception:
                pass
          elif op == 0x9:
            writer.write(_encode_ws_frame(0xA, pl))
            await writer.drain()
          elif op == 0x8:
            break
      except Exception as e:
        print(f"[Replay7000] Live carrotNavi relay retry in 3s ({e})", flush=True)
      await asyncio.sleep(3.0)

  async def _handle(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
    peer = writer.get_extra_info("peername")
    try:
      raw_req = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=5.0)
    except Exception:
      writer.close()
      return
    lines = raw_req.decode("utf-8", errors="ignore").split("\r\n")
    headers = {}
    for line in lines[1:]:
      if ":" in line:
        k, v = line.split(":", 1)
        headers[k.strip().lower()] = v.strip()

    ws_key = headers.get("sec-websocket-key")
    if headers.get("upgrade", "").lower() != "websocket" or not ws_key:
      body = json.dumps({"ok": True, "mode": "k8-port7000-replay", "frames": len(self.batches)}).encode("utf-8")
      writer.write(
          b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
          + f"Content-Length: {len(body)}\r\nConnection: close\r\n\r\n".encode("ascii")
          + body
      )
      await writer.drain()
      writer.close()
      return

    accept = base64.b64encode(hashlib.sha1((ws_key + WS_GUID).encode("ascii")).digest()).decode("ascii")
    writer.write(
        (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Upgrade: websocket\r\nConnection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
        ).encode("ascii")
    )
    hello = json.dumps({"mode": "carrot-state-v1", "services": list(SERVICES)}, separators=(",", ":")).encode("utf-8")
    writer.write(_encode_ws_frame(0x1, hello))
    await writer.drain()

    entry = (writer, time.monotonic())
    self._clients.add(entry)
    print(f"[Replay7000] Phone connected: {peer} (total={len(self._clients)})", flush=True)
    if self.latest_live_navi_pkt:
      try:
        writer.write(_encode_ws_frame(0x2, self.latest_live_navi_pkt))
        await writer.drain()
      except Exception:
        pass
    try:
      while True:
        fr = await _read_ws_frame(reader)
        if fr is None:
          break
        op, pl = fr
        if op == 0x8:
          writer.write(_encode_ws_frame(0x8, b""))
          await writer.drain()
          break
        if op == 0x9:  # ping -> pong
          writer.write(_encode_ws_frame(0xA, pl))
          await writer.drain()
    except Exception:
      pass
    finally:
      self._clients.discard(entry)
      try:
        writer.close()
      except Exception:
        pass
      print(f"[Replay7000] Phone disconnected: {peer} (total={len(self._clients)})", flush=True)

  async def _loop(self) -> None:
    interval = 1.0 / max(1.0, self.hz)
    next_tick = time.monotonic()
    while True:
      now = time.monotonic()
      if now < next_tick:
        await asyncio.sleep(next_tick - now)
      t0 = time.monotonic()
      next_tick = max(t0, next_tick + interval)
      dead = []
      for entry in list(self._clients):
        writer, start_t = entry
        idx = int((t0 - start_t) * self.hz) % len(self.batches)
        try:
          writer.write(_encode_ws_frame(0x2, self.batches[idx]))
          await writer.drain()
        except Exception:
          dead.append(entry)
      for entry in dead:
        self._clients.discard(entry)

  async def run(self) -> None:
    srv = await asyncio.start_server(self._handle, self.host, self.port)
    print(f"[Replay7000] Listening on ws://{self.host}:{self.port}/ws/compact_state @ {self.hz:.0f}Hz (+ live Naver carrotNavi relay!)", flush=True)
    task = asyncio.create_task(self._loop())
    relay_task = asyncio.create_task(self._relay_live_carrot_navi())
    try:
      await asyncio.Future()
    finally:
      task.cancel()
      relay_task.cancel()
      srv.close()
      await srv.wait_closed()


def main() -> None:
  ap = argparse.ArgumentParser()
  ap.add_argument("--rlog", default=r"C:\Users\HONGE\.gemini\antigravity\brain\33d61399-0f79-42db-8058-ee7188692d9a\scratch\0000053a--aaecae762c--5.rlog.zst")
  ap.add_argument("--schema", default=r"C:\Users\HONGE\.gemini\antigravity\brain\039834c1-c1a8-46b8-9cda-d2694165453a\scratch\schema_1684")
  ap.add_argument("--host", default="0.0.0.0")
  ap.add_argument("--port", type=int, default=7000)
  ap.add_argument("--hz", type=float, default=20.0)
  args = ap.parse_args()
  batches = build_cvb1_timeline(pathlib.Path(args.rlog), pathlib.Path(args.schema))
  asyncio.run(CompactReplayServer(batches, args.host, args.port, args.hz).run())


if __name__ == "__main__":
  main()
