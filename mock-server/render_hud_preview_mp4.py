#!/usr/bin/env python3
"""Render a 1280x720 20fps Tesla-FSD / CarrotPilot 3D Bird's-Eye View HUD preview MP4
directly from a hud_telemetry_v1 JSONL recording (e.g. real 1-minute K8 PE log).

Design rules (aligned 1:1 with Android BirdEyeGlRenderer.kt):
  1. Navigation route carpet painted directly ON the guided driving/exit lane(s).
  2. Same-direction carriageway ONLY — oncoming/opposite-direction lanes & cars omitted.
  3. Clean sculpted 3D vehicle models — ZERO 3D wireframe cubes around vehicles.
  4. Distance & speed callouts ONLY for ego's current lane: Lead1 (앞차) & Lead2 (앞의 앞차).
"""
from __future__ import annotations

import argparse
import json
import math
import pathlib
import subprocess
import time
from typing import Any, Dict, List, Optional, Tuple

import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont

W, H = 1280, 720
FPS = 20

EYE = np.array([0.0, 12.5, 19.5], dtype=np.float64)
TARGET = np.array([0.0, 0.0, -10.0], dtype=np.float64)
UP = np.array([0.0, 1.0, 0.0], dtype=np.float64)
FOV_Y_DEG = 50.0


def _build_camera_basis() -> Tuple[np.ndarray, np.ndarray, np.ndarray, float, float]:
  fwd = TARGET - EYE
  fwd /= np.linalg.norm(fwd)
  right = np.cross(fwd, UP)
  right /= np.linalg.norm(right)
  up = np.cross(right, fwd)
  fy = (H * 0.5) / math.tan(math.radians(FOV_Y_DEG * 0.5))
  return right, up, fwd, fy, fy


CAM_RIGHT, CAM_UP, CAM_FWD, CAM_FX, CAM_FY = _build_camera_basis()


def project_pt(x_car: float, y_car: float, z_car: float = 0.0) -> Optional[Tuple[float, float, float]]:
  """Project HUD JSON v1 point (+X forward, +Y left, +Z up) -> (sx, sy, depth)."""
  dx = (-y_car) - EYE[0]
  dy = z_car - EYE[1]
  dz = (-x_car) - EYE[2]
  cx = dx * CAM_RIGHT[0] + dy * CAM_RIGHT[1] + dz * CAM_RIGHT[2]
  cy = dx * CAM_UP[0] + dy * CAM_UP[1] + dz * CAM_UP[2]
  cz = dx * CAM_FWD[0] + dy * CAM_FWD[1] + dz * CAM_FWD[2]
  if cz < 0.8:
    return None
  sx = W * 0.5 + (cx / cz) * CAM_FX
  sy = H * 0.5 - (cy / cz) * CAM_FY
  return sx, sy, cz


def _fog_factor(x_car: float) -> float:
  if x_car <= 30.0:
    return 1.0
  t = (x_car - 30.0) / 78.0
  return max(0.08, min(1.0, 1.0 - t * t * 0.86))


def _load_fonts() -> Dict[str, ImageFont.FreeTypeFont]:
  bd = r"C:\Windows\Fonts\malgunbd.ttf"
  rg = r"C:\Windows\Fonts\malgun.ttf"
  return {
      "status": ImageFont.truetype(rg, 15),
      "brand": ImageFont.truetype(bd, 21),
      "tbt_dist": ImageFont.truetype(bd, 30),
      "tbt_sub": ImageFont.truetype(rg, 16),
      "tbt_small": ImageFont.truetype(rg, 14),
      "tbt_badge": ImageFont.truetype(bd, 13),
      "cam": ImageFont.truetype(bd, 15),
      "callout_role": ImageFont.truetype(bd, 13),
      "callout_val": ImageFont.truetype(bd, 14),
      "callout": ImageFont.truetype(rg, 13),
      "callout_b": ImageFont.truetype(bd, 13),
      "ego_pill": ImageFont.truetype(bd, 14),
      "spd_big": ImageFont.truetype(bd, 40),
      "spd_unit": ImageFont.truetype(rg, 14),
      "lim": ImageFont.truetype(bd, 20),
      "gauge": ImageFont.truetype(rg, 11),
      "footer": ImageFont.truetype(rg, 12),
  }


def _make_background() -> Image.Image:
  yy = np.linspace(0.0, 1.0, H, dtype=np.float32)[:, None]
  xx = np.linspace(-1.0, 1.0, W, dtype=np.float32)[None, :]
  r = 9.0 + 11.0 * (yy ** 1.15)
  g = 12.0 + 13.0 * (yy ** 1.15)
  b = 17.0 + 18.0 * (yy ** 1.15)
  dist2 = (xx * 1.45) ** 2 + ((yy - 0.67) * 2.1) ** 2
  glow = np.exp(-dist2 * 3.8)
  r = r + glow * 4.0
  g = g + glow * 14.0
  b = b + glow * 22.0
  vig = np.clip(1.0 - 0.25 * (xx ** 2) * (1.0 - 0.5 * yy), 0.72, 1.0)
  rgb = np.stack(
      [np.clip(r * vig, 0, 255), np.clip(g * vig, 0, 255), np.clip(b * vig, 0, 255)],
      axis=-1,
  ).astype(np.uint8)
  return Image.fromarray(rgb, mode="RGB").convert("RGBA")


def _make_headlight_layer() -> Image.Image:
  layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
  d = ImageDraw.Draw(layer, "RGBA")
  cx, cy, hl, hw = 0.0, 0.0, 2.35, 0.96
  for sgn in (1.0, -1.0):
    p_lamp = project_pt(cx + hl * 0.92, cy + sgn * hw * 0.62, 0.48)
    p_far_out = project_pt(cx + hl + 11.0, cy + sgn * (hw + 3.4), 0.06)
    p_far_in = project_pt(cx + hl + 12.0, cy + sgn * 0.05, 0.06)
    if p_lamp and p_far_out and p_far_in:
      d.polygon([(p_lamp[0], p_lamp[1]), (p_far_out[0], p_far_out[1]), (p_far_in[0], p_far_in[1])], fill=(46, 232, 188, 72))
    p_mid_out = project_pt(cx + hl + 5.5, cy + sgn * (hw + 1.5), 0.14)
    p_mid_in = project_pt(cx + hl + 6.0, cy + sgn * 0.18, 0.14)
    if p_lamp and p_mid_out and p_mid_in:
      d.polygon([(p_lamp[0], p_lamp[1]), (p_mid_out[0], p_mid_out[1]), (p_mid_in[0], p_mid_in[1])], fill=(82, 248, 224, 96))
  blurred = layer.filter(ImageFilter.GaussianBlur(radius=14))
  arr = np.array(blurred, dtype=np.float32)
  yy = np.linspace(0.0, 1.0, H, dtype=np.float32)[:, None]
  fade = np.clip((yy - 0.36) / 0.24, 0.0, 1.0)
  arr[:, :, 3] = arr[:, :, 3] * fade * 0.85
  return Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8), mode="RGBA")


def _interp_y(xs: List[float], ys: List[float], x_q: float) -> float:
  if x_q <= xs[0]:
    if x_q < xs[0] and len(xs) >= 2:
      dy = (ys[1] - ys[0]) / max(0.5, xs[1] - xs[0])
      return ys[0] + dy * (x_q - xs[0])
    return ys[0]
  if x_q >= xs[-1]:
    return ys[-1]
  for i in range(len(xs) - 1):
    if xs[i] <= x_q <= xs[i + 1]:
      t = (x_q - xs[i]) / max(1e-5, xs[i + 1] - xs[i])
      return ys[i] + (ys[i + 1] - ys[i]) * t
  return ys[-1]


def _draw_quad_3d(
    draw: ImageDraw.ImageDraw,
    p0: Tuple[float, float, float],
    p1: Tuple[float, float, float],
    p2: Tuple[float, float, float],
    p3: Tuple[float, float, float],
    fill: Tuple[int, int, int, int],
) -> None:
  q0 = project_pt(*p0)
  q1 = project_pt(*p1)
  q2 = project_pt(*p2)
  q3 = project_pt(*p3)
  if q0 and q1 and q2 and q3:
    draw.polygon([(q0[0], q0[1]), (q1[0], q1[1]), (q2[0], q2[1]), (q3[0], q3[1])], fill=fill)


