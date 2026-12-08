#!/usr/bin/env python3
"""Extract a real CarrotPilot k8 rlog (.rlog or .rlog.zst) into hud_telemetry_v1 JSONL.

Produces 20Hz HUD JSON v1 frames matching protocol/hud_telemetry_v1.schema.json
directly from real CarrotPilot k8 cereal events:
  - carState (including K8 stockDisplayIcons 6-zone, blindspot, laneLine codes, OEM navi)
  - selfdriveState & carControl
  - modelV2 (33-pt resampled onto 15-pt SAMPLE_X with -y -> +Y=left flip)
  - radarState (leadOne, leadTwo, leadLeft, leadRight)
  - liveTracks (frontRadar, corner235, corner180, corner430)
  - carrotMan (OEM junction, speed limit, curve, TBT)

Usage:
  py -3.11 mock-server/extract_k8_log_to_jsonl.py \
      --rlog <path.rlog.zst> \
      --schema <schema_dir> \
      --out mock-server/k8_sample_1min.jsonl
"""
from __future__ import annotations

import argparse
import json
import math
import pathlib
import sys
from typing import Any, Dict, List, Optional, Tuple

import capnp
import zstandard as zstd

SAMPLE_X = [0.0, 2.5, 5.0, 8.0, 12.0, 16.0, 22.0, 28.0, 35.0, 44.0, 54.0, 65.0, 76.0, 88.0, 100.0]


def _r2(v: float) -> float:
  if not math.isfinite(v):
    return 0.0
  return round(float(v), 2)


def _clamp(v: float, lo: float, hi: float) -> float:
  return max(lo, min(hi, v))


def _resample_line(xs_src: List[float], ys_src: List[float], flip_y: bool = True) -> List[float]:
  if not xs_src or not ys_src or len(xs_src) != len(ys_src):
    return [0.0] * len(SAMPLE_X)
  n = len(xs_src)
  out: List[float] = []
  j = 0
  for tx in SAMPLE_X:
    while j < n - 2 and xs_src[j + 1] < tx:
      j += 1
    x0, x1 = xs_src[j], xs_src[min(j + 1, n - 1)]
    y0, y1 = ys_src[j], ys_src[min(j + 1, n - 1)]
    if x1 <= x0 + 1e-6:
      val = y0
    else:
      t = _clamp((tx - x0) / (x1 - x0), 0.0, 1.0)
      val = y0 + (y1 - y0) * t
    if flip_y:
      val = -val
    out.append(_r2(_clamp(val, -25.0, 25.0)))
  return out


def _lane_style_from_code(code: int, default_style: str) -> str:
  if code <= 0:
    return default_style
  color = code // 10
  ltype = code % 10
  is_dashed = ltype in (0, 5)
  if color == 2:
    return "yellow_dashed" if is_dashed else "yellow_solid"
  return "dashed" if is_dashed else "solid"


def _gear_str(raw: str) -> str:
  m = {
      "park": "P",
      "reverse": "R",
      "neutral": "N",
      "drive": "D",
      "sport": "D",
      "low": "D",
      "manumatic": "D",
  }
  return m.get(raw.lower(), "D")


