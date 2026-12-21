# 비료·분갈이 일정과 완료 이력

물주기와 같은 방식으로 식물마다 비료 일정과 분갈이 일정을 하나씩 두고, 완료하면 이력을 남긴다. 기기에 먼저 저장하고 로그인한 계정이면 같은 변경 큐로 서버에 보낸다([sync-push.md](sync-push.md)). 날짜 규칙은 물주기의 WD-1~WD-7을 그대로 쓴다([watering-actions.md](watering-actions.md). 원 명세 `watering-date-timezone-rules.md`는 별도 문서 브랜치에 있다).

범위 밖: 관리 주기 제안(후속 카드), 비료·분갈이 알림(오늘 할 일에만 보인다. 물주기 알림 정책 NP는 그대로다), 미루기·건너뛰기·정정.

## 규칙

| 항목 | 비료 | 분갈이 |
| --- | --- | --- |
| 주기 | 1~365일 | 1~1095일(3년) |
| 다음 예정일 입력 | 오늘부터 0~365일 뒤 | 오늘부터 0~1095일 뒤 |
| 식물당 일정 | 1개 | 1개 |

- **완료:** 오늘 할 일에서 `비료 완료`·`분갈이 완료`를 누르면 지금 시각, 현재 시간대의 날짜와 시간대 이름(WD-1, WD-2), 닫은 예정일, 새 예정일을 이력에 남기고 일정을 `완료한 날 + 주기`로 옮긴다(WD-3). 열린 예정일만 닫을 수 있다. 두 번 눌러도 한 건이다(같은 id는 저장된 결과를 돌려주고, 이미 옮겨진 예정일은 아무것도 바꾸지 않는다).
- **취소:** 식물 상세의 `최근 비료 완료 취소`는 그 종류의 가장 최근 완료이고 일정이 그 완료가 정한 날짜 그대로일 때만 보인다. 묻고 나서 완료를 `취소됨`으로 남기고(지우지 않는다) 일정을 닫았던 예정일로 되돌린다.
- **오늘 할 일:** 오늘이거나 지난 예정일만, 식물·종류마다 한 번, 예정일이 이른 순서로 물주기 아래에 보인다. 지난 것은 완료할 때까지 `연체`로 남는다(WD-6). 날짜·시간대가 바뀌면 다시 계산한다(WD-7).
- **같은 날 두 번(CF-4):** 두 기기가 오프라인에서 같은 예정일을 완료하면 두 건 다 남고 충돌이 아니다. 식물 상세가 `같은 날 두 번 기록됨`을 보여 주고 `하나 지우기`로 나중 것(서버 id 순서, 모든 기기에서 같은 건)을 지운다. 일정은 그대로다.
- **식물 삭제(CF-3):** 식물을 지우면 두 일정과 이력도 지운다. 서버에는 식물 삭제 요청의 `children`에 담아 함께 보낸다. 다른 기기가 지운 식물을 `식물 되살리기`로 고르면 식물이 서버에서 되살아난 뒤에 그 아래 일정·완료(충돌 뒤 오프라인에서 저장한 것 포함)를 보낸다. 식물 전송이 실패하면 재시도 때도 식물이 먼저 간다([sync-conflicts.md](sync-conflicts.md)).

## 저장 구조

Room V13(`MIGRATION_12_13`)은 빈 표 두 개를 더하기만 하고 기존 표와 값은 바꾸지 않는다.

| 기기 표 | 서버 표 | 보내는 열 |
| --- | --- | --- |
| `care_schedules` (키: 식물, `care_type`) | `fertilizing_schedules`, `repotting_schedules` | `plant_id`, `interval_days`, `next_due_on`. 서버 `id`는 물주기 일정처럼 식물의 서버 `id`다 |
| `care_completions` | `care_completions` | `plant_id`, `care_type`(`fertilizing`·`repotting`), `occurred_at`, `recorded_on`, `recorded_zone_id`, `closed_due_on`, `due_after_on`, `canceled_at` |

서버(`supabase/migrations/20261221210000_care_schedules.sql`)는 세 표를 다른 동기화 표와 같게 만든다. 공통 열과 버전, 삭제 표식, RLS(본인 읽기·살아 있는 세션), 쓰기는 `rpc/sync_write`로만, 로그인 안 한 요청은 권한 없음. `read_own_rows`가 세 키를 더 돌려주고, `sync_write`는 세 표를 식물의 하위 행으로 다룬다(삭제된 식물 아래 쓰기는 충돌, 식물 삭제의 `children`, 되살리기). 탈퇴(`finish_withdrawal`)는 식물보다 먼저 지운다. 같은 `id`의 재전송은 `sync_write`의 요청 기록이 막으므로 `request_id` 열은 없다.

충돌 화면은 일정과 완료 기록을 통째로 나란히 보여 준다(`비료 일정`, `분갈이 기록` 등, CF-1). 삭제 충돌(CF-2·CF-3)도 다른 기록과 같다([sync-conflicts.md](sync-conflicts.md)).

## 테스트

| 테스트 | 실행 | 확인하는 것 |
| --- | --- | --- |
| `care_schedules.test.sql` (62개) | `supabase test db` | 표 구조·제약(주기 범위, 식물당 일정 1개, `care_type`), RLS·권한, `read_own_rows` 8개 키, 쓰기·버전·삭제 표식, 삭제된 식물 아래 쓰기 충돌, 식물 삭제의 `children`과 함께 삭제·되살리기, 탈퇴 삭제 |
| `CareRulesTest`, `CareTextTest` (shared, 호스트) | `./gradlew :shared:testAndroidHostTest` | 저장 값·한도, 서버 행 모양 왕복, 같은 날짜로 옮긴 일정은 충돌 아님, 읽을 수 없는 행 제외, 오늘 할 일 정렬, 같은 날 묶기, 문구 |
| `CareRepositoryTest`, `CareSyncTest` (shared, 기기) | `./gradlew :shared:api34AndroidDeviceTest` | 완료·재시도·취소 규칙과 재시작 뒤 유지, 계정 분리와 큐, 식물 삭제. 가짜 서버로 두 기기 왕복, 일정 충돌, 같은 날 두 번과 하나 지우기, 식물 삭제의 `children`, 삭제 취소 시 복원, 되살리기 전후에 저장한 일정·완료가 식물 전송(503 뒤 재시도 포함)보다 먼저 가지 않고 다시 고르지 않아도 감 |
| `LeafdamMigrationTest` V12→V13 3개 | 같음 | V12 행 값 그대로, 새 표는 비어 있음, 기다리던 V12 변경 뒤에 새 기록이 감, 마이그레이션 누락 시 V12 파일 그대로 |
| `CareScheduleTest` (app, 기기) | `./gradlew :androidApp:api34DebugAndroidTest` | 종류별 한도 오류, 오늘 할 일 표시·완료·취소, 날짜가 바뀌면 연체·오늘 재계산, 재시작 뒤 유지 |
| `CareLocalSupabaseTest` | `scripts/e2e_local.sh CareLocalSupabaseTest` | 로컬 Supabase와 에뮬레이터: 앱의 일정·완료가 새 서버 표로 가고 두 번째 기기가 받음, 그 기기의 취소와 식물 삭제가 서버와 앱에 반영, 다른 계정은 아무것도 못 읽음. 실제 `sync_write`로 되살리기: 충돌 뒤 저장한 분갈이 일정이 식물보다 먼저 가지 않고(식물 503 한 번), 식물·비료·분갈이가 모두 살아남 |
