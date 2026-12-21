# 계정별 변경 큐와 재연결 전송

기록은 언제나 기기에 먼저 저장하고, 로그인한 계정의 기록이면 같은 트랜잭션에서 그 계정의 변경 큐에 넣는다. 큐는 연결돼 있을 때 서버의 `rpc/sync_write`(버전 비교·멱등 쓰기, [supabase-local.md](supabase-local.md))로 보낸다. 실시간 구독은 쓰지 않는다(SV-3). 사례 번호는 [sync-acceptance-scenarios.md](sync-acceptance-scenarios.md)다.

범위 밖: 삭제 충돌 확인 화면(CF-2·CF-3). 후속 카드다. 충돌 선택 화면(CF-1)과 같은 날 중복 완료(CF-4)는 [sync-conflicts.md](sync-conflicts.md), 다른 기기의 변경 내려받기와 새 기기 복원은 [sync-pull.md](sync-pull.md)다. 사진(메타데이터·파일)은 같은 큐로 보내며 [photo-storage.md](photo-storage.md)에 있다.

## 저장 구조 (Room V10~V12)

| 표 | 내용 |
| --- | --- |
| `sync_rows` | 기기 행 하나의 서버 `id`(기기가 만든 UUID)와 서버가 마지막으로 확인해 준 `server_version`. 키는 (서버 표 이름, 기기 키). 일정은 식물마다 하나라서 식물의 서버 `id`를 같이 쓴다. 내려받은 사진은 서버가 알려 준 객체 경로 `object_path`도 둔다(V12, [photo-storage.md](photo-storage.md)) |
| `sync_queue` | 서버가 아직 확인하지 않은 변경. 소유 계정, 서버 표, 기기 키, 식물, `request_id`, 처음 보낸 요청(보내기 전에는 비어 있음), 상태(`waiting`·`failed`·`conflict`, 사진만 `rejected`), 시도 횟수, 다음 시도 시각, 충돌 응답, `op`(`upsert`·`delete`, V11) |

마이그레이션 V9→V10(`MIGRATION_9_10`)은 두 표를 빈 채로 더하기만 한다. V10→V11(`MIGRATION_10_11`)은 `sync_queue`에 `op` 열을 더하고 기존 항목은 모두 `upsert`가 된다([sync-conflicts.md](sync-conflicts.md)). V11→V12(`MIGRATION_11_12`)는 `sync_rows`에 빈 `object_path` 열만 더한다. 셋 다 기존 행 값은 하나도 바꾸지 않는다.

| 기기 표 | 서버 표 | 보내는 열 |
| --- | --- | --- |
| `plants` | `plants` | `name`, `location` |
| `watering_schedules` | `watering_schedules` | `plant_id`, `interval_days`, `next_due_on` |
| `watering_events` | `care_events` | `plant_id`, `kind`, `occurred_at`, `recorded_on`, `recorded_zone_id`, `closed_due_on`, `due_after_on`, `canceled_at`, `corrected_at`. 처음 만드는 요청만 `request_id`(만든 요청)를 함께 보낸다 |
| `growth_records` | `growth_records` | `plant_id`, `record_date`, `memo`, `client_created_at`, `client_updated_at` (사진 제외) |
| `care_schedules` (V13) | `fertilizing_schedules`, `repotting_schedules` | `plant_id`, `interval_days`, `next_due_on`. 물주기 일정처럼 식물의 서버 `id`를 쓴다([care-schedules.md](care-schedules.md)) |
| `care_completions` (V13) | `care_completions` | `plant_id`, `care_type`, `occurred_at`, `recorded_on`, `recorded_zone_id`, `closed_due_on`, `due_after_on`, `canceled_at` |

## 큐에 넣는 규칙

- 식물·일정·물주기(완료·미루기·건너뛰기·정정·취소)·성장 기록을 저장하는 저장소 함수가 같은 트랜잭션에서 넣는다. 저장이 실패하면 큐 항목도 남지 않고, 큐 항목 없이 저장만 되는 경우도 없다.
- 항목의 소유자는 그 식물의 계정, 곧 저장할 때의 활성 계정으로 고정된다. 손님 기록은 넣지 않는다. 계정이 로그인하면 넘겨받은 손님 기록(AB-1)과 큐가 생기기 전에 저장된 그 계정 기록(V9)을 식물부터 넣는다. 다시 로그인해도 두 번 넣지 않는다.
- 아직 한 번도 보내지 않은 항목이 있는 행을 또 고치면 그 항목에 합친다. 보낼 때 그 순간의 행을 보내므로 오프라인에서 완료한 뒤 정정하면 서버에는 정정된 기록 한 건이 간다.

## 보내는 규칙 (`ChangeQueue`)

