# 로컬 E2E: 1·2단계 완료 기준

`scripts/e2e_local.sh` 하나로 로드맵 1단계(MVP)와 2단계 완료 기준을 로컬 Supabase와 에뮬레이터에서 재현하고 종료 코드로 판정한다. 실기기, Play 내부 테스트, 실제 Supabase 프로젝트·Google OAuth·메일 발송은 범위 밖이다.

## 실행

```sh
export JAVA_HOME=$(/usr/libexec/java_home -v 17) ANDROID_HOME=<Android SDK>
./scripts/e2e_local.sh                      # 마지막 줄 ALL PASS, exit 0
./scripts/e2e_local.sh MvpLocalSupabaseTest 'MainActivityTest#launchShowsEmptyStates'   # 일부만
```

1. `supabase status`로 스택을 확인하고, 꺼져 있으면 `supabase start`로 띄운다(키가 나오는 표준 출력은 버린다). 스크립트가 띄운 스택은 끝날 때 `supabase stop`으로 내린다.
2. `supabase db reset`으로 migrations만 남긴다. **스택의 데이터가 지워진다.** `E2E_RESET=0`이면 건너뛴다(`scripts/supabase_photo_upgrade_e2e.py --app`이 업그레이드한 스택을 그대로 쓸 때).
3. 스택 주소와 공개 anon 키를 환경 변수로만 빌드에 넘기고(`127.0.0.1` → `10.0.2.2`), Gradle 관리 에뮬레이터 `api34`에서 계측 테스트를 돌린다. 기본으로 꺼져 있는 이메일 가입도 이 빌드에서만 켠다(`LEAFDAM_EMAIL_SIGN_UP=true`, [auth-client.md](auth-client.md)). `AuthLocalSupabaseTest`가 화면에서 이메일로 가입하기 때문이다. 저장소에는 아무것도 쓰지 않는다.
4. JUnit XML을 python3로 XML 파싱해(줄 배치·CDATA와 무관) 테스트 하나씩 아래 표를 출력한다. 클래스는 소스의 `@Test` 목록 전체를, `Class#method`는 그 테스트 하나를 기대한다. 실패, 건너뜀, 돌지 않은 테스트, 소스에 없는 테스트가 하나라도 있으면 exit 1이다(줄마다 `실행/기대` 수, 예: `AccountSwitchTest: missing (1/4)`). XML이 아니거나, 테스트 케이스 밖의 결과 요소·모르는 결과 요소가 있거나, 스위트의 개수 속성이 테스트 케이스와 다르면 `report rejected: …`로 exit 1이다.
5. 러너 인자는 스크립트만 정한다. `E2E_ARGS`는 테스트가 읽는 인자만 받고 `log`, `class`, `size` 같은 러너 인자는 실행 전에 거부한다(exit 1). 러너의 `log=true`는 본문을 돌리지 않고 모든 테스트를 통과로 보고하므로, 명령줄 끝에 `log=false`를 둬 `gradle.properties`나 `ORG_GRADLE_PROJECT_` 값으로도 켜지지 않게 한다. 테스트 이름 인자는 `Class` 또는 `Class#method` 형식만 받는다.

| 변수 | 뜻 |
| --- | --- |
| `SUPABASE_BIN` | CLI 경로. 없으면 `supabase`, 그다음 `~/.local/bin/supabase` |
| `SUPABASE_WORKDIR` | 다른 디렉터리의 스택. 같은 `project_id` 스택을 다른 worktree가 쓰고 있으면 `supabase/`를 복사해 `project_id`와 포트를 바꾼 곳을 가리킨다 |
| `E2E_RESET` | `0`이면 초기화하지 않는다 |
| `E2E_ARGS` | 테스트가 읽는 계측 인자 `key=value`를 공백으로 구분해 더한다. 지금은 `legacyEmail`, `legacyPassword`, `legacyPath`(`PhotoUpgradeE2eTest`)만 받는다 |
| `E2E_REPORT` | 스택과 Gradle 없이 이 JUnit XML만 판정한다 |
| `E2E_SOURCES` | 테스트 소스 디렉터리(기본 `androidApp/src/androidTest/kotlin/app/leafdam`). `E2E_REPORT`와 함께일 때만 받는다 |

