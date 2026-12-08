# CarrotHUD 3D 아키텍처 및 프로토콜 설계서 (v1)

## 1. 기술 스택 확정 및 선정 근거

| 영역 | 확정 스택 | 선정 근거 |
|---|---|---|
| **앱 프레임워크** | **Android Native (Kotlin + Jetpack Compose + Coroutines/StateFlow)** | ① 네이버내비 알림 파싱용 `NotificationListenerService`가 Android 네이티브 시스템 서비스이므로 브릿지 오버헤드·프로세스 분리 문제 없이 `StateFlow`로 즉시 연결.<br>② 로컬 개발 환경에 Android Studio(OpenJDK 21) + Android SDK 33~36 + `adb`가 이미 설치되어 즉시 APK 빌드·실기기 배포 가능. |
| **3D 렌더링 엔진** | **Custom OpenGL ES 3.0 (`GLSurfaceView` + GLSL ES 3.00)** | ① FSD 버드뷰 요소(동적 차선 스플라인, 그라데이션 궤적 리본, 3D 차량 모델/박스, 바닥 화살표)는 매 프레임 변하는 절차적 지오메트리라 순수 GLES 3.0이 가장 가볍고 빠름.<br>② WebView(Three.js)의 JS GC 끊김·메모리 점유와 Filament의 대용량 네이티브 바이너리·발열을 피해 여름철 대시보드 거치 환경에서 안정적 60fps 유지. |
| **UI 오버레이** | **Jetpack Compose (다크 테마, 가로 모드 고정)** | `GLSurfaceView` 위에 투명 Compose 레이어(`Box`)를 올려 TBT 카드·속도 클러스터·단속 경고·상태바를 반응형(16:9 ~ 21:9)으로 배치. |
| **네트워크 통신** | **기존 CarrotPilot `k8` 포트 `7000` 직결 (`ws://<comma>:7000/ws/compact_state`, `CVS1`/`CVB1` 바이너리) + UDP `7705` 자동 탐색** | ① 콤마 4에 별도 브릿지 설치 **0개**, 추가 CPU 부하 **0%**.<br>② `carrotNavi`(외부모니터 내비)는 `cereal` 멀티캐스트 기반이라 당근웹·외부모니터와 동시 접속 충돌 없음.<br>③ 로컬 Wi-Fi/핫스팟에서는 UDP `7705` 비콘으로 콤마 IP를 자동 발견하고, Tailscale·PC Mock(`/ws/hud` JSON)도 모두 호환. |

---

## 2. 전체 데이터 파이프라인

```text
┌───────────────────────────────────────────────────────────┐
│ Comma 4 (CarrotPilot k8 — 추가 설치 0개, 기존 포트 7000!) │
│  • /ws/compact_state (CVS1/CVB1 Cython 바이너리 스트림):   │
│    carState, selfdriveState, carControl, lateralPlan,     │
│    modelV2, radarState, liveTracks, carrotMan, carrotNavi │
│  • UDP 7705 브로드캐스트 비콘 (로컬 Wi-Fi/핫스팟 IP 자동탐색)│
└────────────────────────┼──────────────────────────────────┘
                         │ Wi-Fi / Hotspot / Tailscale / USB ADB
                         ▼
┌───────────────────────────────────────────────────────────┐
│ Android HUD App (Landscape, 60fps)                        │
│  ┌──────────────────────┐   ┌───────────────────────────┐ │
│  │ HudWebSocketClient   │   │ CommaDiscoveryListener    │ │
│  │ + CompactStateDecoder│   │ (UDP 7705 자동 탐색)       │ │
│  └──────────┬───────────┘   └─────────────┬─────────────┘ │
│             ▼                             ▼               │
│  ┌──────────────────────────────────────────────────────┐ │
│  │ NavigationFusionEngine (carrotNavi 외부모니터 1순위)  │ │
│  │  • 20Hz → 60fps 보간 버퍼 (TelemetryInterpolator)     │ │
│  └──────────┬─────────────────────────────┬─────────────┘ │
│             ▼                             ▼               │
│  ┌────────────────────┐       ┌─────────────────────────┐ │
│  │ BirdEyeGLRenderer  │       │ Compose HUD Overlay     │ │
│  │ (OpenGL ES 3.0)    │       │  • 좌상단: TBT + 카메라   │ │
│  │  • 동일방향 차로만  │       │  • 상단: 연동 상태바      │ │
│  │  • 내비 차로 카펫   │       │  • 우측: 가감속/GAP/속도 │ │
│  │  • 박스 없는 3D차량 │       │  • 내차선 앞차/앞앞차만  │ │
│  └────────────────────┘       └─────────────────────────┘ │
└───────────────────────────────────────────────────────────┘
```

---

## 3. 통일 좌표계 규약 (Coordinate Convention)

openpilot 내부는 `modelV2.y`가 **+우측**, `radarState`/`liveTracks.yRel`이 **+좌측**으로 부호가 다릅니다.  
부호 혼동을 원천 차단하기 위해 **HUD 프로토콜 v1은 전 구간 단일 차량 좌표계**를 강제합니다.

| 축 | HUD JSON v1 (차량 기준) | OpenGL ES 3.0 월드 공간 | 변환식 |
|---|---|---|---|
| **전방/후방** | `+X` = 전방(m), `-X` = 후방(m) | `-Z` = 전방, `+Z` = 후방 | `z_gl = -x_car` |
| **좌측/우측** | `+Y` = 좌측(m), `-Y` = 우측(m) | `-X` = 좌측, `+X` = 우측 | `x_gl = -y_car` |
| **높이** | `+Z` = 위쪽(m) | `+Y` = 위쪽 | `y_gl = z_car` |