- 만든 순서대로 보낸다. 같은 행의 다음 변경은 앞 변경이 확인될 때까지 기다리고, 식물 아래 기록(일정·물주기·성장 기록)은 서버에 식물이 생긴 뒤에, 그리고 그보다 먼저 만든 식물 변경이 대기·실패 상태로 남아 있으면 그 변경이 확인된 뒤에 보낸다. 식물 변경이 오류 응답을 받으면 그 식물 아래 이후 기록도 식물 재시도를 기다린다(다른 식물의 행은 계속 보낸다). `식물 되살리기`가 서버에서 확인되기 전에 그 아래 기록이 먼저 가서 다시 충돌하지 않게 하기 위해서다([sync-conflicts.md](sync-conflicts.md)).
- 클라이언트 세션의 계정이 항목의 소유자일 때만 보낸다(I-2). 다른 계정 세션이면 아무것도 보내지 않고 요청도 만들지 않는다. 서버도 `row_data.user_id`가 세션과 다르면 거부한다.
- 처음 보낼 때 요청(`request_id`, 표, `base_version`, 행)을 큐에 저장한 다음 보낸다. 다시 보낼 때는 저장한 요청을 그대로 보내므로, 서버가 반영했는데 응답만 잃은 경우(SYNC-03a, SYNC-04) 서버는 기록해 둔 응답을 돌려주고 아무것도 다시 쓰지 않는다. 그 사이의 새 변경은 새 항목·새 `request_id`가 된다.
- 앱에서 지우는 기록은 같은 날 중복 완료의 `하나 지우기`(CF-4)뿐이다. 지운 행은 `op`이 `delete`인 항목(V11)이 되어 그 행의 서버 버전으로 보낸다. 서버에 간 적 없는 행이면 보내지 않는다([sync-conflicts.md](sync-conflicts.md)). 사진 빼기·바꾸기는 `upsert` 항목으로 넣고, 보낼 때 사진이 기기에 없으면 객체를 먼저 지운 뒤 메타데이터를 `delete`로 보낸다([photo-storage.md](photo-storage.md)).

| 결과 | 처리 | 화면 |
| --- | --- | --- |
| `applied` | 받은 `server_version`을 기록하고 항목을 지운다. 삭제였으면 `sync_rows`도 지운다. 이 기기가 이미 더 높은 버전을 알면 그 버전을 그대로 둔다(서버 버전은 행마다 올라가기만 하고, 재전송은 서버가 처음 기록한 응답을 받는다). 식물 되살리기 전에 보낸 요청이 이렇게 반영됐다고 밝혀지면, 그 버전 +2(삭제와 되살리기)가 되살리기 버전과 같을 때만 되살리기 버전도 기록한다(CF-3) | 표시 없음 |
| `conflict`, 서버 행이 보낸 값과 같음(삭제는 이미 삭제 표식) | `applied`와 같이 처리한다. 고를 것이 없다 | 표시 없음 |
| `conflict`, 식물 삭제로 거절했는데 응답의 식물 버전이 이 기기가 아는 식물 버전보다 낮음 | 식물이 되살아나기 전의 거절을 같은 `request_id`로 다시 받은 것이다(처음 응답을 잃은 경우). 서버는 거절에 아무것도 쓰지 않았으므로 새 `request_id`로 그 순간의 행을 이 기기가 아는 버전에 다시 만들어 바로 보낸다(CF-3) | 표시 없음 |
| 식물 `applied`에 `revived` 목록(되살리기) | 함께 살아난 행을 한 곳(`reconcileRevived`)에서 맞춘다. 삭제와 되살리기는 행 버전을 정확히 2 올리므로, 살아난 버전이 이 기기 상태의 기준 버전 +2이면 그 사이 아무도 쓰지 않은 것이다. 기준 버전은 보냈지만 응답을 못 받은 요청이면 그 요청의 `base_version`, 충돌을 고르는 중이면 충돌 응답의 버전, 아니면 이 기기가 아는 버전이다. +2이면 그 버전을 기록하고, 보냈지만 응답을 못 받은 요청은 쓰이지 않은 것이므로 새 `request_id`로 다시 만든다. +2가 아니면 응답을 못 받은 요청은 그대로 다시 보내 기록된 응답으로 정하고, 나머지 행은 아는 버전을 그대로 둔다(다른 기기의 수정은 CF-1) | 표시 없음 |
| `conflict` | 서버 응답(행·버전)을 항목에 남기고 더 보내지 않는다. 그 행의 이후 변경도 기다린다. 다른 행은 계속 보낸다. 기기 값은 그대로다(CF-1, CF-2). 사용자가 충돌 화면에서 고른다 | 동기화 충돌 |
| 오류 응답(4xx·5xx) | 실패로 두고 대기 뒤 다시 보낸다. 다음 항목은 계속 보낸다(식물 변경이면 그 식물 아래 이후 기록만 기다린다) | 동기화 실패 |
| 응답 없음(오프라인, 시간 초과, 응답 유실) | 실패로 두고 대기 뒤 다시 보낸다. 이번 회차는 멈춘다 | 동기화 실패 |