판정 회귀 검사: `./scripts/e2e_local_test.sh`(스택·에뮬레이터 없이 1초 안쪽, exit 0, 25건). 클래스 일부만 실행, 메서드 미실행, 건너뜀, 실패, 소스에 없는 테스트, 소스 없는 클래스, 요청 밖 실패, 보고서 없음, `<testcase>`와 같은 줄의 `<failure>`, 한 줄짜리 보고서, CDATA 안의 태그, XML 아님, 개수 불일치, 케이스 밖 `<error>`, 모르는 결과 요소, `E2E_ARGS`의 `log=true`·`class=`, 잘못된 테스트 이름, 실제 실행에서의 `E2E_SOURCES`를 가짜 보고서로 확인한다.

## 두 기기

기기 A(X)는 에뮬레이터의 실제 앱 화면이다. 기기 B(Y)는 같은 테스트 프로세스 안의 두 번째 클라이언트로, Room 파일, 사진 폴더, 세션(메모리 저장소의 별도 supabase-kt 클라이언트), 변경 큐가 모두 따로다. 비행기 모드는 에뮬레이터 전체를 끊으므로 Y의 HTTP도 끊긴다. 오프라인 동안 Y는 로컬에만 저장하고 연결이 돌아온 뒤 보낸다.

`MvpLocalSupabaseTest`는 X와 Y의 Room 행을 서버 ID로 이름 붙인 줄로 만들어(`plant`, `schedule`, `event`, `growth`, `photo`, 사진은 파일 SHA-256) 서버 `read_own_rows`의 살아 있는 행(사진은 Storage 객체 SHA-256)과 줄마다 비교한다. 세 곳이 같고 종류별 개수가 기대값과 같아야 통과한다. 서버 ID가 없는 행은 `unsent`로 나와 불일치가 된다. 2단계의 `ReinstallLocalSupabaseTest`는 같은 방식에 비료·분갈이 일정과 완료 기록을 더하고, 날짜(다음 예정일, 기록 날짜, 닫은·정한 예정일)와 시각(완료·취소·사진 추가 시각, 시간대)까지 줄에 넣는다.

## 시나리오와 결과 (1단계)

2026-12-21, dev `ab9e0f0` 위의 `ft/mvp-e2e`, 스크립트가 띄우고 내린 로컬 스택(CLI 3.7.0), API 34 에뮬레이터. 두 번 실행해 두 번 모두 36개 실행, 36개 통과, 건너뜀 0, exit 0이었다(Gradle 7분 59초, 8분 4초). 판정을 소스의 `@Test` 목록 기준으로 바꾸고 `closeDatabase()`를 고친 뒤 다시 실행해 36/36, exit 0(Gradle 8분 5초). 판정을 XML 파싱으로 바꾸고 러너 인자를 막은 뒤 다시 실행해 36/36, exit 0(Gradle 7분 57초). 아래 괄호는 실행/기대 수다.

| ID | 완료 기준 | 테스트 | 결과 |
| --- | --- | --- | --- |
| E-01 | 기기 A/B에서 등록·물주기·성장 사진 왕복 | `MvpLocalSupabaseTest#aPlantAWateringAndAGrowthPhotoGoFromEachDeviceToTheOther`: X의 식물·일정·완료·사진 기록이 빈 Y로, Y의 새 식물·완료·사진 기록이 X 화면으로. X·Y·서버 10행 일치, 사진 바이트 일치. `PullLocalSupabaseTest`, `PhotoLocalSupabaseTest` | PASS (3/3) |
| E-02 | 비행기 모드에서 완료·수정 → 재연결 후 두 기기 일치·중복 없음·실패 재시도 | `MvpLocalSupabaseTest#changesOnBothDevicesWhileXIsOfflineMeetOnceAfterAFailedSendGoesAgain`: X 오프라인 완료·장소 수정·메모, Y 식물·메모 추가. 재연결 뒤 X의 첫 물주기 전송은 503, "동기화 실패" 뒤 같은 request_id로 다시 보내 서버 1건. X·Y·서버 6행 일치. `SyncLocalSupabaseTest`(재시작 뒤 대기 유지, 응답 유실 재전송) | PASS (2/2) |
| E-03 | 같은 이력 동시 수정 | `ConflictLocalSupabaseTest` (CF-1, CF-4) | PASS (3/3) |
| E-04 | 오프라인 삭제 대 수정 | `DeleteConflictLocalSupabaseTest` (CF-2, CF-3) | PASS (4/4) |
| E-05 | 계정 전환·로그아웃·탈퇴 | `AuthLocalSupabaseTest`, `WithdrawalLocalSupabaseTest`, `AccountSwitchTest` | PASS (9/9) |
| E-06 | 새 기기 복원 | `PullLocalSupabaseTest`, `PhotoLocalSupabaseTest`, E-01의 빈 Y | PASS (3/3) |
| E-07 | 사진 권한 거부·업로드 실패 | `MainActivityTest#growthPhotoPickSurvivesCancelDenialUnreadableItemRecreateAndRestart`(읽기 권한 없는 항목), `PhotoLocalSupabaseTest`(업로드 끊김, 자동·수동 재시도) | PASS (2/2) |
| E-08 | 알림 권한 거부 시 오늘 할 일 표시, 허용 뒤 재부팅·시간대 변경 재계산 | `NotificationPermissionDeniedTest`(NT-01a: 실제 시스템 대화상자에서 거부, 오늘 할 일에 식물과 안내·"알림 설정 열기", 알림 0건, 재시작 뒤 다시 묻지 않음), `WateringRemindersTest`(부팅·시간대 방송 재예약) | PASS (12/12) |
| E-09 | 로그인 실패·네트워크 장애에 데이터 손실 없는 안내 | `MvpLocalSupabaseTest#aWrongPasswordAndASignInWithoutConnectionSaySoAndKeepEveryRecord`(틀린 비밀번호, 비행기 모드 로그인, 재시작 뒤 기록 유지, 연결 뒤 로그인하면 기록 1건이 서버로), `AuthLocalSupabaseTest`, `AccountScreenTest#aFailedSignInOrSignUpKeepsLocalRecordsAndWhatWasTyped`, `SyncLocalSupabaseTest` | PASS (6/6) |