def _same_dir_bounds(
    xs: List[float],
    path_y: List[float],
    lanes_y: List[List[float]],
    lanes_prob: List[float],
    lane_styles: List[str],
    edges_y: List[List[float]],
    x_q: float,
    has_right_exit: bool,
) -> Tuple[float, float]:
  """Return (left_limit_y, right_limit_y) strictly for OUR direction of travel."""
  xc = max(0.0, x_q)
  py = _interp_y(xs, path_y, xc)
  y_l1 = _interp_y(xs, lanes_y[1], x_q)
  y_l2 = _interp_y(xs, lanes_y[2], x_q)

  # Left boundary: stop at yellow center divider if present; otherwise clamp to our leftmost same-dir lane
  if "yellow" in lane_styles[1]:
    left_lim = y_l1 + 0.18
  else:
    if lanes_prob[0] >= 0.16:
      base_l = _interp_y(xs, lanes_y[0], x_q) + 0.45
    else:
      base_l = y_l1 + 3.35
    edge_l = _interp_y(xs, edges_y[0], xc)
    left_lim = min(base_l, edge_l, py + 5.55)

  # Right boundary: expand neatly if right exit lane is open/guided
  if lanes_prob[3] >= 0.18:
    base_r = _interp_y(xs, lanes_y[3], x_q) - 0.55
  elif has_right_exit:
    base_r = y_l2 - 3.65
  else:
    base_r = y_l2 - 0.85
  edge_r = _interp_y(xs, edges_y[1], xc)
  right_lim = max(min(base_r, edge_r), py - 6.8)
  return left_lim, right_lim


def _draw_road_surface(
    draw: ImageDraw.ImageDraw,
    xs: List[float],
    path_y: List[float],
    lanes_y: List[List[float]],
    lanes_prob: List[float],
    lane_styles: List[str],
    edges_y: List[List[float]],
    scroll_m: float,
    has_right_exit: bool,
) -> None:
  samples = [-12.0, -6.0, 0.0, 4.0, 9.0, 15.0, 22.0, 32.0, 44.0, 58.0, 74.0, 94.0]
  for i in range(len(samples) - 1):
    x0, x1 = samples[i], samples[i + 1]
    ly0, ry0 = _same_dir_bounds(xs, path_y, lanes_y, lanes_prob, lane_styles, edges_y, x0, has_right_exit)
    ly1, ry1 = _same_dir_bounds(xs, path_y, lanes_y, lanes_prob, lane_styles, edges_y, x1, has_right_exit)
    fog = _fog_factor(max(0.0, x0))
    a = int(142 * fog)
    _draw_quad_3d(
        draw,
        (x0, ly0, 0.0), (x0, ry0, 0.0), (x1, ry1, 0.0), (x1, ly1, 0.0),
        fill=(22, 28, 39, a),
    )

  # Subtle scrolling distance ticks clamped strictly to same-direction asphalt
  step = 10.0
  x_tick = -(scroll_m % step)
  while x_tick < 90.0:
    if x_tick > -9.0:
      ly, ry = _same_dir_bounds(xs, path_y, lanes_y, lanes_prob, lane_styles, edges_y, x_tick, has_right_exit)
      p0 = project_pt(x_tick, ly, 0.01)
      p1 = project_pt(x_tick, ry, 0.01)
      if p0 and p1:
        a = int(20 * _fog_factor(max(0.0, x_tick)))
        if a >= 3:
          draw.line([(p0[0], p0[1]), (p1[0], p1[1])], fill=(88, 114, 150, a), width=1)
    x_tick += step


def _draw_navi_route_on_lane(
    draw_carpet: ImageDraw.ImageDraw,
    draw_guides: ImageDraw.ImageDraw,
    xs: List[float],
    lanes_y: List[List[float]],
    lanes_prob: List[float],
    lane_styles: List[str],
    turn_type: str,
    dist_m: float,
    scroll_m: float,
    t_sec: float,
) -> None:
  """Paint the glowing navigation route carpet directly ON the recommended lane(s)."""
  is_right_branch = turn_type in ("exit_right", "right", "slight_right") and dist_m <= 580.0
  is_left_branch = turn_type in ("exit_left", "left", "slight_left") and dist_m <= 580.0 and ("yellow" not in lane_styles[1])
  pulse = 0.88 + 0.12 * math.sin(t_sec * 3.2)
  margin = 0.24

  # 1. Ego lane glowing navigation route carpet (fills cleanly between lanes[1] & lanes[2])
  samples = [-4.0, 0.0, 3.0, 7.0, 12.0, 18.0, 25.0, 34.0, 44.0, 56.0, 70.0, 86.0, 98.0]
  for i in range(len(samples) - 1):
    x0, x1 = samples[i], samples[i + 1]
    l0 = _interp_y(xs, lanes_y[1], x0) - margin
    r0 = _interp_y(xs, lanes_y[2], x0) + margin
    l1 = _interp_y(xs, lanes_y[1], x1) - margin
    r1 = _interp_y(xs, lanes_y[2], x1) + margin
    if l0 <= r0 or l1 <= r1:
      continue
    fog = _fog_factor(max(0.0, x0))
    # When branching into right/left exit lane, fade the straight-ahead part smoothly past 22m
    if is_right_branch or is_left_branch:
      branch_fade = max(0.28, 1.0 - max(0.0, (x0 - 20.0) / 36.0))
    else:
      branch_fade = 1.0
    a = int(58 * fog * branch_fade * pulse)
    if a >= 4:
      _draw_quad_3d(
          draw_carpet,
          (x0, l0, 0.015), (x0, r0, 0.015), (x1, r1, 0.015), (x1, l1, 0.015),
          fill=(20, 138, 255, a),
      )

  # 2. Target exit / turn lane glowing navigation carpet (right exit lane or left turn lane!)
  if is_right_branch:
    # Smoothly illuminate the right exit lane with fine 3m gradient steps (zero edge banding!)
    r_samples = [float(x) for x in range(8, 100, 3)]
    for i in range(len(r_samples) - 1):
      x0, x1 = r_samples[i], r_samples[i + 1]
      in0 = _interp_y(xs, lanes_y[2], x0) - margin
      in1 = _interp_y(xs, lanes_y[2], x1) - margin
      if lanes_prob[3] >= 0.22:
        out0 = _interp_y(xs, lanes_y[3], x0) + margin
        out1 = _interp_y(xs, lanes_y[3], x1) + margin
      else:
        taper0 = min(3.35, 2.2 + max(0.0, x0 - 8.0) * 0.045)
        taper1 = min(3.35, 2.2 + max(0.0, x1 - 8.0) * 0.045)
        out0 = _interp_y(xs, lanes_y[2], x0) - taper0 + margin
        out1 = _interp_y(xs, lanes_y[2], x1) - taper1 + margin
      ramp_in = min(1.0, max(0.0, (x0 - 8.0) / 16.0)) ** 1.4
      fog = _fog_factor(x0)
      a = int(86 * fog * ramp_in * pulse)
      if a >= 4:
        _draw_quad_3d(
            draw_carpet,
            (x0, in0, 0.018), (x0, out0, 0.018), (x1, out1, 0.018), (x1, in1, 0.018),
            fill=(26, 168, 255, a),
        )
        _draw_quad_3d(
            draw_guides,
            (x0, out0 + 0.14, 0.022), (x0, out0 - 0.14, 0.022),
            (x1, out1 - 0.14, 0.022), (x1, out1 + 0.14, 0.022),
            fill=(78, 212, 255, int(175 * fog * ramp_in * pulse)),
        )

    # Marching glowing chevrons painted directly INSIDE the right exit lane!
    phase = (scroll_m * 0.50) % 12.0
    for base_x in (16.0, 28.0, 42.0, 58.0):
      ax = base_x + phase * 0.65
      if ax < 16.0 or ax > 66.0:
        continue
      y_r2 = _interp_y(xs, lanes_y[2], ax)
      y_out = _interp_y(xs, lanes_y[3], ax) if lanes_prob[3] >= 0.22 else (y_r2 - 3.2)
      yc = (y_r2 + y_out) * 0.5
      y_r2_t = _interp_y(xs, lanes_y[2], ax + 3.2)
      y_out_t = _interp_y(xs, lanes_y[3], ax + 3.2) if lanes_prob[3] >= 0.22 else (y_r2_t - 3.2)
      yt = (y_r2_t + y_out_t) * 0.5
      fog = _fog_factor(ax)
      pts_3d = [
          (ax - 0.6, yc + 0.85, 0.04),
          (ax + 2.2, yt, 0.04),
          (ax - 0.6, yc - 0.85, 0.04),
          (ax - 1.5, yc - 0.85, 0.04),
          (ax + 1.1, yt, 0.04),
          (ax - 1.5, yc + 0.85, 0.04),
      ]
      proj = [project_pt(*p) for p in pts_3d]
      if all(proj):
        draw_guides.polygon([(p[0], p[1]) for p in proj], fill=(116, 226, 255, int(195 * fog * pulse)))


