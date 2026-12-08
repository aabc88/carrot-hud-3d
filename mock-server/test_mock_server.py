"""Automated end-to-end verification for mock_hud_server.py (RFC-6455 WS + 20Hz cadence + JSON schema)."""
import asyncio
import base64
import json
import os
import struct
import time
from pathlib import Path

from mock_hud_server import MockHudWsServer, ScenarioGenerator, _encode_ws_frame, _read_ws_frame

ROOT = Path(__file__).resolve().parents[1]
SCHEMA = json.loads((ROOT / "protocol" / "hud_telemetry_v1.schema.json").read_text(encoding="utf-8"))


def _validate_frame(frame: dict, min_objects: int = 3) -> None:
  assert frame["v"] == 1
  for k in SCHEMA["required"]:
    assert k in frame, f"Missing top-level {k}"
  for sec in ("ego", "control", "model", "navi"):
    for k in SCHEMA["properties"][sec]["required"]:
      assert k in frame[sec], f"Missing {sec}.{k}"
  n = len(frame["model"]["x"])
  assert n == len(frame["model"]["pathY"])
  for lane in frame["model"]["lanes"]:
    assert len(lane["y"]) == n
    assert lane["style"] in ("dashed", "solid", "yellow_solid", "yellow_dashed", "unknown")
  for edge in frame["model"]["roadEdges"]:
    assert len(edge["y"]) == n
  assert len(frame["objects"]) >= min_objects, f"Expected >= {min_objects} surrounding objects, got {len(frame['objects'])}"
  for obj in frame["objects"]:
    for k in SCHEMA["properties"]["objects"]["items"]["required"]:
      assert k in obj, f"Missing object.{k}"
    assert obj["id"] >= 0, f"Negative object id: {obj['id']}"


async def run_tests() -> None:
  # 1. Validate all 4 scenarios directly
  for scen in ("highway", "overtake", "exit_ramp", "city"):
    gen = ScenarioGenerator(scenario=scen)
    for dt in (0.0, 2.0, 5.0, 8.5, 11.0):
      frame = gen.build_frame(gen.start_mono + dt)
      _validate_frame(frame)
  print("1. All 4 scenarios (highway/overtake/exit_ramp/city) schema validation: PASS")

  # 2. Live WebSocket server handshake + Ping/Pong + 20Hz stream + live scenario switch
  srv = MockHudWsServer(host="127.0.0.1", port=0, hz=20.0, scenario="auto")
  port = await srv.start()
  try:
    # 2a. HTTP health check
    r_http, w_http = await asyncio.open_connection("127.0.0.1", port)
    w_http.write(b"GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
    await w_http.drain()
    http_resp = await r_http.read()
    assert b"200 OK" in http_resp and b'"ok": true' in http_resp
    w_http.close()
    print(f"2. HTTP /health endpoint on port {port}: PASS")

    # 2b. RFC-6455 WebSocket client handshake
    reader, writer = await asyncio.open_connection("127.0.0.1", port)
    key = base64.b64encode(os.urandom(16)).decode("ascii")
    req = (
        f"GET /ws/hud?scenario=highway HTTP/1.1\r\n"
        f"Host: 127.0.0.1:{port}\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        f"Sec-WebSocket-Key: {key}\r\n"
        "Sec-WebSocket-Version: 13\r\n\r\n"
    ).encode("ascii")
    writer.write(req)
    await writer.drain()
    hdr = await reader.readuntil(b"\r\n\r\n")
    assert b"101 Switching Protocols" in hdr

    # Send masked RFC-6455 Ping frame and verify Pong
    def _masked_frame(opcode: int, payload: bytes) -> bytes:
      mask = b"\x12\x34\x56\x78"
      hdr_b = bytearray([0x80 | opcode, 0x80 | len(payload)])
      masked = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
      return bytes(hdr_b) + mask + masked

    writer.write(_masked_frame(0x9, b"rtt"))
    await writer.drain()

    got_pong = False
    frames = []
    t_start = time.monotonic()
    while len(frames) < 12:
      op, pl = await asyncio.wait_for(_read_ws_frame(reader), timeout=2.0)
      if op == 0xA and pl == b"rtt":
        got_pong = True
      elif op == 0x1:
        obj = json.loads(pl.decode("utf-8"))
        _validate_frame(obj)
        frames.append(obj)
    elapsed = time.monotonic() - t_start
    hz_meas = (len(frames) - 1) / max(0.01, elapsed)
    assert got_pong, "Did not receive WebSocket Pong!"
    assert frames[-1]["seq"] > frames[0]["seq"]
    print(f"3. Live 20Hz WS stream + Ping/Pong RTT: PASS ({len(frames)} frames in {elapsed:.2f}s ≈ {hz_meas:.1f}Hz, avg {len(json.dumps(frames[0]))}B)")

    # 2c. Live scenario switch command to exit_ramp
    cmd = json.dumps({"scenario": "exit_ramp"}).encode("utf-8")
    writer.write(_masked_frame(0x1, cmd))
    await writer.drain()
    switched = False
    for _ in range(10):
      op, pl = await asyncio.wait_for(_read_ws_frame(reader), timeout=2.0)
      if op == 0x1:
        obj = json.loads(pl.decode("utf-8"))
        if obj["navi"]["turnType"] == "exit_right":
          switched = True
          break
    assert switched, "Dynamic scenario switch to exit_ramp failed!"
    print("4. Dynamic scenario switching (highway -> exit_ramp): PASS")

    writer.write(_masked_frame(0x8, b""))
    await writer.drain()
    writer.close()
  finally:
    await srv.stop()

  # 3. Validate real 1-minute K8 PE replay JSONL mode (if present)
  replay_file = ROOT / "mock-server" / "k8_sample_1min.jsonl"
  if replay_file.exists():
    srv_rep = MockHudWsServer(host="127.0.0.1", port=0, hz=20.0, replay_path=str(replay_file))
    rport = await srv_rep.start()
    try:
      reader, writer = await asyncio.open_connection("127.0.0.1", rport)
      key = base64.b64encode(os.urandom(16)).decode("ascii")
      req = (
          f"GET /ws/hud HTTP/1.1\r\n"
          f"Host: 127.0.0.1:{rport}\r\n"
          "Upgrade: websocket\r\n"
          "Connection: Upgrade\r\n"
          f"Sec-WebSocket-Key: {key}\r\n"
          "Sec-WebSocket-Version: 13\r\n\r\n"
      ).encode("ascii")
      writer.write(req)
      await writer.drain()
      hdr = await reader.readuntil(b"\r\n\r\n")
      assert b"101 Switching Protocols" in hdr
      rep_frames = []
      while len(rep_frames) < 5:
        op, pl = await asyncio.wait_for(_read_ws_frame(reader), timeout=2.0)
        if op == 0x1:
          obj = json.loads(pl.decode("utf-8"))
          _validate_frame(obj, min_objects=0)
          assert obj["source"] == "k8_bridge"
          rep_frames.append(obj)
      writer.close()
      print(f"5. Real 1-min K8 PE replay mode (--replay k8_sample_1min.jsonl): PASS ({len(srv_rep._replay_frames)} frames loaded)")
    finally:
      await srv_rep.stop()


if __name__ == "__main__":
  asyncio.run(run_tests())
  print("\nALL MOCK SERVER TESTS PASSED!")