- **재시도 대기(D-2, 구현값):** 실패할 때마다 10초에서 두 배씩, 최대 30분(`syncRetryDelayMillis`). 횟수 제한은 없다. 사용자 결정이 나오면 이 함수만 바꾼다.
- **언제 보내나:** 앱이 화면에 있고, 계정이 로그인돼 있고(세션 갱신 실패 상태가 아니고), 기기에 네트워크가 있을 때(`ConnectivityManager` 기본 네트워크). 그 상태가 시작될 때(앱 진입, 재연결, 로그인) 대기 시간과 상관없이 전부 보내고 서버 변경을 한 번 내려받은 뒤([sync-pull.md](sync-pull.md)), 저장할 때마다, 그리고 가장 이른 재시도 시각에 보낸다(`syncWhileOnline`, `keepSending`). 앱이 화면에 없으면 보내지 않는다. 계정 화면의 "동기화 후 로그아웃"(CF-5)도 대기 시간 없이 바로 보낸다.

## 화면

서버가 확인하지 않은 기록 아래에 상태 한 줄을 보여 주고, 보내지면 바로 사라진다(Room 변경 구독).

| 상태 | 문구 |
| --- | --- |
| 대기 | 동기화 대기 · 이 기기에 저장됨 |
| 실패 | 동기화 실패 · 이 기기에 저장됨, 자동으로 다시 보내요 |
| 충돌 | 동기화 충돌 · 다른 기기에서 바뀐 기록이라 보내지 않았어요 |

홈의 식물 카드는 그 식물과 아래 기록 중 가장 나쁜 상태를, 식물 상세는 식물·일정·물주기 이력 줄·성장 기록마다 상태를 보여 준다. 손님 기록에는 표시가 없다.

## 테스트

| 테스트 | 실행 | 확인하는 것 |
| --- | --- | --- |
| `ChangeQueueRulesTest`, `SupabaseSyncServerTest`, `SyncTextTest` (shared, 호스트) | `./gradlew :shared:testAndroidHostTest` | 재시도 대기 값, 서버 열 이름·날짜 형식, 응답 읽기, 상태 합치기, 문구, HTTP 요청 모양(경로·세션·본문)과 응답·오류·무응답 구분 |
| `ChangeQueueTest` (shared, 기기) | `./gradlew :shared:api34AndroidDeviceTest` | 계정 기록만 큐에 들어가고 소유자 고정, 합치기, 오프라인 완료·정정 후 재연결 전송(SYNC-01·02), 응답 유실 재전송이 같은 요청이고 한 번만 쓰임(SYNC-03a·04), 충돌 보관과 같은 행만 보류, 다른 계정 세션으로 보내지 않음, 대기 시간이 두 배로 늘고 다른 행은 계속 감, 재시작 뒤 유지, 저장 즉시 전송과 대기 뒤 재시도, 연결·로그인 상태에 따른 전송 |
| `LeafdamMigrationTest` V9→V10 2개 | 같음 | V9 행 값 보존, 계정마다 자기 기록만 자기 큐로, 마이그레이션 누락 시 V9 파일 그대로 |
| `SyncStatusTest` (app, 기기) | `./gradlew :androidApp:api34DebugAndroidTest` | 가짜 서버로 오프라인 저장 → "동기화 대기", 서버 오류 → "동기화 실패", 재연결 → 한 번씩 전송되고 표시 사라짐 |
| `SyncLocalSupabaseTest` | `scripts/e2e_local.sh` | 로컬 Supabase와 에뮬레이터 실제 비행기 모드: 오프라인 완료·정정·이름 변경이 재시작 뒤에도 대기로 남고, 비행기 모드를 끄면 행마다 한 번씩 전송되어 서버에 물주기 1건(정정된 값)만 있음. 응답 유실 시 같은 요청을 다시 보내 서버 버전이 한 번만 오름 |

`scripts/e2e_local.sh`는 로컬 Supabase를 (꺼져 있으면) 띄우고 초기화한 뒤 1단계 시나리오 테스트와 `*LocalSupabaseTest` 클래스를 모두 돌리고, 건너뛴 테스트가 있으면 실패한다. 클래스 이름을 주면 그것만 돌린다(`scripts/auth_e2e_local.sh`는 `AuthLocalSupabaseTest`만). 시나리오 표는 [e2e-local.md](e2e-local.md)에 있다.