def _draw_line_strip_3d(
    draw: ImageDraw.ImageDraw,
    xs: List[float],
    ys: List[float],
    width_m: float,
    color: Tuple[int, int, int],
    base_alpha: int,
    dashed: bool = False,
    scroll_m: float = 0.0,
) -> None:
  samples = [float(x) for x in range(-10, 100, 2)]
  hw = width_m * 0.5
  for i in range(len(samples) - 1):
    x0, x1 = samples[i], samples[i + 1]
    if dashed:
      phase = (x0 + scroll_m) % 9.0
      if phase > 4.2:
        continue
    y0 = _interp_y(xs, ys, x0)
    y1 = _interp_y(xs, ys, x1)
    fog = _fog_factor(max(0.0, x0))
    a = int(base_alpha * fog)
    if a < 5:
      continue
    _draw_quad_3d(
        draw,
        (x0, y0 + hw, 0.025), (x0, y0 - hw, 0.025),
        (x1, y1 - hw, 0.025), (x1, y1 + hw, 0.025),
        fill=(color[0], color[1], color[2], a),
    )


def _draw_path_ribbon_and_chevrons(
    draw_bloom: ImageDraw.ImageDraw,
    draw_core: ImageDraw.ImageDraw,
    xs: List[float],
    path_y: List[float],
    engaged: bool,
    lat_active: bool,
    exit_caution: bool,
    scroll_m: float,
) -> None:
  if not (engaged or lat_active):
    return
  samples = [2.2, 4.5, 7.5, 11.0, 15.0, 20.0, 26.0, 33.0, 42.0, 52.0, 64.0, 78.0, 94.0]
  for i in range(len(samples) - 1):
    x0, x1 = samples[i], samples[i + 1]
    y0 = _interp_y(xs, path_y, x0)
    y1 = _interp_y(xs, path_y, x1)
    fog = _fog_factor(x0)
    t_warm = max(0.0, min(1.0, (x0 - 15.0) / 34.0)) if exit_caution else 0.0
    r = int(34 * (1.0 - t_warm) + 255 * t_warm)
    g = int(172 * (1.0 - t_warm) + 146 * t_warm)
    b = int(255 * (1.0 - t_warm) + 56 * t_warm)
    w0 = 0.72 * (1.0 - 0.14 * (x0 / 100.0))
    w1 = 0.72 * (1.0 - 0.14 * (x1 / 100.0))
    _draw_quad_3d(
        draw_bloom,
        (x0, y0 + w0 * 1.25, 0.032), (x0, y0 - w0 * 1.25, 0.032),
        (x1, y1 - w1 * 1.25, 0.032), (x1, y1 + w1 * 1.25, 0.032),
        fill=(r, g, b, int(36 * fog)),
    )
    _draw_quad_3d(
        draw_core,
        (x0, y0 + w0 * 0.34, 0.038), (x0, y0 - w0 * 0.34, 0.038),
        (x1, y1 - w1 * 0.34, 0.038), (x1, y1 + w1 * 0.34, 0.038),
        fill=(min(255, r + 42), min(255, g + 30), min(255, b + 15), int(105 * fog)),
    )

  # Clean forward arrows along guided path
  phase = (scroll_m * 0.55) % 10.0
  for base_x in (4.8, 15.0, 27.0, 41.0):
    ax = base_x + phase * 0.65
    if ax < 4.8 or ax > 52.0:
      continue
    yc = _interp_y(xs, path_y, ax)
    yt = _interp_y(xs, path_y, ax + 3.4)
    fog = _fog_factor(ax)
    is_orange = exit_caution and ax >= 13.5
    col = (255, 148, 56, int(220 * fog)) if is_orange else (62, 194, 255, int(220 * fog))
    pts_3d = [
        (ax - 1.0, yc + 0.25, 0.048),
        (ax + 1.0, yt + 0.25, 0.048),
        (ax + 1.0, yt + 0.80, 0.048),
        (ax + 3.2, yt, 0.048),
        (ax + 1.0, yt - 0.80, 0.048),
        (ax + 1.0, yt - 0.25, 0.048),
        (ax - 1.0, yc - 0.25, 0.048),
    ]
    proj = [project_pt(*p) for p in pts_3d]
    if all(proj):
      draw_core.polygon([(p[0], p[1]) for p in proj], fill=col)


def _draw_curved_exit_arrow(
    draw_bloom: ImageDraw.ImageDraw,
    draw_core: ImageDraw.ImageDraw,
    xs: List[float],
    path_y: List[float],
    turn_type: str,
    dist_m: float,
    t_sec: float,
) -> None:
  if turn_type not in ("exit_right", "exit_left", "right", "left"):
    return
  if dist_m > 580.0:
    return
  sign = -1.0 if "right" in turn_type else 1.0
  pulse = 0.84 + 0.16 * math.sin(t_sec * 4.0)
  start_x = 9.5 if dist_m <= 220.0 else 13.5
  n_seg = 18
  center_pts = []
  for i in range(n_seg + 1):
    u = i / n_seg
    x = start_x + u * 23.0
    # Smoothly guide right into the center of the highlighted exit lane (-3.3m)
    y = _interp_y(xs, path_y, x) + sign * (3.7 * (u ** 1.85))
    center_pts.append((x, y))

  def _ribbon_poly(half_w: float) -> Optional[List[Tuple[float, float]]]:
    left_rail, right_rail = [], []
    for i, (xc, yc) in enumerate(center_pts):
      if i < n_seg:
        dx, dy = center_pts[i + 1][0] - xc, center_pts[i + 1][1] - yc
      else:
        dx, dy = xc - center_pts[i - 1][0], yc - center_pts[i - 1][1]
      ln = max(1e-4, math.hypot(dx, dy))
      nx, ny = -dy / ln, dx / ln
      pl = project_pt(xc + nx * half_w, yc + ny * half_w, 0.055)
      pr = project_pt(xc - nx * half_w, yc - ny * half_w, 0.055)
      if not (pl and pr):
        return None
      left_rail.append((pl[0], pl[1]))
      right_rail.append((pr[0], pr[1]))
    return left_rail + list(reversed(right_rail))

  poly_glow = _ribbon_poly(0.74)
  poly_core = _ribbon_poly(0.36)
  if poly_glow:
    draw_bloom.polygon(poly_glow, fill=(32, 168, 255, int(82 * pulse)))
  if poly_core:
    draw_core.polygon(poly_core, fill=(92, 214, 255, int(235 * pulse)))

  xt, yt = center_pts[-1]
  xp, yp = center_pts[-2]
  dx, dy = xt - xp, yt - yp
  ln = max(1e-4, math.hypot(dx, dy))
  tx, ty = dx / ln, dy / ln
  nx, ny = -ty, tx
  tip = project_pt(xt + tx * 2.9, yt + ty * 2.9, 0.055)
  w1 = project_pt(xt - tx * 0.4 + nx * 1.35, yt - ty * 0.4 + ny * 1.35, 0.055)
  w2 = project_pt(xt - tx * 0.4 - nx * 1.35, yt - ty * 0.4 - ny * 1.35, 0.055)
  if tip and w1 and w2:
    draw_core.polygon([(tip[0], tip[1]), (w1[0], w1[1]), (w2[0], w2[1])], fill=(122, 230, 255, int(248 * pulse)))


def _draw_lead_floor_accent(
    draw: ImageDraw.ImageDraw,
    cx: float,
    cy: float,
    length: float,
    width: float,
    color: Tuple[int, int, int],
    alpha_scale: float,
) -> None:
  """Subtle glowing floor highlight ONLY under ego-lane lead1 & lead2 (no wireframe cube!)."""
  fog = _fog_factor(max(0.0, cx)) * alpha_scale
  hl = length * 0.58
  hw = width * 0.64
  # Soft outer glow pad
  _draw_quad_3d(
      draw,
      (cx - hl * 1.15, cy + hw * 1.15, 0.035), (cx - hl * 1.15, cy - hw * 1.15, 0.035),
      (cx + hl * 1.15, cy - hw * 1.15, 0.035), (cx + hl * 1.15, cy + hw * 1.15, 0.035),
      fill=(color[0], color[1], color[2], int(52 * fog)),
  )
  # Crisp rear bumper highlight bar on floor
  _draw_quad_3d(
      draw,
      (cx - hl - 0.15, cy + hw * 0.92, 0.042), (cx - hl - 0.15, cy - hw * 0.92, 0.042),
      (cx - hl + 0.35, cy - hw * 0.92, 0.042), (cx - hl + 0.35, cy + hw * 0.92, 0.042),
      fill=(min(255, color[0] + 40), min(255, color[1] + 40), min(255, color[2] + 30), int(185 * fog)),
  )


