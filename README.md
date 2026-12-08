# CarrotHUD 3D — CarrotPilot (`k8`) + Naver Navi 3D Bird's-Eye View Android HUD

테슬라 FSD 스타일의 3D 버드뷰(Bird's-Eye View) 주행 HUD 안드로이드 앱 프로젝트입니다.  
**CarrotPilot (`k8` 브랜치)** 의 20Hz 실시간 `cereal` 주행 데이터와 **네이버내비(Naver Navi)** 길안내(TBT·단속카메라)를 결합하여 가로 모드 다크 테마 60fps UI로 렌더링합니다.

## 폴더 구조

```text
carrot-hud-3d/
├── docs/
│   ├── ARCHITECTURE.md              # 시스템 아키텍처, 좌표계 규약, 20Hz→60fps 보간, 하이브리드 내비 융합 설계
│   └── DESIGN_SPEC.md               # 다크 테마 Tesla-FSD 시안 컬러 팔레트 및 HUD 레이아웃 명세
├── protocol/
│   ├── hud_telemetry_v1.schema.json # WebSocket 20Hz 텔레메트리 공식 JSON Schema (k8 cereal 기준)
│   └── sample_frame_v1.json         # 검증용 샘플 1프레임 페이로드
├── android-app/                     # Android Native (Kotlin + Jetpack Compose + OpenGL ES 3.0)
│   ├── build.gradle.kts
│   ├── settings.gradle.kts
│   ├── gradle.properties
│   └── app/
│       ├── build.gradle.kts
│       └── src/main/
│           ├── AndroidManifest.xml  # 가로 고정, 인터넷/네트워크, NotificationListenerService 선언
│           └── java/com/carrothud/app/
│               ├── data/            # 프로토콜 모델, OkHttp WebSocket 클라이언트, 20->60fps 보간 버퍼
│               ├── navi/            # 네이버내비 NotificationListenerService 파서 & CarrotMan 융합기
│               ├── gl/              # 경량 OpenGL ES 3.0 3D 버드뷰 렌더러 (자차·차선·궤적·차량·화살표)
│               └── ui/              # Jetpack Compose HUD 오버레이 (TBT, 카메라 경고, 상태바, 계기판)
├── mock-server/                     # 20Hz Mock + K8 실주행 로그 리플레이 WebSocket 서버 및 3D 미리보기 렌더러
│   ├── mock_hud_server.py           # 가상 4시나리오 + --replay JSONL 스트리밍 서버 (ws://0.0.0.0:7720/ws/hud)
│   ├── extract_k8_log_to_jsonl.py   # CarrotPilot k8 rlog -> hud_telemetry_v1 JSONL 변환기
│   ├── k8_sample_1min.jsonl         # K8 PE 실주행 1분 세그먼트 (0000053a--aaecae762c--5, 1,200 frames)
│   ├── render_hud_preview_mp4.py    # JSONL -> 1280x720 20fps 3D HUD MP4 미리보기 렌더러
│   └── test_mock_server.py          # RFC-6455 WS / 스키마 / 리플레이 자동 검증 테스트
└── (콤마 기기 추가 설치 불필요 — 기존 포트 7000 /ws/compact_state 직결!)
```

## 빠른 실행

- **실차 바로 연결 (콤마 4 수정·설치 0개, 추가 CPU 부하 0%):**
  1. `android-app/app/build/outputs/apk/debug/app-debug.apk` 스마트폰 설치
  2. 같은 Wi-Fi/핫스팟에서 콤마 4 **UDP `7705` 자동 탐색**으로 IP 자동 발견 → **기존 포트 `7000` (`/ws/compact_state`) 직결** + **포트 `7714` (`/api/navi/latest`) 자동 보강**
  3. 수신 기능: 주행·차선·앞차/앞의 앞차 + 네이버지도 **1·2차 TBT, `turn_info` 차선별 방향 화살표 기반 추천차로, 실제 72포인트 GPS 경로 3D 투영, 도착 예정 시각, 구간단속 진행 바**

```powershell
# 오프라인 테스트용 PC Mock / K8 1분 실주행 리플레이 서버 (선택)
py -3.11 mock-server/mock_hud_server.py --host 0.0.0.0 --port 7720 --scenario auto
py -3.11 mock-server/mock_hud_server.py --host 0.0.0.0 --port 7720 --replay mock-server/k8_sample_1min.jsonl
py -3.11 mock-server/test_mock_server.py
```

## 단계별 개발 로드맵

- [x] **1단계:** 아키텍처 설계, 기술 스택 확정, 안드로이드 프로젝트 골격 및 JSON v1 프로토콜 스키마 정의
- [x] **2단계:** 로컬 20Hz Mock WebSocket 데이터 서버 구축 (가상 4시나리오 + 실주행 K8 JSONL `--replay`)
- [x] **3단계:** OpenGL ES 3.0 3D 버드뷰 프로토타입 구현 + APK 빌드 검증 + K8 실주행 1분 3D 미리보기 영상
- [x] **4단계:** 시안 동일 Jetpack Compose HUD 오버레이 전체 구현 + `k8` 외부모니터 `carrotNavi` 1순위 직결 + 선택형 네이버내비 알림 폴백 융합
- [x] **5단계:** Comma 4 **기존 포트 `7000` (`/ws/compact_state`) 네이티브 바이너리(`CVS1`/`CVB1`) 직결 디코더** 구현 및 실차 패킷 바이트 단위 검증 완료 (별도 콤마 브릿지 설치 불필요!)
