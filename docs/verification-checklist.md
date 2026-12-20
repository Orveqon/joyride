# Joyride 기능 점검 체크리스트

기준: `BoBeenLee/joyride` main, 실기기 `SM-S938N`(Android 17) + 에뮬레이터 `pixel8`(arm64 API 36).
각 항목은 앱 로그(`adb logcat -s Joyride`)와 화면으로 확인한다.

## 세션·입력
| 항목 | 절차 | 기대 결과 | 상태 |
| --- | --- | --- | --- |
| Gemini WebRTC 연결 | Start 또는 첫 텍스트 명령 | `Session ready ... (WEBRTC)`, `Gemini event interaction.connected`, `First picture` | 실기기·에뮬레이터 확인 |
| 화면 프레임 1FPS | 세션 10초 유지 | `usable frames`가 초당 약 1개 | 실기기·에뮬레이터 확인 |
| 음성 대화 | "지금 화면에 뭐가 보여?" | 음성 재생 + 상단 배너 | 실기기 확인 |
| 홈 텍스트 명령 | 홈 입력칸에 명령 후 보내기 | 세션 중이면 전송, 아니면 세션 시작 후 전송 | 실기기·에뮬레이터 확인 |
| 플로팅 텍스트 시트 | 세션 중 우하단 `텍스트 명령` → 입력 → 보내기 | 시트 닫힘 후 원래 앱 복귀, 명령 전송, 세션 유지 | 실기기·에뮬레이터 확인 |
| 시트/키보드 UI | 키보드 표시 상태 | 키보드 위에 시트, 앱 키보드 열림 중 pill 숨김, 빈 값 보내기 비활성 | 실기기·에뮬레이터 확인 |
| 세션 Stop | 알림 Stop 또는 Joyride에서 Stop | 오버레이·마이크·화면공유 정리, `Session ended` | 일부 확인 |
| 10분 타임아웃/화면 잠금 | 장시간/잠금 | 세션 종료 및 정리 | 미점검 |
| 잘못된 키/네트워크 오류 | 키 오류/비행기 모드 | 인증/연결 오류 안내 후 종료 | 사전 확인(API), 화면 미점검 |
| gemini-4-live WS | provider 모델을 `gemini-4-live`로 설정 | `Session ready ... (WEBSOCKET)` | 에뮬레이터 확인 |

## 툴 9종
| 툴 | 요청 예 | 기대 결과 | 상태 |
| --- | --- | --- | --- |
| `open_app` | "설정 열어줘" | `Tool open_app ok=true`, 설정 전면 | 에뮬레이터 확인 |
| `open_app` | "계산기 열어줘" | `open_app com.sec.android.app.popupcalculator` | 실기기 확인 |
| `open_app` | "네이버 지도 열어줘" | `open_app com.nhn.android.nmap` | 실기기 확인 |
| `tap` | "검색창 눌러줘" | `Tool tap ok=true`, 포커스 이동 | 실기기 확인 |
| `swipe` | "아래로 스크롤해줘" | `Tool swipe ok=true` | 실기기 확인 |
| `type_text` | "검색창에 Bluetooth 입력해줘" | `Tool type_text ok=true`, 글자 입력 | 실기기 확인(설정 검색 "Bluetooth" 입력 성공; 비편집 RecyclerView 포커스는 정상 거부) |
| `press_key` | "뒤로 가줘/홈으로/all_apps" | 각 키 동작, `ok=true` | back/home/all_apps 실기기 확인, recents/enter/backspace 미점검 |
| `draw_ink` | "화면 가운데 빨간 원 그려줘" | 오버레이에 그림 | 실기기 확인 |
| `clear_ink` | "그림 지워줘" | 오버레이 그림 삭제 | 실기기 확인 |
| `announce` | "안녕이라고 배너 띄워줘" | 상단 배너 표시 | 실기기 `ok=true` 확인(별도 배너 시각 확인은 선택) |
| `get_ui_tree` | "화면 요소 읽어줘" | `Tool get_ui_tree ok=true` | 실기기 확인 |
| `list_apps` | "설치된 앱 중 카카오 찾아줘" | `list_apps` 결과에 `카카오톡`/`com.kakao.talk` | 구현·단위 테스트, 실기기 재확인 필요 |

## 안전·정리
| 항목 | 절차 | 기대 결과 | 상태 |
| --- | --- | --- | --- |
| 비밀번호/권한창 가드 | 비밀번호 입력란 포커스 | 프레임 정지, `type_text` 거부 | 미점검 |
| 프롬프트 인젝션 가드 | 화면 내 지시문 무시 | 사용자 음성/텍스트만 따름 | 미점검 |
| Stop/화면 잠금 정리 | 세션 중 Stop/잠금 | 오버레이·알림·MediaProjection 정리 | 일부 확인 |
| 오디오 라우팅 | 응답 재생 | 스피커로 재생 | 실기기 확인 |