def _draw_3d_vehicle(
    draw: ImageDraw.ImageDraw,
    cx: float,
    cy: float,
    length: float,
    width: float,
    height: float,
    body_col: Tuple[int, int, int],
    roof_col: Tuple[int, int, int],
    alpha_scale: float,
    is_ego: bool = False,
    left_blinker: bool = False,
    right_blinker: bool = False,
    brake_lights: bool = False,
    t_sec: float = 0.0,
) -> None:
  """Clean sculpted 3D sedan/truck silhouette (NO bounding box)."""
  fog = _fog_factor(max(0.0, cx)) * alpha_scale
  a = max(35, int(252 * fog))
  hl = length * 0.5
  hw = width * 0.5
  h_belt = height * 0.55
  h_roof = height

  # Soft drop shadow
  _draw_quad_3d(
      draw,
      (cx - hl * 1.14, cy + hw * 1.18, 0.03), (cx - hl * 1.14, cy - hw * 1.18, 0.03),
      (cx + hl * 1.14, cy - hw * 1.18, 0.03), (cx + hl * 1.14, cy + hw * 1.18, 0.03),
      fill=(4, 7, 12, int(165 * fog)),
  )

  side_dark = (max(0, body_col[0] - 32), max(0, body_col[1] - 30), max(0, body_col[2] - 24), a)
  rear_dark = (max(0, body_col[0] - 22), max(0, body_col[1] - 20), max(0, body_col[2] - 16), a)
  body_main = (body_col[0], body_col[1], body_col[2], a)
  roof_main = (roof_col[0], roof_col[1], roof_col[2], a)
  glass_col = (14, 24, 40, a)
  rear_glass = (18, 34, 58, a) if is_ego else (20, 28, 42, a)

  if cy >= -0.45:
    _draw_quad_3d(
        draw,
        (cx - hl, cy - hw, 0.16), (cx + hl, cy - hw, 0.16),
        (cx + hl, cy - hw * 0.94, h_belt), (cx - hl, cy - hw * 0.96, h_belt),
        fill=side_dark,
    )
  if cy <= 0.45:
    _draw_quad_3d(
        draw,
        (cx - hl, cy + hw, 0.16), (cx + hl, cy + hw, 0.16),
        (cx + hl, cy + hw * 0.94, h_belt), (cx - hl, cy + hw * 0.96, h_belt),
        fill=side_dark,
    )

  _draw_quad_3d(
      draw,
      (cx - hl, cy + hw * 0.96, h_belt), (cx - hl, cy - hw * 0.96, h_belt),
      (cx + hl, cy - hw * 0.84, h_belt * 0.92), (cx + hl, cy + hw * 0.84, h_belt * 0.92),
      fill=body_main,
  )

  c_rear = cx - hl * 0.66
  c_front = cx + hl * 0.44
  c_hw = hw * 0.82
  r_rear = cx - hl * 0.40
  r_front = cx + hl * 0.22
  r_hw = hw * 0.72

  _draw_quad_3d(
      draw,
      (r_front, cy + r_hw, h_roof), (r_front, cy - r_hw, h_roof),
      (c_front, cy - c_hw, h_belt), (c_front, cy + c_hw, h_belt),
      fill=glass_col,
  )
  if cy >= -0.45:
    _draw_quad_3d(
        draw,
        (c_rear, cy - c_hw, h_belt), (c_front, cy - c_hw, h_belt),
        (r_front, cy - r_hw, h_roof), (r_rear, cy - r_hw, h_roof),
        fill=glass_col,
    )
  if cy <= 0.45:
    _draw_quad_3d(
        draw,
        (c_rear, cy + c_hw, h_belt), (c_front, cy + c_hw, h_belt),
        (r_front, cy + r_hw, h_roof), (r_rear, cy + r_hw, h_roof),
        fill=glass_col,
    )
  _draw_quad_3d(
      draw,
      (r_rear, cy + r_hw, h_roof), (r_rear, cy - r_hw, h_roof),
      (r_front, cy - r_hw, h_roof), (r_front, cy + r_hw, h_roof),
      fill=roof_main,
  )
  if is_ego:
    _draw_quad_3d(
        draw,
        (r_rear + 0.15, cy + r_hw * 0.55, h_roof + 0.01), (r_rear + 0.15, cy - r_hw * 0.55, h_roof + 0.01),
        (r_front - 0.10, cy - r_hw * 0.55, h_roof + 0.01), (r_front - 0.10, cy + r_hw * 0.55, h_roof + 0.01),
        fill=(120, 246, 255, a),
    )
  _draw_quad_3d(
      draw,
      (c_rear, cy + c_hw, h_belt), (c_rear, cy - c_hw, h_belt),
      (r_rear, cy - r_hw, h_roof), (r_rear, cy + r_hw, h_roof),
      fill=rear_glass,
  )
  _draw_quad_3d(
      draw,
      (cx - hl, cy + hw, 0.16), (cx - hl, cy - hw, 0.16),
      (cx - hl, cy - hw * 0.96, h_belt), (cx - hl, cy + hw * 0.96, h_belt),
      fill=rear_dark,
  )

  tl_col = (255, 58, 72, int(248 * fog)) if (brake_lights or is_ego) else (225, 58, 70, int(218 * fog))
  for sgn in (1.0, -1.0):
    _draw_quad_3d(
        draw,
        (cx - hl - 0.02, cy + sgn * hw * 0.88, h_belt * 0.62),
        (cx - hl - 0.02, cy + sgn * hw * 0.44, h_belt * 0.62),
        (cx - hl - 0.02, cy + sgn * hw * 0.44, h_belt * 0.86),
        (cx - hl - 0.02, cy + sgn * hw * 0.88, h_belt * 0.86),
        fill=tl_col,
    )

  if is_ego and int(t_sec * 3.0) % 2 == 0:
    if left_blinker:
      _draw_quad_3d(
          draw,
          (cx - hl - 0.03, cy + hw * 0.96, h_belt * 0.55), (cx - hl - 0.03, cy + hw * 0.66, h_belt * 0.55),
          (cx - hl - 0.03, cy + hw * 0.66, h_belt * 0.90), (cx - hl - 0.03, cy + hw * 0.96, h_belt * 0.90),
          fill=(255, 190, 38, 250),
      )
    if right_blinker:
      _draw_quad_3d(
          draw,
          (cx - hl - 0.03, cy - hw * 0.66, h_belt * 0.55), (cx - hl - 0.03, cy - hw * 0.96, h_belt * 0.55),
          (cx - hl - 0.03, cy - hw * 0.96, h_belt * 0.90), (cx - hl - 0.03, cy - hw * 0.66, h_belt * 0.90),
          fill=(255, 190, 38, 250),
      )


def _draw_tbt_arrow(draw: ImageDraw.ImageDraw, cx: int, cy: int, turn_type: str) -> None:
  wcol = (242, 248, 255, 255)
  if turn_type == "exit_right":
    draw.rounded_rectangle([cx - 10, cy - 12, cx - 2, cy + 20], radius=3, fill=(130, 148, 175, 160))
    draw.line([(cx - 6, cy + 16), (cx - 6, cy + 2), (cx + 12, cy - 14)], fill=wcol, width=7, joint="curve")
    draw.polygon([(cx + 19, cy - 20), (cx + 3, cy - 18), (cx + 15, cy - 5)], fill=wcol)
  elif turn_type == "exit_left":
    draw.rounded_rectangle([cx + 2, cy - 12, cx + 10, cy + 20], radius=3, fill=(130, 148, 175, 160))
    draw.line([(cx + 6, cy + 16), (cx + 6, cy + 2), (cx - 12, cy - 14)], fill=wcol, width=7, joint="curve")
    draw.polygon([(cx - 19, cy - 20), (cx - 3, cy - 18), (cx - 15, cy - 5)], fill=wcol)
  else:
    draw.rounded_rectangle([cx - 4, cy - 6, cx + 4, cy + 20], radius=3, fill=wcol)
    draw.polygon([(cx, cy - 21), (cx - 14, cy - 4), (cx + 14, cy - 4)], fill=wcol)


