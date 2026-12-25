# Android 8~13(API 26~33) 호환성 검사

앱은 Android 8.0(API 26)부터 지원하지만 Gradle 관리 에뮬레이터 테스트는 API 34에서만 돈다. `scripts/compat_matrix.py`가 API 26~33의 8개 버전에서 MVP 핵심 흐름을 확인하고 종료 코드로 판정한다. 실기기와 API 34 이상은 범위 밖이다.

## 실행

```sh
export JAVA_HOME=$(/usr/libexec/java_home -v 17) ANDROID_HOME=<Android SDK>
scripts/compat_matrix.py          # 8개 버전, 마지막 줄 ALL PASS, exit 0
scripts/compat_matrix.py 26 33    # 일부 버전만
scripts/compat_matrix_test.py     # 판정 규칙만 검사, 에뮬레이터 없이 1초 안쪽
```

SDK에는 `emulator`, `platform-tools`, `cmdline-tools/latest`와 버전마다 `system-images;android-<API>;default;<ABI>`가 있어야 한다. 이미지가 없으면 스크립트가 받을 명령을 알려 주고 끝난다. 이미지 8개는 약 28GB다. 에뮬레이터 포트는 `COMPAT_PORT`(기본 5650)로 바꾼다.

결과 표는 `build/compat/report.md`에 남는다. 버전별 테스트 출력, logcat, 등록된 알람, 다시 연 앱의 화면은 `build/compat/api<버전>/`에 있다.

Gradle 관리 에뮬레이터는 두 가지 이유로 쓰지 않는다. API 27부터만 지원하고, 실행이 끝나면 앱을 지운다. 그래서 앱을 멈췄다가 새 프로세스로 다시 여는 확인을 할 수 없다.

## 시나리오

버전마다 빈 에뮬레이터를 띄우고, 사진 한 장을 넣고, 다시 켠 뒤 시작한다. 칸 하나는 아래 테스트가 모두 돌고 통과해야 PASS다. 실패, 건너뜀, 돌지 않은 테스트가 하나라도 있으면 FAIL이고 exit 1이다.

| 시나리오 | 확인 |
| --- | --- |
| 설치·실행 | `adb install`. 런처 인텐트로 연 앱이 3초 뒤에도 실행 중. `MainActivityTest#launchShowsEmptyStates` |
| 식물 등록 | `CoreFlowTest`의 첫 테스트. `MainActivityTest#registerEditScheduleTodayAndRestartKeepEveryValue` |
| 물주기 완료 | `CoreFlowTest`의 첫 테스트. `MainActivityTest#completeSnoozeAndSkipFromTodayListAreKeptInHistoryAcrossRestart` |
| 성장 사진 | `CoreFlowTest`의 첫 테스트. 시스템 사진 선택기를 실제로 열어 고르고, 앱에 저장된 파일이 원본과 바이트까지 같다 |
| 재실행 뒤 유지 | 앱을 강제 종료하고 다시 연 뒤 `CoreFlowTest`의 둘째 테스트. 식물, 다음 물주기, 물주기 이력, 성장 기록, 사진이 그대로다 |
| 알림 예약 | `CoreFlowTest`의 두 테스트. `dumpsys alarm`에 다음 예정일 09:00 알람이 하나 있고, 강제 종료로 사라진 알람이 앱을 열면 돌아온다. `WateringRemindersTest`의 한 번만 예약, 재시작 뒤 재예약, 완료 뒤 이동 |
| 알림 허용 (API 33) | 새로 설치한 앱의 첫 일정 저장에서 시스템 대화상자의 허용을 누른다. 알림을 보낼 수 있고 알람이 등록된다 |
| 알림 거부 (API 33) | `NotificationPermissionDeniedTest`. 거부해도 일정이 저장되고, 오늘 할 일에 안내가 보이며, 다시 묻지 않는다 |

`CoreFlowTest`의 두 테스트는 스크립트가 넘기는 `freshInstall=true`가 있을 때만 이어진다. 다른 실행(예: `api34DebugAndroidTest`)에서는 첫 테스트만 돌고 기록을 지운다.

## 결과

2026-12-25, dev `c6928a0` 위의 `a0c0fc4`, `default` arm64-v8a 이미지. 한 번의 실행으로 8개 버전 모두 통과했다(exit 0, 약 27분). "–"는 그 버전에 없는 시나리오다.

| API | 설치·실행 | 식물 등록 | 물주기 완료 | 성장 사진 | 재실행 뒤 유지 | 알림 예약 | 알림 허용 | 알림 거부 | 알람 허용 지연 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 26 | PASS | PASS | PASS | PASS | PASS | PASS | – | – | 1d22h49m |
| 27 | PASS | PASS | PASS | PASS | PASS | PASS | – | – | 1d22h46m |
| 28 | PASS | PASS | PASS | PASS | PASS | PASS | – | – | 1d22h44m |
| 29 | PASS | PASS | PASS | PASS | PASS | PASS | – | – | 1d22h41m |
| 30 | PASS | PASS | PASS | PASS | PASS | PASS | – | – | 1d22h38m |
| 31 | PASS | PASS | PASS | PASS | PASS | PASS | – | – | 1h0m |
| 32 | PASS | PASS | PASS | PASS | PASS | PASS | – | – | 1h0m |
| 33 | PASS | PASS | PASS | PASS | PASS | PASS | PASS | PASS | 1h0m |

## 버전마다 다른 점

- **알람이 늦을 수 있는 시간.** 표의 "알람 허용 지연"은 예약한 알람을 시스템이 미뤄도 되는 한도다. API 26~30에서는 남은 시간의 75%라서, 3일 뒤 09:00 알람은 약 2일까지 늦을 수 있다. API 31부터는 1시간이다. 알람이 15시간 넘게 밀리면 예정일이 지나고, 그 회차 알림은 오지 않는다(NP-3). 정확한 알람을 쓰지 않기로 한 정책(NP-5, [notifications.md](notifications.md))의 결과다. 실제로 얼마나 늦는지는 재지 않았다.
- **사진 선택기.** 이 에뮬레이터 이미지에서 API 26~32는 문서 선택기(`ACTION_OPEN_DOCUMENT`)를, API 33은 사진 선택기(`ACTION_PICK_IMAGES`)를 연다. 저장소 권한은 어느 버전에서도 묻지 않는다.
- **사진이 없던 기기의 첫 사진.** API 29와 30의 문서 선택기는 사진이 한 장도 없을 때의 상태를 기억해, 첫 사진을 넣어도 기기를 다시 켤 때까지 "No items"를 보인다. 앱 없이 선택기만 열어도 같다. 스크립트가 사진을 미리 넣고 기기를 다시 켜는 이유다.

## 확인하지 않은 것

- 실기기, 재부팅 뒤 재예약, 예약한 알람이 울려 알림이 뜨는 것은 확인하지 않았다. `WateringRemindersTest`는 시계 값을 옮겨 알림 표시를 확인한다.
- Google Play가 있는 Android 12 이하 휴대폰은 [업데이트로 받은 사진 선택기](https://developer.android.com/training/data-storage/shared/photo-picker)를 열 수 있다. `default` 이미지에는 Google Play가 없어 확인하지 않았다.
- 시간대 변경 테스트 2개는 표에 없다. API 26과 27의 셸에는 시간대를 바꾸는 명령(`cmd alarm set-timezone`)이 없다.
- `MainActivityTest`의 사진 테스트 3개는 표에 없다. 앱이 저장소 권한 없이 미디어 저장소에 이미지를 넣을 수 있는 API 29부터 돈다.