- `carrot_hud_bridge.py`에서 `modelV2`의 `position.y`, `laneLines[i].y`, `roadEdges[i].y`에 **부호 반전(`-y`)**을 적용해 송신하므로, 앱과 Mock 서버는 모든 좌표를 `+Y = 좌측`으로 일관되게 처리합니다.

---

## 4. `k8` 브랜치 `cereal` ↔ JSON v1 필드 매핑

| JSON v1 영역 | CarrotPilot `k8` 원본 소스 | 비고 |
|---|---|---|
| `ego.*` | `carState` (`vEgo`, `vCruise`, `steeringAngleDeg`, `gearShifter`, `leftBlinker`, `rightBlinker`, `leftBlindspot`, `rightBlindspot`, `leftLaneLine`, `rightLaneLine`, `aEgo`, `gasPressed`, `brakePressed`, `cruiseState.speedCluster`) | K8 PE 롱컨 기준 `vCruise`(km/h) 우선, 미설정(≥250) 시 `speedCluster` 폴백 |
| `control.*` | `selfdriveState` (`enabled`, `active`, `state`, `experimentalMode`), `carControl` (`latActive`, `longActive`), `modelV2.meta` (`laneChangeState`, `laneChangeDirection`, `desire`) | 자율주행 활성·차선변경 상태·의도 동기화 |
| `noa.*` | `/dev/shm/carrot-noa-state.json` | `k8` 모듈형 NOA/NOD 배지·상태·목표속도·팝업 연동 |
| `model.*` | `modelV2` (`position`, `laneLines[0..3]`, `laneLineProbs`, `roadEdges[0..1]`, `roadEdgeStds`) | 33포인트를 전방 `0~110m` 핵심 17샘플로 다운샘플링 + `-y` 변환 |
| `objects[]` | `radarState` (`leadOne`, `leadTwo`, `leadLeft`, `leadRight`, `leadCutInRisk`), `liveTracks.points` (`frontRadar`, `corner235`), `carState.stockDisplayIcons` (6구역: FF/LF/RF/LR/RR + 차종 `kind`) | 근거리 중복 트랙은 브릿지에서 거리·횡오프셋 기준 병합(최대 16대) |
| `navi.*` | `carrotMan` (`xTurnInfo`, `xDistToTurn`, `szTBTMainText`, `szPosRoadName`, `nRoadLimitSpeed`, `xSpdType`, `xSpdLimit`, `xSpdDist`, `szSdiDescr`, `nGoPosDist`, `nGoPosTime`, `trafficState`, `vehicleNaviJunction*`, `vehicleNaviSpeed`, `vehicleNaviCurve*`) | 앱에서 네이버내비 `NotificationListenerService` 결과와 실시간 융합 |

---

## 5. 하이브리드 내비게이션 융합 규칙 (`NavigationFusionEngine`)

1. **1순위 (메인) — CarrotPilot `k8` 외부모니터 내비 (`carrotNavi`, 포트 7714 / `cereal`):**
   - 당근 외부모니터/클러스터 수신기(`carrot_navi.py`)가 이미 수신·정규화해 `cereal` `carrotNavi` 토픽으로 퍼블리시하는 구조화 데이터를 `carrot_hud_bridge.py`가 그대로 전달합니다 (`source = "carrot_navi"`).
   - 안드로이드 알림 권한이나 텍스트 파싱 없이 **TBT 회전코드·남은거리·도로명, 권장 차로(`laneCurrent.available` / `count`), 고정식/신호/구간단속 카메라(`speed.sdi`·`section`), 신호등 잔여 초(`trafficSignal`), 경로 폴리라인(`route.polyline`)**을 최고 정확도로 사용합니다.
2. **2순위 (선택 폴백) — 안드로이드 네이버내비 `NotificationListenerService` (`com.nhn.android.nmap`):**
   - 외부모니터 내비 송신기를 켜지 않고 스마트폰에서 순정 네이버내비만 단독 실행한 경우에만(`3.5초` 이내 fresh & 설정에서 폴백 ON) TBT/단속카메라를 보완합니다.
3. **3순위 (기본 폴백) — `CarrotMan` & 순정 OEM (`vehicleNaviJunction*` / `vehicleNaviSpeed`):**
   - 외부 내비가 전혀 없는 상황에서도 차량 순정 분기/제한속도/커브 감속을 자동으로 표시합니다.
4. **3D 차로 경로 동기화:** 통합된 `turnType` 및 `laneGuidance.available`(권장 차로)을 3D 버드뷰 차선 바닥 파란 경로 카펫·전진 쉐브론·곡선 진출 화살표에 실시간 동기화합니다.

---

## 6. 20Hz → 60fps 부드러운 보간 전략

- 수신 주기는 20Hz(50ms 간격)이나 화면 렌더는 60fps(16.6ms)로 동작합니다.
- `TelemetryInterpolator`가 직전 프레임(`prev`)과 최신 프레임(`curr`) 사이를 경과 시간 비율 `alpha = clamp((now - currArrival) / 50ms, 0f, 1.15f)`로 보간:
  - **연속량(`vEgo`, `steerAngleDeg`, `pathY`, `lanes.y`, `objects[].dRel/yRel`)**: track `id` 매칭 기반 선형 보간(`lerp`), 신규 트랙은 150ms 페이드인, 소실 트랙은 250ms 페이드아웃.
  - **이산량(`gear`, `blinker`, `engaged`, `tbt`, `camera`)**: 최신 프레임 즉시 반영.
