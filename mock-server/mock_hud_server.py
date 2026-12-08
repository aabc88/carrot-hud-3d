#!/usr/bin/env python3
"""Zero-dependency 20Hz RFC-6455 WebSocket Mock Telemetry Server for CarrotHUD 3D.

Emits protocol/hud_telemetry_v1.schema.json frames at 20Hz over ws://0.0.0.0:7720/ws/hud
so the Android HUD app can be developed & tested without a live Comma device.

Scenarios (auto-cycling every 48s by default, or pin via ?scenario=auto|highway|overtake|exit_ramp|city):
  - 0..14s : Highway 2-lane cruise with smooth S-curve, Lead1 (car), Lead2 (truck), right-adjacent & rear-right cars
  - 14..26s: NOA slow-lead overtake (PRE_BLINK left -> laneChangeLeft -> pass -> auto-return right)
  - 26..38s: Highway exit ramp (exit_right 600m -> 90m) + 100km/h speed camera warning + smooth ramp decel + curved exit arrow
  - 38..48s: City intersection left turn (turnType=left) + red->green traffic light stop & go

Usage:
  py -3.11 mock-server/mock_hud_server.py --host 0.0.0.0 --port 7720 --scenario auto
  py -3.11 mock-server/mock_hud_server.py --host 0.0.0.0 --port 7720 --replay mock-server/k8_sample_1min.jsonl
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import copy
import hashlib
import json
import math
import pathlib
import struct
import time
from typing import Any, Dict, List, Optional, Set, Tuple
from urllib.parse import parse_qs, urlparse

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
SAMPLE_X = [0.0, 2.5, 5.0, 8.0, 12.0, 16.0, 22.0, 28.0, 35.0, 44.0, 54.0, 65.0, 76.0, 88.0, 100.0]


def _r2(v: float) -> float:
  return round(float(v), 2)


def _clamp(v: float, lo: float, hi: float) -> float:
  return max(lo, min(hi, v))


def _lerp(a: float, b: float, t: float) -> float:
  t = _clamp(t, 0.0, 1.0)
  return a + (b - a) * t


def _smoothstep(t: float) -> float:
  t = _clamp(t, 0.0, 1.0)
  return t * t * (3.0 - 2.0 * t)


class ScenarioGenerator:
  """Generates realistic 20Hz CarrotPilot k8 + Naver Navi HUD telemetry frames."""

  CYCLE_SEC = 48.0

  def __init__(self, scenario: str = "auto") -> None:
    self.scenario = scenario
    self.seq = 0
    self.start_mono = time.monotonic()

  def _phase_time(self, elapsed: float) -> Tuple[str, float]:
    if self.scenario == "highway":
      return "highway", elapsed % 14.0
    if self.scenario == "overtake":
      return "overtake", elapsed % 12.0
    if self.scenario == "exit_ramp":
      return "exit_ramp", elapsed % 12.0
    if self.scenario == "city":
      return "city", elapsed % 10.0

    t = elapsed % self.CYCLE_SEC
    if t < 14.0:
      return "highway", t
    if t < 26.0:
      return "overtake", t - 14.0
    if t < 38.0:
      return "exit_ramp", t - 26.0
    return "city", t - 38.0

  def build_frame(self, now_s: Optional[float] = None) -> Dict[str, Any]:
    now = time.monotonic() if now_s is None else now_s
    elapsed = max(0.0, now - self.start_mono)
    phase, pt = self._phase_time(elapsed)
    self.seq += 1

    # Defaults (highway 2-lane cruise)
    v_kph = 96.0
    v_cruise_kph = 100.0
    a_ego = 0.0
    curvature = 0.0008 * math.sin(elapsed * 0.35)  # +left curve, -right curve
    lateral_shift = 0.0                            # path offset relative to current lane center (+left)
    lane_offset = 0.0                              # road shifts opposite when ego changes lanes
    left_blinker = False
    right_blinker = False
    left_bsd = False
    right_bsd = False
    lc_state = "off"
    lc_dir = "none"
    desire = "none"
    lead2_pre_decel = False
    gap_level = 2

    noa_mode = "HIGHWAY_NOA"
    noa_state = "CRUISE_KEEP"
    noa_badge = "고속도로 NOA"
    noa_status = "고속도로 자동 순항 · 100km/h"
    noa_v_target = 100.0
    noa_speed_lim = False
    noa_alert1 = ""
    noa_alert2 = ""
    noa_sev = "normal"

    # Navi defaults
    turn_type = "straight"
    dist_to_turn = 1850.0
    road_name = "경부고속도로"
    tbt_text = "판교IC 방면 직진"
    road_limit = 100
    eta_sec = max(300, int(1140 - elapsed * 0.8))
    remain_dist = max(2000, int(18400 - elapsed * 25.0))
    traffic_state = 0
    cam_active = False
    cam_type = "none"
    cam_limit = 0
    cam_dist = 0.0
    cam_label = ""
    curve_active = False
    curve_spd = 0.0
    curve_ramp = False
    navi_source = "carrot_navi"
    lane_guidance = {"present": False, "count": 0, "currentLane": -1, "available": [], "distanceM": 0}
    traffic_sig = {"visible": False, "distanceM": 0, "redOn": False, "redRemainSec": 0, "greenOn": False, "greenRemainSec": 0}

    # Dynamic lane styles [farLeft, left, right, farRight]
    lane_styles = ["solid", "dashed", "dashed", "solid"]
    left_line_code = 10
    right_line_code = 10

    objects: List[Dict[str, Any]] = []

    if phase == "highway":
      # Smooth highway cruise with 4 surrounding cars matching mockup
      v_kph = 94.0 + 3.5 * math.sin(pt * 0.5)
      a_ego = 0.35 * math.cos(pt * 0.5)
      lead1_d = 32.0 + 5.0 * math.sin(pt * 0.4)
      lead2_d = 74.0 + 4.0 * math.cos(pt * 0.35)
      right_fwd_d = 12.0 + 3.5 * math.sin(pt * 0.7)
      right_rear_d = -7.5 - 2.5 * math.cos(pt * 0.6)
      right_bsd = right_rear_d > -10.0

      # Brief Lead2 predictive deceleration demo at pt 9..13s
      if 9.0 <= pt <= 13.0:
        lead2_pre_decel = True
        a_ego = -0.35

      def _cy(d: float, lat: float) -> float:
        return lat + 0.5 * curvature * d * d

      objects = [
          {
              "id": 101, "role": "lead1", "kind": "car", "source": "frontRadar",
              "dRel": _r2(lead1_d), "yRel": _r2(_cy(lead1_d, 0.05)), "vRel": _r2(-0.8),
              "yvRel": 0.0, "vAbsKph": _r2(v_kph - 2.9), "aRel": _r2(-0.2), "prob": 0.99,
          },
          {
              "id": 102, "role": "lead2", "kind": "truck", "source": "frontRadar",
              "dRel": _r2(lead2_d), "yRel": _r2(_cy(lead2_d, 0.1)), "vRel": _r2(-3.2 if lead2_pre_decel else -1.1),
              "yvRel": 0.0, "vAbsKph": _r2(v_kph - (11.5 if lead2_pre_decel else 4.0)),
              "aRel": _r2(-1.8 if lead2_pre_decel else -0.1), "prob": 0.89,
          },
          {
              "id": 205, "role": "right_lead", "kind": "car", "source": "corner235",
              "dRel": _r2(right_fwd_d), "yRel": _r2(_cy(right_fwd_d, -3.5)), "vRel": _r2(1.4),
              "yvRel": 0.02, "vAbsKph": _r2(v_kph + 5.0), "aRel": 0.0, "prob": 0.95,
          },
          {
              "id": 505, "role": "icon", "kind": "car", "source": "stockIcon",
              "dRel": _r2(right_rear_d), "yRel": _r2(-3.45), "vRel": _r2(1.1),
              "yvRel": 0.0, "vAbsKph": _r2(v_kph + 4.0), "aRel": 0.0, "prob": 0.9,
          },
      ]
      dist_to_turn = max(700.0, 1400.0 - pt * 45.0)
      cam_active = pt > 6.0
      if cam_active:
        cam_type = "speed"
        cam_limit = 100
        cam_dist = max(80.0, 600.0 - (pt - 6.0) * 65.0)
        cam_label = f"고정식 과속단속 {cam_limit}km/h"

    elif phase == "overtake":
      # 0..1.5s pre-blink left | 1.5..4.5s laneChangeLeft | 4.5..7.5s pass slow car | 7.5..9.0s pre-blink right | 9.0..12.0s return right
      curvature = 0.0002 * math.sin(pt * 0.5)
      if pt < 1.5:
        v_kph = 86.0
        left_blinker = True
        lc_state = "preLaneChange"
        lc_dir = "left"
        noa_state = "PRE_BLINK_CHECK"
        noa_status = "저속 선행차 · 좌측 추월 준비"
        noa_alert1 = "좌측 추월 준비"
        noa_alert2 = "주변 레이더·차로 안전 확인 완료"
        noa_sev = "action"
        slow_d, slow_y = 28.0 - pt * 1.5, 0.0
      elif pt < 4.5:
        s = _smoothstep((pt - 1.5) / 3.0)
        v_kph = _lerp(86.0, 99.0, s)
        a_ego = 0.75
        left_blinker = True
        lc_state = "laneChangeStarting" if s < 0.75 else "laneChangeFinishing"
        lc_dir = "left"
        desire = "laneChangeLeft"
        lateral_shift = (1.0 - s) * 1.8
        lane_offset = -3.5 * s
        noa_state = "EXECUTE_LANE_CHANGE"
        noa_status = "좌측 차선변경 실행 중"
        noa_sev = "action"
        slow_d = 25.0 - (pt - 1.5) * 4.0
        slow_y = -3.5 * s
      elif pt < 7.5:
        v_kph = 100.0
        lane_offset = -3.5
        noa_state = "CRUISE_KEEP"
        noa_status = "1차로 추월 통과 중 · 100km/h"
        slow_d = 13.0 - (pt - 4.5) * 8.5
        slow_y = -3.5
        right_bsd = -12.0 <= slow_d <= 6.0
      elif pt < 9.0:
        v_kph = 100.0
        lane_offset = -3.5
        right_blinker = True
        lc_state = "preLaneChange"
        lc_dir = "right"
        noa_state = "PRE_BLINK_CHECK"
        noa_status = "추월 완료 · 우측 차선 복귀 준비"
        noa_alert1 = "우측 차선 복귀 준비"
        noa_alert2 = "우측 안전 확인 완료 · 주행 차로 복귀"
        noa_sev = "action"
        slow_d = -18.0 - (pt - 7.5) * 5.0
        slow_y = -3.5
      else:
        s = _smoothstep((pt - 9.0) / 3.0)
        v_kph = 100.0
        right_blinker = True
        lc_state = "laneChangeStarting" if s < 0.75 else "laneChangeFinishing"
        lc_dir = "right"
        desire = "laneChangeRight"
        lateral_shift = -(1.0 - s) * 1.8
        lane_offset = -3.5 * (1.0 - s)
        noa_state = "EXECUTE_LANE_CHANGE"
        noa_status = "우측 주행 차선으로 복귀 중"
        noa_sev = "action"
        slow_d = -26.0 - (pt - 9.0) * 4.0
        slow_y = -3.5 * (1.0 - s)

      objects = [
          {
              "id": 301, "role": "lead1" if abs(slow_y) < 1.5 and slow_d > 0 else "right_lead",
              "kind": "truck", "source": "frontRadar" if slow_d >= 0 else "stockIcon",
              "dRel": _r2(slow_d), "yRel": _r2(slow_y), "vRel": _r2(-5.5),
              "yvRel": 0.0, "vAbsKph": _r2(80.0), "aRel": 0.0, "prob": 0.98,
          },
          {
              "id": 302, "role": "track", "kind": "car", "source": "frontRadar",
              "dRel": _r2(72.0 - pt * 1.2), "yRel": _r2(lane_offset + 3.5), "vRel": _r2(0.5),
              "yvRel": 0.0, "vAbsKph": _r2(101.8), "aRel": 0.0, "prob": 0.91,
          },
          {
              "id": 303, "role": "left_lead" if lane_offset > -1.7 else "track", "kind": "car", "source": "corner235",
              "dRel": _r2(46.0 + pt * 1.8), "yRel": _r2(lane_offset + 3.5), "vRel": _r2(2.2),
              "yvRel": 0.0, "vAbsKph": _r2(107.9), "aRel": 0.0, "prob": 0.93,
          },
      ]
      dist_to_turn = 1650.0

    elif phase == "exit_ramp":
      # Approaching Pangyo IC right exit with smooth decel 96 -> 58 km/h & curved exit arrow
      s = _clamp(pt / 12.0, 0.0, 1.0)
      dist_to_turn = max(60.0, 560.0 - pt * 42.0)
      v_kph = _lerp(94.0, 58.0, _smoothstep(s))
      a_ego = -0.75 if s < 0.9 else -0.1
      curvature = -0.0024 * _smoothstep(_clamp((pt - 3.0) / 8.0, 0.0, 1.0))  # curving right onto ramp
      turn_type = "exit_right"
      tbt_text = "판교IC 방면 오른쪽 고속도로 출구"
      road_name = "경부고속도로 → 판교IC"
      right_blinker = pt >= 2.0
      if 2.0 <= pt < 3.5:
        lc_state = "preLaneChange"
        lc_dir = "right"
        noa_state = "PRE_BLINK_CHECK"
        noa_status = f"출구 {int(dist_to_turn)}m 앞 · 우측 이동 준비"
        noa_alert1 = "우측 차선변경 준비"
        noa_alert2 = f"출구 {int(dist_to_turn)}m 앞 · 안전 확인 완료"
        noa_sev = "action"
      elif 3.5 <= pt < 6.5:
        p_lc = _smoothstep((pt - 3.5) / 3.0)
        lc_state = "laneChangeStarting" if p_lc < 0.75 else "laneChangeFinishing"
        lc_dir = "right"
        desire = "laneChangeRight"
        lateral_shift = -(1.0 - p_lc) * 1.4
        noa_state = "EXECUTE_LANE_CHANGE"
        noa_status = "우측 진출 차로 이동 중"
        noa_sev = "action"
      else:
        noa_state = "RAMP_DECEL_EXIT"
        noa_status = f"출구 램프 접근 · {int(v_kph)}km/h 스무스 감속"
        noa_v_target = max(58.0, v_kph)
        noa_speed_lim = True
        noa_sev = "caution"

      lane_styles = ["solid", "dashed", "dashed" if pt < 7.0 else "solid", "solid"]
      right_line_code = 10 if pt < 7.0 else 11
      cam_active = dist_to_turn > 120.0
      cam_type = "speed" if cam_active else "none"
      cam_limit = 80 if cam_active else 0
      cam_dist = max(40.0, dist_to_turn - 60.0) if cam_active else 0.0
      cam_label = "구간·램프 과속단속 80km/h" if cam_active else ""
      curve_active = pt >= 4.0
      curve_spd = 58.0 if curve_active else 0.0
      curve_ramp = curve_active
      lane_guidance = {
          "present": True,
          "count": 3,
          "currentLane": 2 if pt < 5.0 else 3,
          "available": [3],
          "distanceM": int(dist_to_turn),
      }

      def _cy_e(d: float, lat: float) -> float:
        return lat + 0.5 * curvature * d * d

      objects = [
          {
              "id": 401, "role": "lead1", "kind": "car", "source": "frontRadar",
              "dRel": _r2(28.0 - 4.0 * s), "yRel": _r2(_cy_e(26.0, 0.0)), "vRel": _r2(-1.2),
              "yvRel": 0.0, "vAbsKph": _r2(max(52.0, v_kph - 4.0)), "aRel": _r2(-0.5), "prob": 0.99,
          },
          {
              "id": 402, "role": "left_lead", "kind": "car", "source": "corner235",
              "dRel": _r2(18.0 + pt * 2.5), "yRel": _r2(_cy_e(22.0, 3.5)), "vRel": _r2(4.5),
              "yvRel": 0.0, "vAbsKph": _r2(v_kph + 16.0), "aRel": 0.0, "prob": 0.94,
          },
          {
              "id": 403, "role": "icon", "kind": "car", "source": "stockIcon",
              "dRel": _r2(-9.2), "yRel": _r2(3.4), "vRel": _r2(3.0),
              "yvRel": 0.0, "vAbsKph": _r2(v_kph + 11.0), "aRel": 0.0, "prob": 0.88,
          },
      ]
      left_bsd = True

    else:  # city
      road_name = "분당내곡로"
      road_limit = 60
      v_cruise_kph = 60.0
      turn_type = "left"
      tbt_text = "판교역 사거리 좌회전"
      dist_to_turn = max(18.0, 140.0 - pt * 13.0)
      noa_mode = "CITY_NOD"
      noa_badge = "시내·국도 NOD"
      lane_styles = ["yellow_solid", "yellow_solid", "dashed", "solid"]
      left_line_code = 21

      if pt < 4.5:
        # Decel to red light stop
        s = _smoothstep(pt / 4.5)
        v_kph = _lerp(48.0, 0.0, s)
        a_ego = -1.6 if v_kph > 2.0 else 0.0
        traffic_state = 1  # red
        traffic_sig = {
            "visible": True,
            "distanceM": int(dist_to_turn),
            "redOn": True,
            "redRemainSec": max(1, int(math.ceil(4.5 - pt))),
            "greenOn": False,
            "greenRemainSec": 0,
        }
        lane_guidance = {
            "present": True,
            "count": 3,
            "currentLane": 1,
            "available": [1],
            "distanceM": int(dist_to_turn),
        }
        left_blinker = True
        noa_state = "SAFETY_HOLD_DECEL"
        noa_status = "신호등 빨간불 자동 정지"
        noa_v_target = 0.0
        noa_speed_lim = True
        noa_sev = "caution"
      elif pt < 6.2:
        v_kph = 0.0
        traffic_state = 3  # left green arrow!
        left_blinker = True
        noa_state = "CITY_TURN_EXEC"
        noa_status = "좌회전 신호 점등 · 출발 준비"
        noa_v_target = 22.0
        noa_speed_lim = True
        noa_sev = "action"
      else:
        s = _smoothstep((pt - 6.2) / 3.8)
        v_kph = _lerp(0.0, 26.0, s)
        a_ego = 1.2
        traffic_state = 3
        left_blinker = True
        curvature = 0.012 * s
        desire = "turnLeft"
        noa_state = "CITY_TURN_EXEC"
        noa_status = "교차로 좌회전 진입"
        noa_v_target = 22.0
        noa_speed_lim = True
        noa_sev = "action"

      cam_active = True
      cam_type = "signal"
      cam_limit = 60
      cam_dist = dist_to_turn
      cam_label = "신호·과속 단속 60km/h"

      objects = [
          {
              "id": 501, "role": "lead1", "kind": "car", "source": "frontRadar",
              "dRel": _r2(max(6.5, 14.0 - pt * 0.6)), "yRel": _r2(0.05), "vRel": _r2(-0.5 if v_kph > 0 else 0.0),
              "yvRel": 0.0, "vAbsKph": _r2(max(0.0, v_kph - 1.5)), "aRel": 0.0, "prob": 0.99,
          },
          {
              "id": 502, "role": "right_lead", "kind": "car", "source": "corner235",
              "dRel": _r2(11.5), "yRel": _r2(-3.5), "vRel": 0.0,
              "yvRel": 0.0, "vAbsKph": _r2(v_kph), "aRel": 0.0, "prob": 0.96,
          },
          {
              "id": 503, "role": "track", "kind": "motorcycle", "source": "corner235",
              "dRel": _r2(19.0), "yRel": _r2(-6.8), "vRel": _r2(1.0),
              "yvRel": 0.0, "vAbsKph": _r2(v_kph + 3.6), "aRel": 0.0, "prob": 0.85,
          },
      ]

    # Compute smooth polynomial road curves (+Y = left!)
    xs = SAMPLE_X
    steer_deg = _clamp(curvature * 14000.0 + lateral_shift * 4.0, -90.0, 90.0)
    path_y = [_r2(0.5 * curvature * x * x + lateral_shift * _smoothstep(x / 35.0)) for x in xs]

    lane_bases = [5.25 + lane_offset, 1.75 + lane_offset, -1.75 + lane_offset, -5.25 + lane_offset]
    lane_probs = [0.76, 0.97, 0.96, 0.82]
    lanes = [
        {
            "y": [_r2(base + 0.5 * curvature * x * x) for x in xs],
            "prob": prob,
            "style": style,
        }
        for base, prob, style in zip(lane_bases, lane_probs, lane_styles)
    ]
    road_edges = [
        {"y": [_r2(6.0 + lane_offset + 0.5 * curvature * x * x) for x in xs], "std": 0.25},
        {"y": [_r2(-6.0 + lane_offset + 0.5 * curvature * x * x) for x in xs], "std": 0.28},
    ]

    v_ms = v_kph / 3.6
    return {
        "v": 1,
        "seq": self.seq,
        "tsMs": int(time.time() * 1000),
        "source": "mock",
        "ego": {
            "vEgoMs": _r2(v_ms),
            "vEgoKph": _r2(v_kph),
            "vCruiseKph": _r2(v_cruise_kph),
            "steerAngleDeg": _r2(steer_deg),
            "aEgoMs2": _r2(a_ego),
            "gasPressed": False,
            "brakePressed": a_ego < -1.0,
            "gear": "D",
            "leftBlinker": left_blinker,
            "rightBlinker": right_blinker,
            "leftBlindspot": left_bsd,
            "rightBlindspot": right_bsd,
            "leftLaneLine": left_line_code,
            "rightLaneLine": right_line_code,
            "gapLevel": gap_level,
        },
        "control": {
            "enabled": True,
            "active": True,
            "latActive": True,
            "longActive": True,
            "experimentalMode": False,
            "state": "enabled",
            "laneChangeState": lc_state,
            "laneChangeDir": lc_dir,
            "desire": desire,
            "lead2PreDecel": lead2_pre_decel,
        },
        "noa": {
            "active": True,
            "mode": noa_mode,
            "state": noa_state,
            "dryRun": False,
            "badgeText": noa_badge,
            "statusText": noa_status,
            "vTargetKph": _r2(noa_v_target),
            "speedLimitActive": noa_speed_lim,
            "alertText1": noa_alert1,
            "alertText2": noa_alert2,
            "severity": noa_sev,
        },
        "model": {
            "x": xs,
            "pathY": path_y,
            "lanes": lanes,
            "roadEdges": road_edges,
        },
        "objects": objects,
        "navi": {
            "active": True,
            "source": navi_source,
            "turnType": turn_type,
            "distToTurnM": _r2(dist_to_turn),
            "roadName": road_name,
            "tbtText": tbt_text,
            "roadLimitKph": road_limit,
            "etaSec": eta_sec,
            "remainDistM": remain_dist,
            "trafficState": traffic_state,
            "camera": {
                "active": cam_active,
                "type": cam_type,
                "limitKph": cam_limit,
                "distM": _r2(cam_dist),
                "label": cam_label,
            },
            "curve": {
                "active": curve_active,
                "speedKph": _r2(curve_spd),
                "isRamp": curve_ramp,
            },
            "laneGuidance": lane_guidance,
            "trafficSignal": traffic_sig,
        },
    }


def _encode_ws_frame(opcode: int, payload: bytes) -> bytes:
  header = bytearray([0x80 | (opcode & 0x0F)])
  length = len(payload)
  if length < 126:
    header.append(length)
  elif length < 65536:
    header.append(126)
    header.extend(struct.pack("!H", length))
  else:
    header.append(127)
    header.extend(struct.pack("!Q", length))
  return bytes(header) + payload


async def _read_ws_frame(reader: asyncio.StreamReader) -> Optional[Tuple[int, bytes]]:
  try:
    hdr = await reader.readexactly(2)
  except (asyncio.IncompleteReadError, ConnectionError):
    return None
  opcode = hdr[0] & 0x0F
  masked = bool(hdr[1] & 0x80)
  length = hdr[1] & 0x7F
  if length == 126:
    length = struct.unpack("!H", await reader.readexactly(2))[0]
  elif length == 127:
    length = struct.unpack("!Q", await reader.readexactly(8))[0]
  mask_key = await reader.readexactly(4) if masked else b""
  data = bytearray(await reader.readexactly(length))
  if masked:
    for i in range(length):
      data[i] ^= mask_key[i & 3]
  return opcode, bytes(data)


def load_replay_frames(path: pathlib.Path) -> List[Dict[str, Any]]:
  frames: List[Dict[str, Any]] = []
  with open(path, "r", encoding="utf-8") as f:
    for line in f:
      line = line.strip()
      if line:
        frames.append(json.loads(line))
  if not frames:
    raise ValueError(f"Replay file contains no frames: {path}")
  return frames


class ReplayGenerator:
  """Loops a recorded hud_telemetry_v1 JSONL segment at live 20Hz."""

  def __init__(self, frames: List[Dict[str, Any]], hz: float = 20.0) -> None:
    self.frames = frames
    self.hz = max(1.0, hz)
    self.scenario = "replay"
    self.seq = 0
    self.start_mono = time.monotonic()

  def build_frame(self, now_s: Optional[float] = None) -> Dict[str, Any]:
    now = time.monotonic() if now_s is None else now_s
    elapsed = max(0.0, now - self.start_mono)
    idx = int(elapsed * self.hz) % len(self.frames)
    self.seq += 1
    fr = copy.copy(self.frames[idx])
    fr["seq"] = self.seq
    fr["tsMs"] = int(time.time() * 1000)
    return fr


class MockHudWsServer:
  """Lightweight pure-stdlib asyncio WebSocket + HTTP health server."""

  def __init__(
      self,
      host: str = "0.0.0.0",
      port: int = 7720,
      hz: float = 20.0,
      scenario: str = "auto",
      replay_path: Optional[str] = None,
  ) -> None:
    self.host = host
    self.port = port
    self.hz = hz
    self.default_scenario = scenario
    self.replay_path = replay_path
    self._replay_frames: Optional[List[Dict[str, Any]]] = (
        load_replay_frames(pathlib.Path(replay_path)) if replay_path else None
    )
    self._clients: Set[Tuple[asyncio.StreamWriter, Any]] = set()
    self._server: Optional[asyncio.AbstractServer] = None
    self._broadcast_task: Optional[asyncio.Task] = None

  async def _handle_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
    peer = writer.get_extra_info("peername")
    try:
      raw_req = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=5.0)
    except Exception:
      writer.close()
      return

    lines = raw_req.decode("utf-8", errors="ignore").split("\r\n")
    if not lines:
      writer.close()
      return
    parts = lines[0].split(" ")
    path_raw = parts[1] if len(parts) >= 2 else "/"
    parsed = urlparse(path_raw)
    headers: Dict[str, str] = {}
    for line in lines[1:]:
      if ":" in line:
        k, v = line.split(":", 1)
        headers[k.strip().lower()] = v.strip()

    # Plain HTTP health endpoint
    if headers.get("upgrade", "").lower() != "websocket":
      body = json.dumps({
          "ok": True,
          "service": "carrot-hud-mock",
          "protocolVersion": 1,
          "hz": self.hz,
          "mode": "replay" if self._replay_frames else "mock",
          "replayFrames": len(self._replay_frames) if self._replay_frames else 0,
          "clients": len(self._clients),
          "wsPath": "/ws/hud",
      }).encode("utf-8")
      resp = (
          b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
          + f"Content-Length: {len(body)}\r\nConnection: close\r\n\r\n".encode("ascii")
          + body
      )
      writer.write(resp)
      await writer.drain()
      writer.close()
      return

    ws_key = headers.get("sec-websocket-key")
    if not ws_key:
      writer.write(b"HTTP/1.1 400 Bad Request\r\n\r\n")
      await writer.drain()
      writer.close()
      return

    accept = base64.b64encode(hashlib.sha1((ws_key + WS_GUID).encode("ascii")).digest()).decode("ascii")
    handshake = (
        "HTTP/1.1 101 Switching Protocols\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
    ).encode("ascii")
    writer.write(handshake)
    await writer.drain()

    qs = parse_qs(parsed.query)
    scenario = qs.get("scenario", [self.default_scenario])[0]
    if self._replay_frames and scenario in (self.default_scenario, "replay"):
      gen: Any = ReplayGenerator(frames=self._replay_frames, hz=self.hz)
      mode_label = f"replay({len(self._replay_frames)}f)"
    else:
      gen = ScenarioGenerator(scenario=scenario)
      mode_label = scenario
    entry = (writer, gen)
    self._clients.add(entry)
    print(f"[MockHUD] Client connected: {peer} path={path_raw} mode={mode_label} (total={len(self._clients)})")

    try:
      while True:
        frame = await _read_ws_frame(reader)
        if frame is None:
          break
        opcode, payload = frame
        if opcode == 0x8:  # close
          writer.write(_encode_ws_frame(0x8, b""))
          await writer.drain()
          break
        if opcode == 0x9:  # ping -> pong (for Android RTT meter!)
          writer.write(_encode_ws_frame(0xA, payload))
          await writer.drain()
        elif opcode == 0x1:  # optional client command JSON, e.g. {"scenario":"exit_ramp"} or {"pingMs":...}
          try:
            cmd = json.loads(payload.decode("utf-8"))
            if isinstance(cmd, dict):
              if "scenario" in cmd and str(cmd["scenario"]) in ("auto", "highway", "overtake", "exit_ramp", "city"):
                gen.scenario = str(cmd["scenario"])
                gen.start_mono = time.monotonic()
              if "pingTs" in cmd:
                pong_msg = json.dumps({"pongTs": cmd["pingTs"], "serverTsMs": int(time.time() * 1000)}).encode("utf-8")
                writer.write(_encode_ws_frame(0x1, pong_msg))
                await writer.drain()
          except Exception:
            pass
    except Exception:
      pass
    finally:
      self._clients.discard(entry)
      try:
        writer.close()
      except Exception:
        pass
      print(f"[MockHUD] Client disconnected: {peer} (total={len(self._clients)})")

  async def _broadcast_loop(self) -> None:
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
        writer, gen = entry
        try:
          payload = json.dumps(gen.build_frame(t0), separators=(",", ":"), ensure_ascii=False).encode("utf-8")
          writer.write(_encode_ws_frame(0x1, payload))
          await writer.drain()
        except Exception:
          dead.append(entry)
      for entry in dead:
        self._clients.discard(entry)

  async def start(self) -> int:
    self._server = await asyncio.start_server(self._handle_client, self.host, self.port)
    actual_port = self._server.sockets[0].getsockname()[1]
    self.port = actual_port
    self._broadcast_task = asyncio.create_task(self._broadcast_loop())
    return actual_port

  async def stop(self) -> None:
    if self._broadcast_task:
      self._broadcast_task.cancel()
      try:
        await self._broadcast_task
      except asyncio.CancelledError:
        pass
    for writer, _ in list(self._clients):
      try:
        writer.close()
      except Exception:
        pass
    self._clients.clear()
    if self._server:
      self._server.close()
      await self._server.wait_closed()


async def _run_cli(args: argparse.Namespace) -> None:
  srv = MockHudWsServer(
      host=args.host,
      port=args.port,
      hz=args.hz,
      scenario=args.scenario,
      replay_path=args.replay,
  )
  port = await srv.start()
  mode_desc = f"replay={args.replay} ({len(srv._replay_frames or [])} frames)" if args.replay else f"scenario={args.scenario}"
  print(f"CarrotHUD 3D Mock WebSocket Server listening on ws://{args.host}:{port}/ws/hud @ {args.hz:.0f}Hz ({mode_desc})")
  print(f"Health check: http://127.0.0.1:{port}/health  (Press Ctrl+C to stop)")
  try:
    await asyncio.Future()
  except asyncio.CancelledError:
    pass
  finally:
    await srv.stop()


def main() -> None:
  parser = argparse.ArgumentParser(description="CarrotHUD 3D 20Hz Mock WebSocket Server")
  parser.add_argument("--host", default="0.0.0.0")
  parser.add_argument("--port", type=int, default=7720)
  parser.add_argument("--hz", type=float, default=20.0)
  parser.add_argument("--scenario", default="auto", choices=["auto", "highway", "overtake", "exit_ramp", "city"])
  parser.add_argument("--replay", default=None, help="Path to hud_telemetry_v1 JSONL log to replay at 20Hz")
  args = parser.parse_args()
  try:
    asyncio.run(_run_cli(args))
  except KeyboardInterrupt:
    print("\n[MockHUD] Stopped.")


if __name__ == "__main__":
  main()