표의 테스트 수는 시나리오끼리 겹친다(같은 테스트가 여러 기준을 보인다).

## 시나리오와 결과 (2단계)

로드맵 2단계 완료 기준을 E-10~E-13으로 나눠 위 1단계와 같은 실행에서 함께 판정한다. `ReinstallLocalSupabaseTest`가 2단계 기록 전부로 E-12·E-13을 한 흐름으로 보인다. 계정 A의 식물에 물주기·비료·분갈이 일정, 물주기 완료, 비료 완료, 완료 뒤 취소한 분갈이, 사진 있는 성장 기록을 두고, 계정 B의 식물은 로그아웃으로 숨긴 채 같은 기기에 둔다. A로 내보낸 뒤 앱 데이터를 모두 지우고(재설치 모사), A로 로그인하되 서버 읽기(`read_own_rows`)를 503으로 막아 파일만으로 되살린다.

2026-12-22, dev `bb42b16` 위의 `ft/phase2-e2e`, 로컬 스택 사본(CLI 3.7.0, `SUPABASE_WORKDIR`, 아래 주의), API 34 에뮬레이터. 전체 실행 1회 54개 실행, 54개 통과, 건너뜀 0, exit 0(Gradle 11분 21초). 1단계 E-01~E-09도 같은 실행에서 모두 PASS다.

| ID | 완료 기준 | 테스트 | 결과 |
| --- | --- | --- | --- |
| E-10 | 제안 주기를 거절해도 기존 일정 유지 | `SuggestionLocalSupabaseTest#rejectingASuggestionChangesNothingOnTheServerOrAnotherDevice`: 거절 뒤 X의 세 일정, 서버 일정 행(바이트 그대로), Y의 세 일정이 그대로이고 큐 0건. `CycleSuggestionTest`의 거절 뒤 재시작해도 그대로인 테스트와 거절하면 알림 시각도 그대로인 테스트 | PASS (3/3) |
| E-11 | 승인 후 양쪽 기기에 같은 일정 | `SuggestionLocalSupabaseTest#approvedSuggestionsReachTheServerOnceAndAnotherDevice`: 물주기·비료·분갈이 제안 승인이 서버에 한 번씩(버전 2), Y가 그 세 일정만 받고 X와 Y의 세 일정이 같음 | PASS (1/1) |
| E-12 | 내보낸 자료로 재설치 후 기록·사진·날짜 복원 | `ReinstallLocalSupabaseTest`: 복원 직후(큐가 보내기 전) A의 9행이 서버 id, 다음 예정일, 기록 날짜, 완료·취소 시각, 시간대, 사진 SHA-256까지 내보내기 전 X·Y·서버와 같고, 상세 화면에 예정일과 사진이 보임. `RestoreLocalSupabaseTest#recordsThatNeverLeftTheDeviceReachTheServerThroughTheRestore`, `AccountRestoreScreenTest#afterAReinstallTheSavedFileBringsBackTheRecordsAndThePhoto` | PASS (3/3) |
| E-13 | 중복·다른 계정 혼입 없음 | `ReinstallLocalSupabaseTest`: A의 파일에 B의 id와 두 계정의 사용자 id가 없음. 복원한 행은 기준 버전 없이 한 번씩 가고 서버가 같은 값으로 답해 서버 버전 그대로, 사진 객체 1개. 다음 받아 오기 `written=0`, 두 번째 복원은 `새로 복원할 기록이 없어요`, Y가 받을 것 없음. B로 다시 로그인하면 B의 2행만 받고 A의 파일은 거절, 두 계정의 기기·서버 행 그대로. `RestoreLocalSupabaseTest`, `AccountExportScreenTest#theSignedInAccountSavesOnlyItsOwnRecordsWhereThePickerSays`, `AccountRestoreScreenTest#anotherAccountsFileIsRefusedAndNothingIsRestored` | PASS (7/7) |