def _extract_objects(
    v_ego_ms: float,
    rs: Optional[Dict[str, Any]],
    lt: Optional[Dict[str, Any]],
    cs: Dict[str, Any],
) -> List[Dict[str, Any]]:
  objs: List[Dict[str, Any]] = []

  def _is_dup(d: float, y: float, d_tol: float = 3.2, y_tol: float = 1.35) -> bool:
    for o in objs:
      if abs(o["dRel"] - d) < d_tol and abs(o["yRel"] - y) < y_tol:
        return True
    return False

  # Parse stockDisplayIcons for both kind enrichment and rear/flank visualization
  raw_icons = cs.get("stockDisplayIcons", []) or []
  parsed_icons: List[Dict[str, Any]] = []
  for ic in raw_icons:
    zone = int(ic.get("zone", 0))
    fwd = float(ic.get("forwardDm", 0)) * 0.1
    lat = float(ic.get("lateralDm", 0)) * 0.1
    kind = str(ic.get("kind", "car"))
    if kind not in ("car", "truck", "motorcycle", "bicycle", "person", "unknown"):
      kind = "car"
    if kind == "unknown":
      kind = "car"
    if fwd <= 0.2 or fwd > 110.0:
      continue
    if zone in (0, 1):
      d_rel, y_rel = fwd, 0.0
    elif zone == 2:  # left front (+Y = left)
      d_rel, y_rel = fwd, max(2.2, lat if lat > 0.5 else 3.3)
    elif zone == 3:  # right front (-Y = right)
      d_rel, y_rel = fwd, -max(2.2, lat if lat > 0.5 else 3.3)
    elif zone == 4:  # left rear (+Y = left, -X = rear)
      d_rel, y_rel = -fwd, max(2.2, lat if lat > 0.5 else 3.3)
    elif zone == 5:  # right rear (-Y = right, -X = rear)
      d_rel, y_rel = -fwd, -max(2.2, lat if lat > 0.5 else 3.3)
    else:
      continue
    parsed_icons.append({
        "zone": zone,
        "dRel": d_rel,
        "yRel": y_rel,
        "latMag": lat,
        "kind": kind,
    })

  def _match_icon_kind(d: float, y: float) -> str:
    for ic in parsed_icons:
      if abs(ic["dRel"] - d) <= 4.5:
        if ic["zone"] in (0, 1) and abs(y) <= 1.8:
          return ic["kind"]
        if ic["zone"] == 2 and y > 1.2:
          return ic["kind"]
        if ic["zone"] == 3 and y < -1.2:
          return ic["kind"]
    return "car"

  # 1. Primary radar leads from radarState
  if rs:
    lead_defs = [
        ("leadOne", "lead1", 101),
        ("leadTwo", "lead2", 102),
        ("leadLeft", "left_lead", 103),
        ("leadRight", "right_lead", 104),
    ]
    for field, role, fallback_id in lead_defs:
      ld = rs.get(field)
      if not ld or not ld.get("status", False):
        continue
      d_rel = float(ld.get("dRel", 0.0))
      y_rel = float(ld.get("yRel", 0.0))
      v_rel = float(ld.get("vRel", 0.0))
      a_rel = float(ld.get("aRel", 0.0))
      v_lead = float(ld.get("vLead", v_ego_ms + v_rel))
      if not (1.0 <= d_rel <= 110.0 and abs(y_rel) <= 9.5):
        continue
      if _is_dup(d_rel, y_rel, 2.2, 1.0):
        continue
      tid = int(ld.get("radarTrackId", 0))
      if tid <= 0:
        tid = fallback_id
      prob = float(ld.get("modelProb", 0.92 if ld.get("radar", True) else 0.75))
      objs.append({
          "id": tid,
          "role": role,
          "kind": _match_icon_kind(d_rel, y_rel),
          "source": "frontRadar" if ld.get("radar", True) else "vision",
          "dRel": _r2(d_rel),
          "yRel": _r2(y_rel),
          "vRel": _r2(v_rel),
          "yvRel": _r2(float(ld.get("vLat", 0.0))),
          "vAbsKph": _r2(max(0.0, v_lead * 3.6)),
          "aRel": _r2(a_rel),
          "prob": _r2(_clamp(prob, 0.3, 1.0)),
      })

    # Fallback: CarrotPilot k8 populates radarState.leadsCenter[1] as 2nd in-lane lead (앞의 앞차)
    if not any(o["role"] == "lead2" for o in objs):
      lc_list = rs.get("leadsCenter", []) or []
      lead1_obj = next((o for o in objs if o["role"] == "lead1"), None)
      min_d2 = (lead1_obj["dRel"] + 6.0) if lead1_obj else 12.0
      for cand in lc_list[1:]:
        if not cand.get("status", True):
          continue
        d2 = float(cand.get("dRel", 0.0))
        y2 = float(cand.get("yRel", 0.0))
        v2_rel = float(cand.get("vRel", 0.0))
        v2_lead = float(cand.get("vLead", v_ego_ms + v2_rel))
        if d2 < min_d2 or d2 > 108.0 or abs(y2) > 7.5:
          continue
        if v_ego_ms > 5.0 and v2_lead < 2.5:
          continue
        if _is_dup(d2, y2, 3.0, 1.2):
          continue
        tid2 = int(cand.get("radarTrackId", 0))
        if tid2 <= 0:
          tid2 = 102
        objs.append({
            "id": tid2,
            "role": "lead2",
            "kind": _match_icon_kind(d2, y2),
            "source": "frontRadar" if cand.get("radar", True) else "vision",
            "dRel": _r2(d2),
            "yRel": _r2(y2),
            "vRel": _r2(v2_rel),
            "yvRel": _r2(float(cand.get("vLat", 0.0))),
            "vAbsKph": _r2(max(0.0, v2_lead * 3.6)),
            "aRel": _r2(float(cand.get("aRel", 0.0))),
            "prob": _r2(_clamp(float(cand.get("modelProb", 0.85)), 0.3, 1.0)),
        })
        break

  # 2. Additional moving tracks from liveTracks (frontRadar & corner235)
  if lt:
    pts = lt.get("points", []) or []
    # Sort by closeness to ego so most relevant vehicles stay within 16-object cap
    def _sort_key(p: Dict[str, Any]) -> float:
      return abs(float(p.get("dRel", 99.0))) + abs(float(p.get("yRel", 99.0))) * 2.5

    for p in sorted(pts, key=_sort_key):
      if len(objs) >= 12:
        break
      src = str(p.get("radarSource", "frontRadar"))
      if src == "scc":
        continue  # already represented by leadOne
      d_rel = float(p.get("dRel", 0.0))
      y_rel = float(p.get("yRel", 0.0))
      v_rel = float(p.get("vRel", 0.0))
      v_lead = float(p.get("vLead", v_ego_ms + v_rel))
      if not (-18.0 <= d_rel <= 98.0 and -7.5 <= y_rel <= 5.4):
        continue
      # Filter oncoming opposite-direction & static clutter tracks
      if v_ego_ms > 5.0 and (v_lead < 4.0 or v_rel < -v_ego_ms * 1.15):
        continue
      # Exclude self-ghost right on top of ego
      if -3.0 <= d_rel <= 3.0 and abs(y_rel) < 1.8:
        continue
      if _is_dup(d_rel, y_rel, 3.5, 1.45):
        continue
      role = "surround"
      if 0.0 < d_rel <= 45.0 and 1.8 <= y_rel <= 5.2:
        role = "left_lead"
      elif 0.0 < d_rel <= 45.0 and -5.2 <= y_rel <= -1.8:
        role = "right_lead"
      tid = int(p.get("trackId", 0))
      if tid <= 0:
        continue
      objs.append({
          "id": tid,
          "role": role,
          "kind": _match_icon_kind(d_rel, y_rel),
          "source": src if src in ("frontRadar", "corner235", "corner180", "corner430") else "frontRadar",
          "dRel": _r2(d_rel),
          "yRel": _r2(y_rel),
          "vRel": _r2(v_rel),
          "yvRel": _r2(float(p.get("yvRel", 0.0))),
          "vAbsKph": _r2(max(0.0, v_lead * 3.6)),
          "aRel": _r2(float(p.get("aRel", 0.0))),
          "prob": 0.9 if p.get("measured", True) else 0.7,
      })

  # 3. Unmatched K8 stockDisplayIcons (gives genuine rear left/right & flank cars!)
  for ic in parsed_icons:
    if len(objs) >= 16:
      break
    zone = ic["zone"]
    d_rel = ic["dRel"]
    y_rel = ic["yRel"]
    if zone in (0, 1):
      # Only add front stock icon if radarState.leadOne is absent
      if any(o["role"] == "lead1" for o in objs) or _is_dup(d_rel, y_rel, 6.0, 2.5):
        continue
      role = "lead1"
    elif zone in (2, 3):
      if _is_dup(d_rel, y_rel, 5.0, 2.0):
        continue
      role = "left_lead" if zone == 2 else "right_lead"
    else:
      # Rear zones 4 (LR) and 5 (RR): keep within visible rear range (-18m..-1.5m)
      if d_rel < -18.0 or _is_dup(d_rel, y_rel, 4.5, 1.8):
        continue
      role = "icon"
    objs.append({
        "id": 500 + zone,
        "role": role,
        "kind": ic["kind"],
        "source": "stockIcon",
        "dRel": _r2(d_rel),
        "yRel": _r2(y_rel),
        "vRel": 0.0,
        "yvRel": 0.0,
        "vAbsKph": _r2(max(0.0, v_ego_ms * 3.6)),
        "aRel": 0.0,
        "prob": 0.88,
    })

  return objs