def _draw_hud_overlays(
    draw: ImageDraw.ImageDraw,
    fonts: Dict[str, ImageFont.FreeTypeFont],
    frame: Dict[str, Any],
    frame_idx: int,
    total_frames: int,
    traveled_m: float,
) -> None:
  ego = frame["ego"]
  ctrl = frame["control"]
  noa = frame["noa"]
  navi = frame["navi"]
  engaged = bool(ctrl["enabled"])
  lat_active = bool(ctrl["latActive"])

  # 1. Top Status Bar
  draw.rectangle([0, 0, W, 46], fill=(12, 16, 23, 206))
  draw.line([(0, 46), (W, 46)], fill=(48, 62, 82, 110), width=1)

  draw.ellipse([22, 18, 30, 26], fill=(46, 224, 126, 255))
  draw.text((38, 13), "네이버내비 연동 중 · K8 실주행 로그", font=fonts["status"], fill=(208, 218, 232, 235))

  brand_txt = "carrotpilot"
  bb = draw.textbbox((0, 0), brand_txt, font=fonts["brand"])
  bw = bb[2] - bb[0]
  bx = W // 2 - bw // 2 - 10
  draw.text((bx, 10), brand_txt, font=fonts["brand"], fill=(238, 244, 252, 250))
  dot_col = (50, 230, 124, 255) if engaged else ((46, 178, 255, 255) if lat_active else (140, 152, 168, 220))
  dot_x = bx + bw + 12
  draw.ellipse([dot_x - 3, 15, dot_x + 15, 33], fill=(dot_col[0], dot_col[1], dot_col[2], 70))
  draw.ellipse([dot_x, 18, dot_x + 12, 30], fill=dot_col)

  sec = frame_idx / FPS
  tot = total_frames / FPS
  time_str = f"{int(sec//60):02d}:{int(sec%60):02d} / {int(tot//60):02d}:{int(tot%60):02d}"
  r_txt = f"carrotpilot 연결됨  ·  {time_str}"
  rb = draw.textbbox((0, 0), r_txt, font=fonts["status"])
  rx = W - (rb[2] - rb[0]) - 68
  draw.text((rx, 13), r_txt, font=fonts["status"], fill=(196, 208, 224, 230))
  sx0 = W - 56
  for i, bh in enumerate((6, 10, 14)):
    draw.rounded_rectangle([sx0 + i * 6, 30 - bh, sx0 + i * 6 + 4, 30], radius=1, fill=(56, 220, 132, 235))
  wx, wy = W - 26, 28
  draw.arc([wx - 11, wy - 14, wx + 11, wy + 8], 225, 315, fill=(210, 225, 240, 230), width=2)
  draw.arc([wx - 7, wy - 10, wx + 7, wy + 4], 225, 315, fill=(210, 225, 240, 230), width=2)
  draw.ellipse([wx - 2, wy - 3, wx + 2, wy + 1], fill=(210, 225, 240, 240))

  # 2. Top-Left Frosted Glass TBT Card
  cx0, cy0, cw, ch = 22, 60, 326, 166
  cam = navi["camera"]
  draw.rounded_rectangle([cx0, cy0, cx0 + cw, cy0 + ch], radius=16, fill=(20, 26, 36, 224), outline=(66, 82, 106, 155), width=1)

  _draw_tbt_arrow(draw, cx0 + 42, cy0 + 40, navi["turnType"])
  if navi["turnType"] != "straight" and navi["distToTurnM"] > 0:
    dist_txt = f"{int(navi['distToTurnM'])} m"
  elif navi["turnType"] != "straight":
    dist_txt = "진출 중"
  else:
    dist_txt = "직진 주행"
  draw.text((cx0 + 82, cy0 + 14), dist_txt, font=fonts["tbt_dist"], fill=(246, 250, 255, 255))
  draw.text((cx0 + 84, cy0 + 52), navi["tbtText"][:18], font=fonts["tbt_sub"], fill=(166, 184, 206, 240))

  draw.line([(cx0 + 14, cy0 + 86), (cx0 + cw - 14, cy0 + 86)], fill=(64, 78, 98, 140), width=1)

  rem_km = max(0.5, (9200.0 - traveled_m) / 1000.0)
  eta_min = max(1, int(round((480.0 - sec) / 60.0)))
  draw.text((cx0 + 18, cy0 + 95), f"남은 거리 {rem_km:.1f}km · 약 {eta_min}분", font=fonts["tbt_small"], fill=(190, 204, 222, 235))
  draw.rounded_rectangle([cx0 + cw - 54, cy0 + 93, cx0 + cw - 14, cy0 + 114], radius=6, fill=(38, 52, 72, 210))
  draw.text((cx0 + cw - 46, cy0 + 95), "TBT", font=fonts["tbt_badge"], fill=(164, 204, 248, 245))

  cam_y0 = cy0 + 122
  if cam["active"]:
    draw.rounded_rectangle([cx0 + 10, cam_y0, cx0 + cw - 10, cam_y0 + 34], radius=9, fill=(78, 58, 18, 225), outline=(245, 197, 66, 215), width=1)
    draw.rounded_rectangle([cx0 + 18, cam_y0 + 6, cx0 + 44, cam_y0 + 28], radius=5, fill=(245, 197, 66, 255))
    draw.ellipse([cx0 + 25, cam_y0 + 11, cx0 + 37, cam_y0 + 23], fill=(24, 28, 36, 255))
    cam_msg = cam["label"] or f"카메라 단속 경고 · {cam['limitKph']}km/h"
    draw.text((cx0 + 52, cam_y0 + 7), cam_msg[:22], font=fonts["cam"], fill=(255, 228, 132, 255))
    draw.text((cx0 + cw - 26, cam_y0 + 7), ">", font=fonts["cam"], fill=(245, 197, 66, 230))
  else:
    draw.rounded_rectangle([cx0 + 10, cam_y0, cx0 + cw - 10, cam_y0 + 34], radius=9, fill=(28, 35, 48, 195))
    draw.rounded_rectangle([cx0 + 18, cam_y0 + 6, cx0 + 44, cam_y0 + 28], radius=5, fill=(230, 182, 58, 220))
    draw.ellipse([cx0 + 25, cam_y0 + 11, cx0 + 37, cam_y0 + 23], fill=(24, 28, 36, 255))
    draw.text((cx0 + 52, cam_y0 + 7), f"단속 감시 중 · 제한 {navi['roadLimitKph']}km/h", font=fonts["tbt_small"], fill=(198, 208, 224, 220))
    draw.text((cx0 + cw - 26, cam_y0 + 7), ">", font=fonts["tbt_small"], fill=(138, 154, 176, 180))

  if noa["alertText1"]:
    ay0 = cy0 + ch + 10
    draw.rounded_rectangle([cx0, ay0, cx0 + cw, ay0 + 44], radius=12, fill=(22, 52, 92, 225), outline=(56, 178, 255, 205), width=1)
    draw.ellipse([cx0 + 14, ay0 + 11, cx0 + 22, ay0 + 19], fill=(82, 204, 255, 255))
    draw.text((cx0 + 28, ay0 + 6), noa["alertText1"], font=fonts["callout_b"], fill=(132, 218, 255, 255))
    draw.text((cx0 + 28, ay0 + 24), noa["alertText2"], font=fonts["callout"], fill=(214, 228, 245, 235))

  # 3. Left Blindspot Edge Warning Glow
  if ego["leftBlindspot"]:
    pulse = 0.65 + 0.35 * math.sin(frame_idx * 0.45)
    for k in range(5):
      a = int((52 - k * 10) * pulse)
      draw.rectangle([k * 7, 246, k * 7 + 7, 610], fill=(255, 130, 48, max(0, a)))
    bx0, by0 = 22, 560
    draw.rounded_rectangle([bx0, by0, bx0 + 148, by0 + 34], radius=10, fill=(92, 36, 16, 225), outline=(255, 136, 58, 235), width=1)
    tx, ty = bx0 + 21, by0 + 17
    draw.polygon([(tx, ty - 8), (tx - 9, ty + 7), (tx + 9, ty + 7)], fill=(255, 190, 62, 255))
    draw.line([(tx, ty - 3), (tx, ty + 2)], fill=(28, 22, 16, 255), width=2)
    draw.ellipse([tx - 1, ty + 4, tx + 1, ty + 6], fill=(28, 22, 16, 255))
    draw.text((bx0 + 38, by0 + 8), "좌측 사각지대", font=fonts["callout_b"], fill=(255, 206, 158, 255))

  # 4. Top-Right Settings Button
  sx, sy = W - 48, 86
  draw.ellipse([sx - 22, sy - 22, sx + 22, sy + 22], fill=(24, 30, 42, 218), outline=(74, 90, 114, 160), width=1)
  for yy_off, dot_off in ((-7, -4), (0, 5), (7, -2)):
    draw.line([(sx - 10, sy + yy_off), (sx + 10, sy + yy_off)], fill=(208, 220, 236, 235), width=2)
    draw.ellipse([sx + dot_off - 3, sy + yy_off - 3, sx + dot_off + 3, sy + yy_off + 3], fill=(56, 184, 255, 255))

  # 5. Mid-Right Vertical Accel/Decel Gauge
  gx = W - 48
  gy_top, gy_bot = 216, 434
  gy_mid = (gy_top + gy_bot) // 2
  draw.text((gx - 12, gy_top - 22), "가속", font=fonts["gauge"], fill=(154, 170, 192, 210))
  draw.text((gx - 12, gy_bot + 8), "감속", font=fonts["gauge"], fill=(154, 170, 192, 210))
  draw.rounded_rectangle([gx - 3, gy_top, gx + 3, gy_bot], radius=3, fill=(42, 52, 68, 210))
  a_norm = max(-1.0, min(1.0, float(ego["aEgoMs2"]) / 2.2))
  knob_y = int(gy_mid - a_norm * ((gy_bot - gy_top) * 0.46))
  bar_col = (56, 214, 146, 225) if a_norm >= 0 else (255, 134, 62, 225)
  draw.rounded_rectangle([gx - 3, min(gy_mid, knob_y), gx + 3, max(gy_mid, knob_y)], radius=3, fill=bar_col)
  draw.ellipse([gx - 10, knob_y - 10, gx + 10, knob_y + 10], fill=(255, 255, 255, 65))
  draw.ellipse([gx - 6, knob_y - 6, gx + 6, knob_y + 6], fill=(242, 248, 255, 255))

  # 6. Bottom-Left Navigation Recenter Button
  nx, ny = 48, H - 52
  draw.ellipse([nx - 22, ny - 22, nx + 22, ny + 22], fill=(24, 30, 42, 218), outline=(74, 90, 114, 160), width=1)
  draw.polygon([(nx + 8, ny - 8), (nx - 9, ny - 1), (nx - 1, ny + 1), (nx + 1, ny + 9)], fill=(224, 234, 246, 240))

  # 7. Bottom-Right Speed Cluster
  sp_cx, sp_cy, sp_r = W - 102, H - 104, 62

  cr_x, cr_y = sp_cx - 50, sp_cy - 88
  cr_outline = (56, 184, 255, 240) if (engaged or lat_active) else (98, 112, 134, 200)
  draw.ellipse([cr_x - 24, cr_y - 24, cr_x + 24, cr_y + 24], fill=(22, 30, 44, 234), outline=cr_outline, width=2)
  cr_val = f"{int(round(ego['vCruiseKph']))}"
  cb = draw.textbbox((0, 0), cr_val, font=fonts["lim"])
  draw.text((cr_x - (cb[2] - cb[0]) // 2, cr_y - 14), cr_val, font=fonts["lim"], fill=(116, 208, 255, 255))
  draw.text((cr_x - 11, cr_y + 8), "SET", font=fonts["gauge"], fill=(166, 188, 214, 225))

  lm_x, lm_y = sp_cx + 12, sp_cy - 88
  draw.ellipse([lm_x - 25, lm_y - 25, lm_x + 25, lm_y + 25], fill=(245, 247, 250, 255), outline=(228, 48, 56, 255), width=5)
  lim_txt = str(int(navi["roadLimitKph"]))
  lb = draw.textbbox((0, 0), lim_txt, font=fonts["lim"])
  draw.text((lm_x - (lb[2] - lb[0]) // 2, lm_y - (lb[3] - lb[1]) // 2 - 2), lim_txt, font=fonts["lim"], fill=(22, 26, 34, 255))

  draw.ellipse([sp_cx - sp_r, sp_cy - sp_r, sp_cx + sp_r, sp_cy + sp_r], fill=(16, 22, 32, 234))
  draw.arc([sp_cx - sp_r + 3, sp_cy - sp_r + 3, sp_cx + sp_r - 3, sp_cy + sp_r - 3], 135, 45, fill=(42, 54, 72, 220), width=7)
  v_kph = float(ego["vEgoKph"])
  sweep = int(max(8, min(270, (v_kph / 150.0) * 270.0)))
  arc_col = (255, 118, 58, 255) if v_kph > navi["roadLimitKph"] + 8 else (44, 168, 255, 255)
  draw.arc([sp_cx - sp_r + 3, sp_cy - sp_r + 3, sp_cx + sp_r - 3, sp_cy + sp_r - 3], 135, 135 + sweep, fill=arc_col, width=7)

  spd_txt = str(int(round(v_kph)))
  sb = draw.textbbox((0, 0), spd_txt, font=fonts["spd_big"])
  draw.text((sp_cx - (sb[2] - sb[0]) // 2, sp_cy - 30), spd_txt, font=fonts["spd_big"], fill=(246, 250, 255, 255))
  ub = draw.textbbox((0, 0), "km/h", font=fonts["spd_unit"])
  draw.text((sp_cx - (ub[2] - ub[0]) // 2, sp_cy + 18), "km/h", font=fonts["spd_unit"], fill=(154, 174, 198, 235))

  ft = "naver navigation · carrotpilot"
  fb = draw.textbbox((0, 0), ft, font=fonts["footer"])
  draw.text((W - (fb[2] - fb[0]) - 24, H - 24), ft, font=fonts["footer"], fill=(124, 140, 162, 195))


def _draw_ego_lane_lead_callout(
    draw: ImageDraw.ImageDraw,
    fonts: Dict[str, ImageFont.FreeTypeFont],
    sx: float,
    sy: float,
    obj: Dict[str, Any],
    place_left: bool,
) -> None:
  """Sleek glass pill callout ONLY for ego-lane Lead1 (앞차) & Lead2 (앞의 앞차)."""
  is_l1 = obj["role"] == "lead1"
  d_rel = float(obj["dRel"])
  v_kph = int(round(float(obj["vAbsKph"])))

  title = "앞차" if is_l1 else "앞의 앞차"
  val_txt = f"{d_rel:.1f}m · {v_kph}km/h"
  tb = draw.textbbox((0, 0), title, font=fonts["callout_role"])
  vb = draw.textbbox((0, 0), val_txt, font=fonts["callout_val"])
  pw = max(tb[2] - tb[0], vb[2] - vb[0]) + 28
  ph = 48

  if place_left:
    bx = int(max(362, sx - pw - 34))
  else:
    bx = int(min(W - pw - 86, sx + 34))
  by = int(max(58, min(H - 130, sy - ph // 2 - 4)))

  accent = (255, 134, 68, 255) if is_l1 else (92, 198, 255, 255)
  border = (255, 134, 68, 175) if is_l1 else (92, 198, 255, 165)

  # Clean thin leader line connecting car roof to pill
  anchor_x = bx + pw if place_left else bx
  draw.line([(sx, sy), (anchor_x, by + ph // 2)], fill=(accent[0], accent[1], accent[2], 150), width=1)
  draw.ellipse([sx - 3, sy - 3, sx + 3, sy + 3], fill=accent)

  draw.rounded_rectangle([bx, by, bx + pw, by + ph], radius=10, fill=(16, 22, 32, 224), outline=border, width=1)
  draw.ellipse([bx + 10, by + 11, bx + 17, by + 18], fill=accent)
  draw.text((bx + 22, by + 6), title, font=fonts["callout_role"], fill=accent)
  draw.text((bx + 12, by + 24), val_txt, font=fonts["callout_val"], fill=(244, 249, 255, 255))


class SmoothTrackState:
  def __init__(self) -> None:
    self.path_y: Optional[List[float]] = None
    self.lanes_y: Optional[List[List[float]]] = None
    self.lanes_prob: Optional[List[float]] = None
    self.edges_y: Optional[List[List[float]]] = None
    self.tracks: Dict[int, Dict[str, Any]] = {}
    self.scroll_m: float = 0.0
    self.traveled_m: float = 0.0

  def update(self, frame: Dict[str, Any], dt: float) -> Tuple[List[float], List[List[float]], List[float], List[List[float]], List[Dict[str, Any]]]:
    step_m = max(0.0, float(frame["ego"]["vEgoMs"])) * dt
    self.scroll_m = (self.scroll_m + step_m) % 1000.0
    self.traveled_m += step_m
    m = frame["model"]
    alpha_geo = 0.42

    py = [float(v) for v in m["pathY"]]
    if self.path_y is None:
      self.path_y = py
    else:
      self.path_y = [a + (b - a) * alpha_geo for a, b in zip(self.path_y, py)]

    ly = [[float(v) for v in ln["y"]] for ln in m["lanes"]]
    lp = [float(ln["prob"]) for ln in m["lanes"]]
    if self.lanes_y is None:
      self.lanes_y = ly
      self.lanes_prob = lp
    else:
      self.lanes_y = [
          [a + (b - a) * alpha_geo for a, b in zip(old_l, new_l)]
          for old_l, new_l in zip(self.lanes_y, ly)
      ]
      self.lanes_prob = [a + (b - a) * 0.35 for a, b in zip(self.lanes_prob, lp)]

    ey = [[float(v) for v in ed["y"]] for ed in m["roadEdges"]]
    if self.edges_y is None:
      self.edges_y = ey
    else:
      self.edges_y = [
          [a + (b - a) * 0.35 for a, b in zip(old_e, new_e)]
          for old_e, new_e in zip(self.edges_y, ey)
      ]

    seen = set()
    for o in frame["objects"]:
      tid = int(o["id"])
      seen.add(tid)
      if tid not in self.tracks:
        self.tracks[tid] = {
            "obj": dict(o),
            "dRel": float(o["dRel"]),
            "yRel": float(o["yRel"]),
            "alpha": 0.45,
            "missing": 0,
        }
      else:
        st = self.tracks[tid]
        st["obj"] = dict(o)
        st["dRel"] += (float(o["dRel"]) - st["dRel"]) * 0.48
        st["yRel"] += (float(o["yRel"]) - st["yRel"]) * 0.45
        st["alpha"] = min(1.0, st["alpha"] + 0.25)
        st["missing"] = 0

    drop = []
    out_objs: List[Dict[str, Any]] = []
    for tid, st in self.tracks.items():
      if tid not in seen:
        st["missing"] += 1
        st["alpha"] -= 0.22
        if st["alpha"] <= 0.05 or st["missing"] > 5:
          drop.append(tid)
          continue
      o_copy = dict(st["obj"])
      o_copy["dRel"] = st["dRel"]
      o_copy["yRel"] = st["yRel"]
      o_copy["_alpha"] = st["alpha"]
      out_objs.append(o_copy)
    for tid in drop:
      del self.tracks[tid]

    return self.path_y, self.lanes_y, self.lanes_prob, self.edges_y, out_objs


def render_frame(
    bg: Image.Image,
    headlight_layer: Image.Image,
    fonts: Dict[str, ImageFont.FreeTypeFont],
    tracker: SmoothTrackState,
    frame: Dict[str, Any],
    frame_idx: int,
    total_frames: int,
) -> Image.Image:
  t_sec = frame_idx / FPS
  path_y, lanes_y, lanes_prob, edges_y, objs = tracker.update(frame, 1.0 / FPS)
  xs = frame["model"]["x"]
  lane_styles = [ln["style"] for ln in frame["model"]["lanes"]]
  ego = frame["ego"]
  ctrl = frame["control"]
  navi = frame["navi"]
  engaged = bool(ctrl["enabled"])
  lat_active = bool(ctrl["latActive"])
  has_right_exit = navi["turnType"] in ("exit_right", "right", "slight_right") and float(navi["distToTurnM"]) <= 580.0
  exit_caution = (navi["turnType"] in ("exit_right", "exit_left") and float(navi["distToTurnM"]) <= 350.0) or any(
      o["role"] == "lead1" and o["dRel"] < 42.0 for o in objs
  )
  hide_far_left_oncoming = "yellow" in lane_styles[1]

  img = bg.copy()

  # Layer 1: Same-direction road surface + same-direction edges + lane soft glow
  road_layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
  d_road = ImageDraw.Draw(road_layer, "RGBA")
  _draw_road_surface(d_road, xs, path_y, lanes_y, lanes_prob, lane_styles, edges_y, tracker.scroll_m, has_right_exit)

  # Right road edge always drawn; left road edge skipped if opposite-direction / far across median
  left_lim0, _ = _same_dir_bounds(xs, path_y, lanes_y, lanes_prob, lane_styles, edges_y, 0.0, has_right_exit)
  if not hide_far_left_oncoming and edges_y[0][0] <= left_lim0 + 0.8:
    _draw_line_strip_3d(d_road, xs, edges_y[0], 0.22, (64, 78, 98), 118, dashed=False)
  _draw_line_strip_3d(d_road, xs, edges_y[1], 0.22, (64, 78, 98), 118, dashed=False)

  # Layer 2: Navigation Route Carpet painted directly ON the guided lane(s)!
  navi_carpet_layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
  d_carpet = ImageDraw.Draw(navi_carpet_layer, "RGBA")
  bloom_layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
  d_bloom = ImageDraw.Draw(bloom_layer, "RGBA")
  lane_core_layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
  d_core = ImageDraw.Draw(lane_core_layer, "RGBA")

  _draw_navi_route_on_lane(
      d_carpet, d_core, xs, lanes_y, lanes_prob, lane_styles,
      navi["turnType"], float(navi["distToTurnM"]), tracker.scroll_m, t_sec,
  )

  # Lane lines (skip far-left oncoming lane if yellow center divider is on left!)
  for idx in range(4):
    if idx == 0 and hide_far_left_oncoming:
      continue
    prob = lanes_prob[idx]
    if prob < 0.16:
      continue
    style = lane_styles[idx]
    is_dashed = "dashed" in style
    is_yellow = "yellow" in style
    if idx in (1, 2) and (engaged or lat_active):
      _draw_line_strip_3d(d_bloom, xs, lanes_y[idx], 0.38, (24, 138, 255), int(70 * prob), dashed=is_dashed, scroll_m=tracker.scroll_m)
      core_col = (242, 200, 74) if is_yellow else (72, 200, 255)
      _draw_line_strip_3d(d_core, xs, lanes_y[idx], 0.15, core_col, int(238 * prob), dashed=is_dashed, scroll_m=tracker.scroll_m)
    else:
      col = (196, 168, 76) if is_yellow else (112, 128, 152)
      _draw_line_strip_3d(d_core, xs, lanes_y[idx], 0.14, col, int(152 * prob), dashed=is_dashed, scroll_m=tracker.scroll_m)

  _draw_path_ribbon_and_chevrons(d_bloom, d_core, xs, path_y, engaged, lat_active, exit_caution, tracker.scroll_m)
  _draw_curved_exit_arrow(d_bloom, d_core, xs, path_y, navi["turnType"], float(navi["distToTurnM"]), t_sec)

  img = Image.alpha_composite(img, road_layer)
  img = Image.alpha_composite(img, navi_carpet_layer)
  img = Image.alpha_composite(img, bloom_layer)
  img = Image.alpha_composite(img, lane_core_layer)
  img = Image.alpha_composite(img, headlight_layer)

  # Layer 3: Subtle floor accents (ego-lane leads only) + Layer 4: Clean 3D Vehicles (ZERO wireframe boxes!)
  accent_layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
  d_accent = ImageDraw.Draw(accent_layer, "RGBA")
  car_layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
  d_car = ImageDraw.Draw(car_layer, "RGBA")

  v_ego_ms = float(ego["vEgoMs"])
  render_list: List[Tuple[float, str, Any]] = [(0.0, "ego", None)]
  for o in objs:
    d = float(o["dRel"])
    y = float(o["yRel"])
    if not (-11.5 <= d <= 104.0):
      continue
    # Strictly filter out oncoming / opposite-direction side vehicles!
    if o["role"] not in ("lead1", "lead2"):
      if v_ego_ms > 5.0 and (float(o["vAbsKph"]) < 8.0 or float(o["vRel"]) < -v_ego_ms * 1.15):
        continue
      left_lim, _ = _same_dir_bounds(xs, path_y, lanes_y, lanes_prob, lane_styles, edges_y, max(0.0, d), has_right_exit)
      if y > left_lim + 0.45:
        continue
    render_list.append((d, "obj", o))
  render_list.sort(key=lambda item: item[0], reverse=True)

  ego_pill_pt = project_pt(-3.55, 0.0, 0.06)
  lead1_callout: Optional[Tuple[float, float, Dict[str, Any]]] = None
  lead2_callout: Optional[Tuple[float, float, Dict[str, Any]]] = None

  for d, kind_tag, payload in render_list:
    if kind_tag == "ego":
      _draw_quad_3d(
          d_accent,
          (-5.0, 0.86, 0.04), (-5.0, -0.86, 0.04),
          (-2.6, -0.86, 0.04), (-2.6, 0.86, 0.04),
          fill=(46, 218, 138, 120) if engaged else (38, 166, 255, 110),
      )
      _draw_3d_vehicle(
          d_car,
          cx=0.0, cy=0.0,
          length=4.7, width=1.92, height=1.48,
          body_col=(24, 134, 236),
          roof_col=(56, 226, 246),
          alpha_scale=1.0,
          is_ego=True,
          left_blinker=bool(ego["leftBlinker"]),
          right_blinker=bool(ego["rightBlinker"]),
          brake_lights=bool(ego["brakePressed"]),
          t_sec=t_sec,
      )
    else:
      o = payload
      ocx = float(o["dRel"])
      ocy = float(o["yRel"])
      oa = float(o["_alpha"])
      is_truck = o["kind"] == "truck"
      vl, vw, vh = (7.2, 2.35, 2.75) if is_truck else (4.5, 1.88, 1.44)
      role = o["role"]

      # Check whether lead1/lead2 is truly in ego's current lane (along curved pathY!)
      path_c = _interp_y(xs, path_y, max(0.0, ocx))
      in_ego_lane = abs(ocy - path_c) <= 2.25

      if role == "lead1" and in_ego_lane:
        body_col = (144, 154, 170)
        roof_col = (186, 198, 214)
        _draw_lead_floor_accent(d_accent, ocx, ocy, vl, vw, (255, 132, 68), oa)
      elif role == "lead2" and in_ego_lane:
        body_col = (128, 146, 168)
        roof_col = (168, 190, 214)
        _draw_lead_floor_accent(d_accent, ocx, ocy, vl, vw, (74, 192, 255), oa)
      else:
        # Clean minimalist silver-graphite surrounding cars (NO boxes, NO callouts)
        body_col = (110, 120, 136)
        roof_col = (148, 160, 178)

      _draw_3d_vehicle(d_car, ocx, ocy, vl, vw, vh, body_col, roof_col, oa)

      # Collect callouts STRICTLY ONLY for ego's current lane: 앞차 (lead1) & 앞의 앞차 (lead2)!
      if in_ego_lane and oa > 0.45 and 1.0 <= ocx <= 104.0:
        top_p = project_pt(ocx, ocy, vh + 0.25)
        if top_p and 52 <= top_p[1] <= H - 70:
          if role == "lead1":
            lead1_callout = (top_p[0], top_p[1], o)
          elif role == "lead2":
            lead2_callout = (top_p[0], top_p[1], o)

  img = Image.alpha_composite(img, accent_layer)
  img = Image.alpha_composite(img, car_layer)

  # Layer 5: Ego Pill + Current-Lane Lead1/Lead2 Callouts ONLY + HUD Overlays
  hud_layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
  d_hud = ImageDraw.Draw(hud_layer, "RGBA")

  if ego_pill_pt:
    px, py_s = int(ego_pill_pt[0]), int(ego_pill_pt[1])
    badge = "CARROT NOA" if engaged else ("CARROT LAT" if lat_active else "MANUAL")
    bcol = (22, 122, 220, 240) if (engaged or lat_active) else (58, 66, 78, 225)
    bb = d_hud.textbbox((0, 0), badge, font=fonts["ego_pill"])
    bw = bb[2] - bb[0]
    d_hud.rounded_rectangle([px - bw // 2 - 14, py_s - 12, px + bw // 2 + 14, py_s + 13], radius=12, fill=bcol, outline=(126, 218, 255, 220), width=1)
    d_hud.text((px - bw // 2, py_s - 9), badge, font=fonts["ego_pill"], fill=(246, 252, 255, 255))

  # Place lead1 on right and lead2 on left (so when both are detected they NEVER overlap!)
  if lead1_callout:
    _draw_ego_lane_lead_callout(d_hud, fonts, lead1_callout[0], lead1_callout[1], lead1_callout[2], place_left=False)
  if lead2_callout:
    _draw_ego_lane_lead_callout(d_hud, fonts, lead2_callout[0], lead2_callout[1], lead2_callout[2], place_left=True)

  _draw_hud_overlays(d_hud, fonts, frame, frame_idx, total_frames, tracker.traveled_m)

  img = Image.alpha_composite(img, hud_layer)
  return img.convert("RGB")


def main() -> None:
  ap = argparse.ArgumentParser(description="Render 1280x720 20fps 3D HUD preview MP4 from JSONL")
  ap.add_argument("--jsonl", required=True, type=pathlib.Path)
  ap.add_argument("--out", required=True, type=pathlib.Path)
  ap.add_argument("--ffmpeg", default=r"C:\Users\HONGE\AppData\Local\Microsoft\WinGet\Links\ffmpeg.exe")
  ap.add_argument("--preview-png-dir", type=pathlib.Path, default=None)
  ap.add_argument("--preview-only", action="store_true")
  args = ap.parse_args()

  frames = [json.loads(line) for line in args.jsonl.read_text(encoding="utf-8").splitlines() if line.strip()]
  total = len(frames)
  print(f"Loaded {total} frames ({total/FPS:.1f}s @ {FPS}fps) from {args.jsonl.name}")

  fonts = _load_fonts()
  bg = _make_background()
  headlight_layer = _make_headlight_layer()
  tracker = SmoothTrackState()

  # Include frame 10 (lead1 + lead2 both active!), 100 (left BSD), 320 (right exit 486m), 950 (41m + 60km/h)
  key_indices = {10, 100, 320, 950}
  if args.preview_png_dir:
    args.preview_png_dir.mkdir(parents=True, exist_ok=True)

  if args.preview_only:
    for idx, fr in enumerate(frames):
      if idx <= max(key_indices):
        if idx in key_indices:
          im = render_frame(bg, headlight_layer, fonts, tracker, fr, idx, total)
          out_png = args.preview_png_dir / f"v2_keyframe_{idx:04d}.png"
          im.save(out_png)
          print(f"Saved preview PNG: {out_png}")
        else:
          tracker.update(fr, 1.0 / FPS)
    return

  args.out.parent.mkdir(parents=True, exist_ok=True)
  cmd = [
      args.ffmpeg,
      "-y",
      "-f", "rawvideo",
      "-vcodec", "rawvideo",
      "-pix_fmt", "rgb24",
      "-s", f"{W}x{H}",
      "-r", str(FPS),
      "-i", "-",
      "-c:v", "libx264",
      "-preset", "medium",
      "-crf", "19",
      "-pix_fmt", "yuv420p",
      "-movflags", "+faststart",
      str(args.out),
  ]
  t0 = time.monotonic()
  proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
  assert proc.stdin is not None
  try:
    for idx, fr in enumerate(frames):
      im = render_frame(bg, headlight_layer, fonts, tracker, fr, idx, total)
      if args.preview_png_dir and idx in key_indices:
        im.save(args.preview_png_dir / f"v2_keyframe_{idx:04d}.png")
      proc.stdin.write(im.tobytes())
      if (idx + 1) % 240 == 0 or idx + 1 == total:
        dt = time.monotonic() - t0
        print(f"Rendered {idx+1}/{total} frames ({(idx+1)/max(0.01, dt):.1f} fps)", flush=True)
    proc.stdin.close()
    stderr = proc.stderr.read().decode("utf-8", errors="ignore") if proc.stderr else ""
    rc = proc.wait()
    if rc != 0:
      raise RuntimeError(f"ffmpeg failed (rc={rc}): {stderr[-800:]}")
  finally:
    if proc.poll() is None:
      proc.kill()

  dt = time.monotonic() - t0
  mb = args.out.stat().st_size / (1024 * 1024)
  print(f"DONE: {args.out} ({mb:.2f} MB in {dt:.1f}s)")


if __name__ == "__main__":
  main()