변이 확인: 복원이 분갈이 완료의 취소 시각을 버리게 `AccountRestore.kt`를 바꾸자 `ReinstallLocalSupabaseTest`가 복원 직후 비교에서 실패했다(`repotting ... -`, exit 1). 되돌리고 `cmp`로 원본과 같음을 확인했다.

## 주의

- **알림 권한 거부 테스트는 맨 앞에서만 돈다.** 허용된 런타임 권한을 회수하면 앱 프로세스가 죽고 계측도 함께 끝난다(API 34에서 `pm revoke` 직후 앱 PID가 사라짐을 확인). 그래서 `NotificationPermissionDeniedTest`는 권한을 한 번도 받지 않은 새 설치 프로세스가 필요하고, 스크립트가 필터 맨 앞에 둔다. 다른 클래스가 먼저 권한을 준 실행(예: 전체 `api34DebugAndroidTest`)에서는 건너뛴다.
- `*LocalSupabaseTest`와 `MvpLocalSupabaseTest`는 서버 설정이 없는 빌드(CI, 일반 Gradle 실행)에서 건너뛴다. 이 스크립트만 서버 설정을 넣고 건너뜀을 실패로 본다.
- 실제 재부팅은 하지 않는다. `WateringRemindersTest`가 부팅·시간대 방송을 받은 것처럼 재계산한다. API 26~33의 핵심 흐름은 [compatibility.md](compatibility.md)가 확인하고, 실기기는 확인하지 않았다.
- **앱 데이터 삭제는 테스트 프로세스 안에서 모사한다.** `pm clear`는 앱을 강제 종료하므로 같은 프로세스에서 도는 계측도 끝날 것이라 쓰지 않았다(측정하지 않음). `ReinstallLocalSupabaseTest`는 계정 클라이언트와 Room을 닫고 앱 데이터 폴더의 `databases`, `files`, `shared_prefs`, `no_backup`, `cache`를 비운 뒤 파일이 하나도 남지 않았음을 확인하고 앱을 다시 연다. 실제 삭제와 달리 런타임 권한, 예약된 알람, Keystore 키는 남는다(세션 파일이 지워져 키만으로는 로그인 상태가 돌아오지 않는다). 기기 Y는 이 다섯 폴더 밖(`app_e2e-reinstall-device-y`)에 두고, 내보낸 파일은 MediaStore 다운로드라 지워지지 않는다. 실제 시스템 선택기 대신 가짜 선택기가 그 다운로드를 돌려준다.
- 같은 `project_id` 스택을 다른 worktree가 쓰고 있으면 그 스택을 내리지 않는다. 위 2단계 결과는 `supabase/`를 프로필 임시 폴더에 복사해 `project_id`를 `leafdam-p2e2e`로, 포트를 567xx로 바꾼 사본에서 `SUPABASE_WORKDIR`로 실행했다. 사본의 `migrations`·`tests`는 `diff -r`로 worktree와 같다.
- 테스트 전용 `LeafdamEnvironment.closeDatabase()`는 진행 중인 알림 동기화가 끝날 때까지 기다린다. 시간대·시간 변경 방송이 아무 때나 동기화를 시작하는데, 그 중에 닫으면 동기화가 끊기고, 쿼리가 닫히는 연결 풀을 만나면 `Connection pool is closed`로 앱 프로세스가 죽어 남은 테스트가 돌지 않았다(전체 실행 1회, `WateringRemindersTest`).