def extract_rlog_to_jsonl(rlog_path: pathlib.Path, schema_dir: pathlib.Path, out_path: pathlib.Path) -> Dict[str, Any]:
  log_capnp = capnp.load(str(schema_dir / "cereal" / "log.capnp"), imports=[str(schema_dir)])

  if rlog_path.suffix == ".zst":
    with open(rlog_path, "rb") as f:
      raw = zstd.ZstdDecompressor().stream_reader(f).read()
  else:
    raw = rlog_path.read_bytes()

  cs: Optional[Dict[str, Any]] = None
  ss: Optional[Dict[str, Any]] = None
  cc: Optional[Dict[str, Any]] = None
  rs: Optional[Dict[str, Any]] = None
  lt: Optional[Dict[str, Any]] = None
  cm: Optional[Dict[str, Any]] = None

  frames: List[Dict[str, Any]] = []
  t0_ns: Optional[int] = None
  base_ts_ms = 1796535200000

  for ev in log_capnp.Event.read_multiple_bytes(raw):
    w = ev.which()
    if t0_ns is None:
      t0_ns = ev.logMonoTime

    if w == "carState":
      cs = ev.carState.to_dict()
      dt = int(cs.get("datetime", 0))
      if dt > 1700000000000:
        base_ts_ms = dt
    elif w == "selfdriveState":
      ss = ev.selfdriveState.to_dict()
    elif w == "carControl":
      cc = ev.carControl.to_dict()
    elif w == "radarState":
      rs = ev.radarState.to_dict()
    elif w == "liveTracks":
      lt = ev.liveTracks.to_dict()
    elif w == "carrotMan":
      cm = ev.carrotMan.to_dict()
    elif w == "modelV2":
      if cs is None:
        continue
      m = ev.modelV2.to_dict()
      seq = len(frames) + 1
      elapsed_ms = int((ev.logMonoTime - t0_ns) / 1_000_000)

      v_ego_ms = float(cs.get("vEgo", 0.0))
      v_ego_kph = v_ego_ms * 3.6
      v_cruise_kph = float(cs.get("vCruise", 0.0))
      if v_cruise_kph <= 0.0 or v_cruise_kph >= 250.0:
        v_cruise_kph = float(cs.get("vCruiseCluster", 0.0))
      if v_cruise_kph <= 0.0 or v_cruise_kph >= 250.0:
        v_cruise_kph = 80.0

      left_line_code = int(cs.get("leftLaneLine", 0))
      right_line_code = int(cs.get("rightLaneLine", 0))
      gap_raw = int(cs.get("pcmCruiseGap", 0))
      gap_level = gap_raw if 1 <= gap_raw <= 4 else 2

      # Control state
      enabled = bool(ss.get("enabled", False)) if ss else False
      active = bool(ss.get("active", False)) if ss else False
      lat_active = bool(cc.get("latActive", False)) if cc else bool(cs.get("latEnabled", False))
      long_active = bool(cc.get("longActive", False)) if cc else False
      exp_mode = bool(ss.get("experimentalMode", False)) if ss else False
      ctrl_state = str(ss.get("state", "disabled")) if ss else "disabled"
      if ctrl_state not in ("disabled", "preEnabled", "enabled", "softDisabling", "overriding"):
        ctrl_state = "enabled" if enabled else "disabled"

      meta = m.get("meta", {}) or {}
      lc_state = str(meta.get("laneChangeState", "off"))
      if lc_state not in ("off", "preLaneChange", "laneChangeStarting", "laneChangeFinishing"):
        lc_state = "off"
      lc_dir = str(meta.get("laneChangeDirection", "none"))
      if lc_dir not in ("none", "left", "right"):
        lc_dir = "none"
      desire = str(meta.get("desire", "none"))

      # Model geometry (flip -y so +Y = left!)
      pos = m.get("position", {}) or {}
      path_y = _resample_line(pos.get("x", []), pos.get("y", []), flip_y=True)

      lane_lines_raw = m.get("laneLines", []) or []
      lane_probs_raw = m.get("laneLineProbs", []) or []
      default_styles = ["solid", "dashed", "dashed", "solid"]
      lanes: List[Dict[str, Any]] = []
      for idx in range(4):
        if idx < len(lane_lines_raw):
          ll = lane_lines_raw[idx]
          ly = _resample_line(ll.get("x", []), ll.get("y", []), flip_y=True)
          lprob = float(lane_probs_raw[idx]) if idx < len(lane_probs_raw) else 0.0
        else:
          ly = [0.0] * len(SAMPLE_X)
          lprob = 0.0
        style = default_styles[idx]
        if idx == 1:
          style = _lane_style_from_code(left_line_code, "dashed")
        elif idx == 2:
          style = _lane_style_from_code(right_line_code, "dashed")
        lanes.append({
            "y": ly,
            "prob": _r2(_clamp(lprob, 0.0, 1.0)),
            "style": style,
        })

      road_edges_raw = m.get("roadEdges", []) or []
      edge_stds_raw = m.get("roadEdgeStds", []) or []
      road_edges: List[Dict[str, Any]] = []
      for idx in range(2):
        if idx < len(road_edges_raw):
          re = road_edges_raw[idx]
          ey = _resample_line(re.get("x", []), re.get("y", []), flip_y=True)
          estd = float(edge_stds_raw[idx]) if idx < len(edge_stds_raw) else 1.0
        else:
          ey = [6.0 if idx == 0 else -6.0] * len(SAMPLE_X)
          estd = 1.0
        road_edges.append({"y": ey, "std": _r2(_clamp(estd, 0.0, 10.0))})

      # Objects fusion
      objects = _extract_objects(v_ego_ms, rs, lt, cs)

      # Navigation (OEM K8 junction + speedLimit + carrotMan)
      junc_type = int(cs.get("vehicleNaviJunctionType", 0))
      junc_side = int(cs.get("vehicleNaviJunctionSide", 0))
      junc_dist = float(cs.get("vehicleNaviJunctionDistance", 0.0))
      if junc_type == 0 and cm:
        junc_type = int(cm.get("vehicleNaviJunctionType", 0))
        junc_side = int(cm.get("vehicleNaviJunctionSide", 0))
        junc_dist = float(cm.get("vehicleNaviJunctionDistance", 0.0))

      road_limit = int(cs.get("speedLimit", 0))
      if road_limit <= 0 and cm:
        road_limit = int(cm.get("nRoadLimitSpeed", 0))
      if road_limit <= 0:
        road_limit = 100

      navi_spd = int(cs.get("vehicleNaviSpeed", 0))
      if navi_spd <= 0 and cm:
        navi_spd = int(cm.get("vehicleNaviSpeed", 0))

      x_spd_limit = int(cm.get("xSpdLimit", 0)) if cm else 0
      x_spd_dist = float(cm.get("xSpdDist", 0.0)) if cm else 0.0

      turn_type = "straight"
      dist_to_turn = 0.0
      road_name = "고속도로 주행 · K8 실주행"
      tbt_text = "주행 차로 유지"

      if junc_type == 1:  # diverge / exit fork
        if junc_side == 1:
          turn_type = "exit_left"
          tbt_text = "좌측 고속도로 진출로"
        elif junc_side == 2:
          turn_type = "exit_right"
          tbt_text = "우측 고속도로 진출로"
        else:
          turn_type = "exit_right"
          tbt_text = "전방 분기점 진출"
        dist_to_turn = max(0.0, junc_dist)
        if dist_to_turn <= 15.0:
          road_name = "진출 램프 구간"
          tbt_text = "우측 진출로 진입 중"
        else:
          road_name = "고속도로 · 순정 분기 연동"
      elif junc_type == 2:
        turn_type = "slight_left" if junc_side == 1 else "slight_right"
        dist_to_turn = max(0.0, junc_dist)
        tbt_text = "전방 합류 구간 주의"

      # Camera / speed-limit warning
      cam_active = False
      cam_type = "none"
      cam_limit = 0
      cam_dist = 0.0
      cam_label = ""
      if x_spd_limit > 0 and x_spd_dist > 0:
        cam_active = True
        cam_type = "speed"
        cam_limit = x_spd_limit
        cam_dist = x_spd_dist
        cam_label = f"과속단속 {x_spd_limit}km/h"
      elif navi_spd > 0:
        cam_active = True
        cam_type = "speed"
        cam_limit = navi_spd
        cam_dist = max(50.0, dist_to_turn) if dist_to_turn > 0 else 180.0
        cam_label = f"순정 내비 제한속도 {navi_spd}km/h"
      elif road_limit <= 60:
        cam_active = True
        cam_type = "speed"
        cam_limit = road_limit
        cam_dist = 120.0
        cam_label = f"램프 감속 구간 {road_limit}km/h"

      curve_spd = float(cs.get("vehicleNaviCurveTargetSpeed", 0.0))
      curve_is_ramp = bool(cs.get("vehicleNaviCurveIsRamp", False))
      curve_active = curve_is_ramp or (0.0 < curve_spd < 85.0)

      # NOA status derived faithfully from real K8 state + junction + speed
      if junc_type == 1 and dist_to_turn <= 600.0:
        noa_mode = "HIGHWAY_NOA"
        noa_state = "EXIT_APPROACH"
        noa_badge = "고속도로 NOA" if (enabled or lat_active) else "NOA 대기"
        noa_status = f"우측 분기 {int(dist_to_turn)}m · 감속 대비" if dist_to_turn > 20 else "진출 램프 주행 중"
        noa_v_target = float(min(v_cruise_kph, road_limit))
        noa_sev = "warning" if dist_to_turn <= 250.0 else "normal"
        noa_alert1 = "우측 분기 진출 접근" if dist_to_turn <= 300.0 else ""
        noa_alert2 = f"남은 거리 {int(dist_to_turn)}m · 제한 {road_limit}km/h" if dist_to_turn <= 300.0 else ""
      elif enabled:
        noa_mode = "HIGHWAY_NOA"
        noa_state = "CRUISE_KEEP"
        noa_badge = "고속도로 NOA"
        noa_status = f"자동 주행 · 설정 {int(v_cruise_kph)}km/h"
        noa_v_target = v_cruise_kph
        noa_sev = "normal"
        noa_alert1 = ""
        noa_alert2 = ""
      elif lat_active:
        noa_mode = "HIGHWAY_NOA"
        noa_state = "CRUISE_KEEP"
        noa_badge = "CARROT 조향"
        noa_status = f"조향 보조 활성 · 제한 {road_limit}km/h"
        noa_v_target = float(road_limit)
        noa_sev = "normal"
        noa_alert1 = ""
        noa_alert2 = ""
      else:
        noa_mode = "OFF"
        noa_state = "IDLE"
        noa_badge = "대기"
        noa_status = "수동 주행"
        noa_v_target = 0.0
        noa_sev = "normal"
        noa_alert1 = ""
        noa_alert2 = ""

      remain_sec = max(60, int(480 - elapsed_ms / 1000.0))
      remain_dist_m = max(500, int(9200 - (elapsed_ms / 1000.0) * max(15.0, v_ego_ms)))

      frame = {
          "v": 1,
          "seq": seq,
          "tsMs": base_ts_ms + elapsed_ms,
          "source": "k8_bridge",
          "ego": {
              "vEgoMs": _r2(v_ego_ms),
              "vEgoKph": _r2(v_ego_kph),
              "vCruiseKph": _r2(v_cruise_kph),
              "steerAngleDeg": _r2(float(cs.get("steeringAngleDeg", 0.0))),
              "aEgoMs2": _r2(float(cs.get("aEgo", 0.0))),
              "gasPressed": bool(cs.get("gasPressed", False)),
              "brakePressed": bool(cs.get("brakePressed", False)),
              "gear": _gear_str(str(cs.get("gearShifter", "drive"))),
              "leftBlinker": bool(cs.get("leftBlinker", False)),
              "rightBlinker": bool(cs.get("rightBlinker", False)),
              "leftBlindspot": bool(cs.get("leftBlindspot", False)),
              "rightBlindspot": bool(cs.get("rightBlindspot", False)),
              "leftLaneLine": left_line_code,
              "rightLaneLine": right_line_code,
              "gapLevel": gap_level,
          },
          "control": {
              "enabled": enabled,
              "active": active or lat_active,
              "latActive": lat_active,
              "longActive": long_active,
              "experimentalMode": exp_mode,
              "state": ctrl_state,
              "laneChangeState": lc_state,
              "laneChangeDir": lc_dir,
              "desire": desire,
              "lead2PreDecel": False,
          },
          "noa": {
              "active": enabled or lat_active,
              "mode": noa_mode,
              "state": noa_state,
              "dryRun": False,
              "badgeText": noa_badge,
              "statusText": noa_status,
              "vTargetKph": _r2(noa_v_target),
              "speedLimitActive": cam_active,
              "alertText1": noa_alert1,
              "alertText2": noa_alert2,
              "severity": noa_sev,
          },
          "model": {
              "x": SAMPLE_X,
              "pathY": path_y,
              "lanes": lanes,
              "roadEdges": road_edges,
          },
          "objects": objects,
          "navi": {
              "active": True,
              "source": "carrotman",
              "turnType": turn_type,
              "distToTurnM": _r2(dist_to_turn),
              "roadName": road_name,
              "tbtText": tbt_text,
              "roadLimitKph": road_limit,
              "etaSec": remain_sec,
              "remainDistM": remain_dist_m,
              "trafficState": int(cm.get("trafficState", 0)) if cm else 0,
              "camera": {
                  "active": cam_active,
                  "type": cam_type,
                  "limitKph": cam_limit,
                  "distM": _r2(cam_dist),
                  "label": cam_label,
              },
              "curve": {
                  "active": curve_active,
                  "speedKph": _r2(curve_spd if curve_spd < 200 else 0.0),
                  "isRamp": curve_is_ramp,
              },
          },
      }
      frames.append(frame)

  out_path.parent.mkdir(parents=True, exist_ok=True)
  with open(out_path, "w", encoding="utf-8") as fout:
    for fr in frames:
      fout.write(json.dumps(fr, separators=(",", ":"), ensure_ascii=False) + "\n")

  avg_objs = sum(len(f["objects"]) for f in frames) / max(1, len(frames))
  max_objs = max((len(f["objects"]) for f in frames), default=0)
  exit_frames = sum(1 for f in frames if f["navi"]["turnType"] == "exit_right")
  cam_frames = sum(1 for f in frames if f["navi"]["camera"]["active"])
  return {
      "frames": len(frames),
      "durationSec": round(len(frames) / 20.0, 1),
      "avgObjects": round(avg_objs, 2),
      "maxObjects": max_objs,
      "exitRightFrames": exit_frames,
      "cameraActiveFrames": cam_frames,
      "bytes": out_path.stat().st_size,
  }


def main() -> None:
  ap = argparse.ArgumentParser(description="Convert real CarrotPilot k8 rlog to hud_telemetry_v1 JSONL")
  ap.add_argument("--rlog", required=True, type=pathlib.Path)
  ap.add_argument("--schema", required=True, type=pathlib.Path)
  ap.add_argument("--out", required=True, type=pathlib.Path)
  args = ap.parse_args()
  stats = extract_rlog_to_jsonl(args.rlog, args.schema, args.out)
  print(json.dumps(stats, indent=2, ensure_ascii=False))


if __name__ == "__main__":
  main()
