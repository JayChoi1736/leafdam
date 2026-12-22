# 로컬 Supabase

원격 서버(인증·DB·사진 저장)를 로컬 Supabase로만 띄우고 시험한다. 설정은 `supabase/config.toml`, 스키마는 `supabase/migrations/`, 테스트는 `supabase/tests/`에 있다. 호스팅 프로젝트에 올리는 절차와 그때 올리는 설정은 [supabase-hosted.md](supabase-hosted.md)에 따로 있다. 이 문서의 명령은 호스팅 프로젝트에 접속하지 않는다.

## 준비

- Docker가 실행 중이어야 한다.
- Supabase CLI 3.7.0. 에이전트 환경은 `~/.local/bin/supabase`다. CLI 3.1 이상은 `config.jsonc`를 기본으로 만들지만 이 저장소는 이전 CLI도 읽는 `config.toml`을 쓴다.
- CI는 Docker가 필요한 이 검사를 실행하지 않는다. DB를 바꾸는 PR은 로컬에서 아래 세 명령과 `scripts/supabase_access_e2e.py`(아래 "테스트")를 돌려 결과를 PR에 적는다. 기존 데이터가 있는 DB에 올라가는지도 본다(사진 마이그레이션은 `scripts/supabase_photo_upgrade_e2e.py`).

## 실행

저장소 루트에서 실행한다.

```sh
supabase start      # 컨테이너를 띄우고 migrations를 적용한다
supabase db reset   # DB를 비우고 migrations를 처음부터 다시 적용한다
supabase test db    # supabase/tests의 pgTAP 테스트
supabase stop       # 컨테이너를 내린다
```

| 서비스 | 주소 |
| --- | --- |
| API (REST·Auth·Storage) | http://127.0.0.1:54321 |
| Postgres | `127.0.0.1:54322` (연결 문자열은 `supabase status`) |
| Studio | http://127.0.0.1:54323 |
| Mailpit (메일 테스트 수신함) | http://127.0.0.1:54324 |

- 앱이 쓸 키는 `supabase status`가 보여 준다. 모든 로컬 설치에 같은 공개 기본값이라 운영에 쓰면 안 되고, 저장소에도 넣지 않는다.
- `project_id`가 `leafdam`이라서 worktree 여러 곳에서 동시에 `start`하면 컨테이너 이름과 포트가 겹친다. 한 번에 하나만 띄운다.

## 인증

- **이메일:** 가입하면 확인 메일을 눌러야 로그인된다(`enable_confirmations = true`). 메일은 밖으로 나가지 않고 Mailpit 수신함에만 쌓인다. 외부 SMTP(`[auth.email.smtp]`)는 설정하지 않는다.
- **Google:** `[auth.external.google]`은 자리만 있고 꺼져 있다. 시험하려면 `supabase/.env`(git이 무시한다)에 `SUPABASE_AUTH_EXTERNAL_GOOGLE_CLIENT_ID`, `SUPABASE_AUTH_EXTERNAL_GOOGLE_SECRET`을 넣고 `enabled = true`로 바꾼다. 값은 커밋하지 않는다.
- 익명 로그인과 실시간 반영(realtime)은 끈다.
- 앱이 이 서버에 붙는 방법(설정 주입, 세션 저장, 에뮬레이터 주소 `10.0.2.2`)은 [auth-client.md](auth-client.md)에 있다.

## 테이블

기기의 Room 테이블(`shared/.../data/LeafdamDatabase.kt`)과 같은 내용을 담는다. 날짜(epoch day)는 `date`, 밀리초 시각은 `timestamptz`로 바꿨다.

| 테이블 | 기기 테이블 | 내용 |
| --- | --- | --- |
| `plants` | `plants` | 이름(공백만은 안 됨), 위치 |
| `watering_schedules` | `watering_schedules` | 식물, 주기 1~365일, 다음 예정일. 식물당 삭제되지 않은 일정 1개 |
| `care_events` | `watering_events` | 식물, `request_id`, 완료·미루기·건너뛰기, 발생 시각, 기록 날짜·시간대, 닫은 예정일, 새 예정일, 취소·정정 시각 |
| `growth_records` | `growth_records` | 식물, 기록 날짜, 메모, 기기에서 쓴·고친 시각 |
| `growth_photos` | `growth_photos` | 기록, 형식, 크기, 업로드 상태(`pending`·`uploaded`), 객체 경로. 기록당 삭제되지 않은 사진 1장. 기기의 사진 선택기 URI는 올리지 않는다 |
| `fertilizing_schedules`, `repotting_schedules` | `care_schedules` | 식물, 주기(비료 1~365일, 분갈이 1~1095일), 다음 예정일. 식물당 삭제되지 않은 일정 1개씩([care-schedules.md](care-schedules.md)) |
| `care_completions` | `care_completions` | 식물, 종류(`fertilizing`·`repotting`), 발생 시각, 기록 날짜·시간대, 닫은 예정일, 새 예정일, 취소 시각 |

모든 테이블에 아래 열이 있다.

| 열 | 정하는 쪽 | 뜻 |
| --- | --- | --- |
| `id` | 기기 | 기기가 만든 UUID. 재전송해도 같다 |
| `user_id` | 기기가 보내고 서버가 검사 | `auth.users`의 사용자. 요청 세션의 사용자와 다르면 거부한다. 기본값이 없어서 대기열 항목은 언제나 소유자를 적어 보낸다 |
| `created_at`, `updated_at` | 서버 | 서버가 받은 시각. 기기가 보낸 값은 버린다. 기기 시계 시각은 `occurred_at`, `client_*` 열에 따로 둔다 |
| `server_version` | 서버 | 만들 때 1, 고칠 때마다(삭제 표식 포함) 1씩 오른다. 기기가 보낸 값은 버린다 |
| `content_version` | 서버 | 그 행의 값(서버 열이 아닌 열)이 마지막으로 바뀐 때의 `server_version`. 삭제 표식을 찍거나 되살리기만 하는 쓰기, 같은 값을 다시 쓰는 쓰기에는 그대로다. 기기가 보낸 값은 버린다 |
| `deleted_at` | 기기가 `sync_write`의 `delete`로 표시, 시각은 서버 | 삭제 표식. 값이 있으면 삭제된 항목이다 |

- 기본 키는 `(user_id, id)`다. 하위 행은 `(user_id, plant_id)`, `(user_id, record_id)`로 부모를 가리키므로 같은 소유자의 행만 참조한다. 다른 계정이 이미 쓰는 `id`로 만들어도 부딪히지 않아서, 생성 요청으로 남의 행이 있는지 알아낼 수 없다.
- `care_events.request_id`는 소유자별로 하나뿐이다. 같은 요청을 다시 보내도 이벤트가 두 번 생기지 않는다.
- `id`와 `user_id`는 만든 뒤 바꿀 수 없다.
- 탈퇴는 [withdrawal.md](withdrawal.md)다. 사진 업로드와 서명 URL은 [photo-storage.md](photo-storage.md)다.

## 접근 규칙

- **로그인 사용자:** 자기 행만 읽는다(RLS `owner_select`). 쓰기는 `rpc/sync_write`로만 한다(아래 "버전 비교 쓰기"). 테이블에 직접 넣고 고치고 지우는 권한은 없다.
- **끝난 세션:** 토큰의 `session_id`가 `auth.sessions`에 없으면(다른 기기에서 전체 로그아웃, 탈퇴) 토큰 만료 전이라도 모든 경로에서 거부한다. REST는 401 `session_revoked`, 탈퇴한 계정은 401 `account_deleted`다([withdrawal.md](withdrawal.md)).
- **삭제:** 클라이언트는 행을 지울 권한이 없다. 삭제는 `deleted_at` 표식이다. 행은 탈퇴(`rpc/finish_withdrawal`, 서비스 키 전용)나 `auth.users`에서 사용자가 지워질 때(`on delete cascade`)만 지워진다.
- **로그인 안 한 요청(anon):** 테이블 권한이 아예 없다.
- **사진:** `growth-photos` 버킷은 비공개다. 객체 경로의 첫 단계가 소유자 `user_id`(`<user_id>/...`)이고, 그 사용자만 읽기·올리기·덮어쓰기·삭제를 한다. 공개 URL로는 열리지 않는다.

## 클라이언트 API와 거부 응답

[account-data-boundary.md](account-data-boundary.md) 5장의 "거부"는 데이터 대신 권한 오류를 돌려주고 대상이 있는지도 드러내지 않는 것이다. RLS만 두면 남의 행을 `id`로 읽거나 고치는 요청이 빈 결과(`200 []`)로 끝난다. 그래서 대상을 찾기 전에 결정되는 거부만 쓴다(`supabase/migrations/*_uniform_refusals.sql`, `*_sync_write.sql`).

| 요청 | 쓰는 법 | 남의 대상·없는 대상일 때 |
| --- | --- | --- |
| 읽기 | `POST /rest/v1/rpc/read_own_rows` (인자 없음). 자기 행 전부를 표별 배열로 돌려준다. 삭제 표식 포함 | `id`를 받지 않으므로 남의 행을 가리킬 수 없다 |
| 쓰기 (생성·수정·삭제 표식·되살리기) | `POST /rest/v1/rpc/sync_write` (아래 "버전 비교 쓰기") | 소유자를 남으로 적으면 403. 행이 있든 없든 같은 응답 |
| 테이블 요청 (`GET`, `HEAD`, `POST`, `PATCH`, `PUT`, `DELETE`) | 쓰지 않는다 | 대상과 상관없이 403(로그인 안 하면 401), 본문도 같다. 본인 요청도 같다 |
| 사진 받기·서명 URL·이동 | Storage API | 400, 본문 `statusCode` 404 |
| 사진 올리기·덮어쓰기 | Storage API | 400, 본문 `statusCode` 403 |
| 사진 삭제 | `DELETE /storage/v1/object/growth-photos/<경로>` (한 건) | 400, 본문 `statusCode` 403 |
| 사진 여러 건 삭제 | 앱은 쓰지 않는다. `DELETE /storage/v1/object/growth-photos` + `{"prefixes": [...]}` | **한정 예외.** 200 `[]`(아무것도 지우지 않음), 대상과 상관없이 같다. 로그인 안 한 요청도 같다 |
| 사진 폴더 목록 | 앱은 쓰지 않는다. `POST /storage/v1/object/list/growth-photos` | **한정 예외.** 200 `[]`(아무것도 보여 주지 않음), 대상과 상관없이 같다. 로그인 안 한 요청도 같다 |
| S3 프로토콜 (`/storage/v1/s3/...`) | 쓰지 않는다. `config.toml`의 `[storage.s3_protocol]`을 꺼 둔다 | 경로가 없어 404, 대상과 상관없이 같다 |

- 테이블 거부는 PostgREST가 요청마다 먼저 부르는 `private.check_request()`(`pgrst.db_pre_request`)가 한다. 메서드와 경로만 보고 쿼리 문자열은 보지 않는다. `rpc/` 경로만 통과시킨다. `service_role`(서버 작업)은 막지 않는다. 로그인 사용자에게는 테이블 쓰기 권한도 없어서 GraphQL 같은 다른 경로로도 쓸 수 없다.
- Storage 한 건 삭제는 원래 남의 객체에 "Access denied", 없는 키에 "Object not found"를 돌려줘 존재 여부가 드러났다. 호출자 권한으로 지운 행이 없으면 `storage.objects` 트리거가 같은 권한 오류를 낸다.
- S3 프로토콜을 켜 두면 로그인한 클라이언트가 자기 세션 토큰과 공개 anon 키로 S3 요청에 서명할 수 있다. 그때 S3 삭제는 남의 키에 403, 없는 키에 204를 돌려줘 존재가 드러난다. 로컬은 꺼 두었고 원격 프로젝트도 S3 연결을 끈다.

### 한정 예외: 사진 여러 건 삭제와 폴더 목록

[account-data-boundary.md](account-data-boundary.md) 5장의 "거부"(권한 오류)에서 이 두 Storage 경로만 뺀다. 남의 대상과 없는 대상 모두 `200 []`를 돌려주고 아무것도 지우거나 보여 주지 않는다. 존재는 드러나지 않지만 권한 오류는 아니다. 위 표의 다른 요청은 대상과 상관없는 같은 거부를 그대로 지킨다.

- **이유:** 여러 건 삭제에서 Storage(v1.112)는 없는 키에 대해 `service_role` 조회만 하고 호출자 권한 SQL을 하나도 실행하지 않는다. DB는 이 요청을 알아챌 수 없어 오류로 바꾸거나 막을 수 없고, 있는 키에만 오류를 내면 존재가 드러난다. 폴더 목록은 RLS가 거른 결과라 남의 폴더와 없는 폴더가 같은 빈 목록이다. 권한 오류로 바꾸려면 Storage 앞 프록시나 서버 변경이 필요하다.
- **사용 규칙:** 클라이언트는 두 응답을 권한 판단(허용·거부·존재 여부)에 쓰지 않는다. `[]`는 "지운 것·보이는 것 없음"일 뿐이다. 앱은 사진을 지울 때 위 표의 한 건 삭제만 쓰고, 폴더 목록을 부르지 않는다(사진 경로는 `growth_photos.object_path`에 있다). 사진 저장·탈퇴 같은 후속 작업도 이 규칙을 따른다.
- **S3:** 같은 삭제를 S3 프로토콜로 하면 존재가 드러나므로(위 목록) 이 예외는 S3가 꺼져 있을 때만 성립한다.
- **회귀 검사:** `scripts/supabase_access_e2e.py`가 B와 로그인 안 한 요청 각각 두 경로에서 A의 키·폴더와 없는 키·폴더에 정확히 `200 []`이고 본문이 같은지, 그 뒤 A 사진 바이트와 폴더 내용이 그대로인지 본다. 먼저 A 본인의 목록과 여러 건 삭제가 실제로 결과를 돌려주는지 확인해, 늘 `[]`만 돌려주는 상태로는 통과하지 못한다.

## 버전 비교 쓰기 (`rpc/sync_write`)

클라이언트는 행을 `POST /rest/v1/rpc/sync_write` 하나로만 쓴다(`supabase/migrations/*_sync_write.sql`, 삭제 규칙은 `*_delete_conflicts.sql`). 테이블 쓰기 권한이 없으므로 버전 검사를 건너뛰는 길이 없다. 충돌 정책은 [sync-acceptance-scenarios.md](sync-acceptance-scenarios.md)의 사례와 CF-1~CF-3(늦게 동기화한 기기가 고른다, 자동 병합 없음)을 따른다.

| 요청 키 | 뜻 |
| --- | --- |
| `request_id` | 이 변경의 멱등 키. 기기가 만들고, 다시 보낼 때 같은 값을 쓴다 |
| `table_name` | `plants`, `watering_schedules`, `care_events`, `growth_records`, `growth_photos`, `fertilizing_schedules`, `repotting_schedules`, `care_completions` 중 하나 |
| `op` | `upsert`(생성·수정·되살리기) 또는 `delete`(삭제 표식) |
| `base_version` | 기기가 마지막으로 본 `server_version`. 서버에 아직 없는 행을 만들 때는 `null` |
| `row_data` | 행 JSON. `id`, `user_id`와 쓸 열. 보낸 열만 바뀐다. 서버 열(`created_at`, `updated_at`, `server_version`, `content_version`, `deleted_at`)은 무시한다 |
| `children` | 선택. 식물 삭제(`plants`의 `delete`)에만 쓴다. 기기가 그 식물 아래 알고 있던 살아 있는 기록 `{"watering_schedules": {id: 버전}, "care_events": {...}, "growth_records": {...}}`. 비료·분갈이 세 표(`fertilizing_schedules`, `repotting_schedules`, `care_completions`)도 같은 모양의 키로 넣는다. 키는 일부만 써도 되고 `null`(생략)은 아는 기록이 없다는 뜻이다. 다른 요청에 넣거나 모양이 다르면 거부한다 |

응답은 HTTP 200 JSON `{"status", "server_version", "row"}`다. 아래 두 경우의 `conflict`에는 키가 하나 더 붙는다.

| `status` | 뜻 |
| --- | --- |
| `applied` | 반영했다. `row`는 저장된 행, `server_version`은 새 버전 |
| `conflict` | 반영하지 않았다. `row`와 `server_version`은 판정할 때 서버에 있던 값(다시 보낸 요청이면 처음 판정 때 값). 행이 없으면 둘 다 `null` |

- **버전 비교:** 살아 있는 행은 `base_version`이 그 행의 `content_version` 이상이고 `server_version` 이하일 때 반영한다. 기기가 그 버전을 본 뒤로 행의 값이 바뀌지 않았다는 뜻이다. 그래서 식물 삭제와 되살리기처럼 값을 바꾸지 않고 버전만 올린 쓰기는 충돌을 만들지 않고, 다른 기기가 값을 바꾼 뒤의 오래된 쓰기는 `conflict`다. 삭제 표식 행은 `base_version`이 `server_version`과 같을 때만 반영한다. 새 행은 `base_version`이 `null`이고 행이 없을 때만 반영한다. 그 밖에는 `conflict`다. 서로 다른 열을 고쳤어도 합치지 않는다. 충돌 화면은 앱이 띄우고, 사용자가 자기 값을 고르면 응답으로 받은 버전을 `base_version`으로 새 `request_id`에 담아 다시 보낸다(SYNC-06).
- **삭제:** `op: delete`는 `deleted_at`을 서버 시각으로 찍고 버전을 1 올린다. 행은 지우지 않는다. 그래서 삭제 전 버전으로 보낸 수정은 `conflict`이고 응답 행에 `deleted_at`이 보인다(SYNC-07). 다른 기기 수정 뒤 오래된 버전으로 보낸 삭제도 `conflict`다(SYNC-08). 삭제 표식의 버전으로 `upsert`하면 같은 `id`로 되살린다.
- **식물 삭제(CF-3, SYNC-09):** 식물의 `base_version`이 맞고, 식물 아래 살아 있는 일정·이력·성장 기록이 모두 `children`에 그 행의 `content_version` 이상 `server_version` 이하인 버전으로 들어 있을 때만 삭제한다. 이미 삭제됐거나 서버에 없는 행의 항목은 무시한다. 하나라도 빠졌거나 버전이 그 범위 밖이면 아무것도 쓰지 않고 `{"status": "conflict", "server_version", "row": 식물, "children": {"watering_schedules": [...], "care_events": [...], "growth_records": [...]}}`로 서버에 살아 있는 하위 행 전부를 돌려준다(없으면 빈 배열). 식물의 `base_version`이 맞지 않아 충돌한 살아 있는 식물의 삭제도 같은 목록을 붙인다. 기기는 그 목록을 보여 주고, 사용자가 그래도 지우면 그 버전들을 `children`에 담아 다시 보낸다. 반영하면 같은 트랜잭션에서 식물의 살아 있는 일정·이력·성장 기록, 그 성장 기록의 사진 메타데이터, 식물을 같은 `deleted_at`으로 삭제 표식 처리하고 각각 버전을 1 올린다. 사진은 `children`에 넣지 않는다.
- **삭제된 식물 아래 쓰기(CF-2):** 식물이 삭제 표식인데 그 아래 일정·이력·성장 기록·사진을 만들거나 고치거나 지우면 `base_version`과 상관없이 `conflict`다. 응답은 `{"status": "conflict", "server_version", "row", "plant": 식물의 삭제 표식 행}`이고 `server_version`·`row`는 그 하위 행의 현재 값(없으면 `null`)이다. 아무것도 쓰지 않으므로 다른 기기가 삭제한 식물에 기록이 살아서 붙지 않는다. 식물을 되살릴지는 기기가 정한다.
- **하위 기록 되살리기:** 식물의 삭제 표식 버전으로 `upsert`하면 식물과 함께 삭제된 일정·이력·성장 기록(`deleted_at`이 식물의 이전 `deleted_at`과 같은 것)도 되살아나고 버전이 1씩 오른다. 그전에 따로 지운 행은 삭제 표식으로 남는다. 사진 메타데이터도 같이 삭제된 것만 되살리고, `uploaded`인 것은 Storage에 객체가 있을 때만 되살린다.
- **멱등:** 응답(`applied`·`conflict`)은 같은 트랜잭션에서 `private.sync_requests`에 `(user_id, request_id)`로 기록한다. 같은 요청을 다시 보내면 기록한 응답을 그대로 돌려주고 아무것도 쓰지 않는다. 그 사이 행이 바뀌었어도 다시 판정하지 않는다. 반영된 요청은 충돌이 되지 않고(SYNC-03, SYNC-04), 충돌한 요청은 처음 판정한 행과 버전을 그대로 받는다. 같은 `request_id`로 다른 내용을 보내면 거부한다(D-3 제안). 그래서 충돌을 해결한 뒤의 쓰기는 새 변경이고 새 `request_id`를 쓴다. `request_id`는 계정별이라 다른 계정이 같은 값을 써도 섞이지 않는다.
- **동시 요청:** 같은 `request_id`는 한 번에 하나만 처리하고(advisory lock), 같은 행은 행 잠금으로 차례로 판정한다. 같은 버전의 수정이나 같은 `id`의 생성이 동시에 와도 하나만 반영되고 나머지는 `conflict`다. 하위 행 쓰기는 먼저 식물 행을 공유 잠금하고 식물 삭제·되살리기는 식물 행을 잠근 채 하위 행을 건드리므로, 둘이 동시에 와도 하위 행 쪽이 기다렸다가 결과를 보고 교착되지 않는다.
- **거부:** `row_data.user_id`가 세션 사용자와 다르거나 없으면 403 `permission denied`. 대상을 찾기 전에 정해지므로 남의 행과 없는 행이 같다. 로그인 안 한 요청은 401. 모르는 테이블·열, 잘못된 `op`, `base_version` 없는 삭제, `deleted_at`을 넣은 `upsert`, `id` 없음, 식물 삭제가 아닌 요청의 `children`, 모양이 틀린 `children`(객체가 아님, 하위 표 여섯 개 밖의 키, uuid가 아닌 `id`, 정수가 아닌 버전), 다른 내용의 `request_id` 재사용은 400(`22023`). 테이블 제약 위반은 그대로 오류다(예: 없는 식물에 붙인 이력은 409 `23503`). 오류 난 요청은 아무것도 쓰지 않았고 기록하지 않는다(트랜잭션이 되돌려진다). 원인을 고친 뒤(예: 식물을 먼저 올린 뒤) 같은 요청을 다시 보내면 새로 판정한다.
- **보관:** 요청 기록은 계정이 지워질 때 함께 지워진다. 보관 기간(D-3)이 정해지지 않아 그때까지 남긴다. 삭제 표식도 지우지 않고 계정이 지워질 때까지 남는다(`rpc/read_own_rows`가 계속 돌려준다).
- 같은 날 중복 완료(SYNC-05) 같은 자동 규칙은 이 함수에 없다.

## 테스트

pgTAP 파일. AC 사례 번호는 [account-data-boundary.md](account-data-boundary.md) 5장, SYNC 사례는 [sync-acceptance-scenarios.md](sync-acceptance-scenarios.md)다. 사진 저장 규칙의 `photo_storage.test.sql`(29개)은 [photo-storage.md](photo-storage.md)에, 비료·분갈이 표의 `care_schedules.test.sql`(73개)은 [care-schedules.md](care-schedules.md)에 있다.

`supabase/tests/database/owner_access.test.sql`(73개):

| 사례 | 확인하는 것 |
| --- | --- |
| AC-01, AC-02 | 본인은 `sync_write`로 다섯 테이블에 만들고 고치고 표식으로 지우고, `read_own_rows`로 읽는다. 사진을 올리고 덮어쓰고 지운다 |
| AC-03, AC-04 | 다른 계정은 `id`나 경로를 알아도 읽기·수정·삭제, 사진 받기·덮어쓰기·올리기·삭제를 못 한다. 테이블 `GET`·`POST`·`PATCH`·`DELETE` 등은 대상과 상관없이 거부되고, 사진 한 건 삭제는 없는 키와 같은 권한 오류다 |
| AC-05, AC-06 | 다른 계정 세션으로 A 소유 내용을 `sync_write`나 테이블 upsert로 만들거나 고치지 못한다(없는 `id`도 같은 오류). A의 식물에 붙이는 생성도 거부한다 |
| AC-07 | 로그인 안 한 요청은 읽기·생성·수정·삭제, `read_own_rows`, `sync_write`, 사진 접근이 모두 거부된다 |
| 서버 열 | 기기가 보낸 `server_version`·`created_at`은 무시되고, 수정·표식 삭제마다 버전이 오른다. 같은 `care_events.request_id`는 두 번 들어가지 않는다 |
| 구조 | 모든 `public` 테이블에 RLS와 공통 열이 있고, anon 권한과 로그인 사용자의 직접 쓰기 권한이 없다. anon은 `public` 함수를 못 부른다. 사전 요청 검사가 걸려 있고 모든 테이블 경로에 적용된다. 나중에 테이블을 더해도 이 규칙을 지켜야 통과한다 |

`supabase/tests/database/sync_write.test.sql`(56개):

| 사례 | 확인하는 것 |
| --- | --- |
| SYNC-03a | 같은 생성 요청을 다시 보내면 첫 응답과 같고 행·버전이 늘지 않는다 |
| SYNC-04 | 반영된 수정을 다시 보내면 그 사이 버전이 올랐어도 기록한 응답이 오고 아무것도 쓰지 않는다 |
| SYNC-06 | 같은 버전에서 두 기기가 고치면 늦은 쪽은 `conflict`와 현재 값을 받고 서버 값은 그대로다. 다른 열만 고쳐도 `conflict`다. 받은 버전으로 다시 보내면 반영된다. 충돌한 요청을 행이 버전 3이 된 뒤 다시 보내도 처음 받은 버전 2 충돌 응답이 오고 아무것도 쓰지 않는다 |
| SYNC-07 | 삭제 표식 뒤 오래된 수정은 `conflict`이고 행을 되살리지 않는다. 표식 버전으로 보내면 같은 `id`로 되살린다 |
| SYNC-08 | 다른 기기 수정 뒤 오래된 버전의 삭제는 `conflict`이고 수정이 남는다. 받은 버전으로 다시 보내면 표식이 찍힌다. 표식 뒤 처음 삭제 요청을 다시 보내면 처음 받은 충돌(살아 있는 행, 버전 2)이 온다 |
| 요청 기록 | 반영과 충돌은 기록되고 오류는 기록되지 않는다. 다른 내용의 `request_id` 재사용은 거부되므로 충돌 뒤 쓰기는 새 `request_id`가 필요하다. `request_id`는 계정별이다. 계정을 지우면 기록도 지워진다 |
| 거부 | 소유자 없음·남의 소유자, 모르는 테이블·열, 잘못된 `op`, 버전 없는 삭제, `deleted_at`을 넣은 `upsert`, `id` 없음, 제약 위반 |

`supabase/tests/database/delete_conflicts.test.sql`(71개):

| 사례 | 확인하는 것 |
| --- | --- |
| 구조 | `sync_write`는 `children`을 받는 여섯 인자 형태 하나뿐이다(다섯 인자 형태는 없다). 소유자 권한과 빈 `search_path`를 유지하고 `authenticated`만 실행할 수 있다 |
| SYNC-07, SYNC-08 | 이력 하나의 삭제 대 수정. 삭제 표식 뒤 오래된 수정은 표식 행이 담긴 `conflict`이고 표식 버전으로 되살리면 같은 `id`·다음 버전이며 `read_own_rows`에 살아 있다. 다른 기기 수정 뒤 오래된 버전의 삭제는 살아 있는 행이 담긴 `conflict`, 받은 버전으로 삭제하면 표식이 찍힌다 |
| CF-3, SYNC-09 | 식물 삭제. 정확한 `children`이면 식물·일정·이력·성장 기록·사진이 같은 `deleted_at`으로 표식이 되고 버전이 1씩 오른다. `children`이 `null`인데 살아 있는 하위 행이 있거나, 모르는 하위 행이 있거나, 버전이 다르면 살아 있는 하위 행 목록이 담긴 `conflict`이고 아무것도 지워지지 않는다. 식물 버전이 오래되면 그 `conflict`에도 살아 있는 하위 행 목록이 붙는다. 이미 삭제된 하위 행의 항목과 없는 행의 항목은 무시하고, 살아 있는 하위 행이 없으면 `null`로 삭제된다 |
| CF-2 | 삭제된 식물 아래 일정·이력·성장 기록·사진을 만들거나 고치거나 지우면 `plant`가 담긴 `conflict`이고 아무것도 쓰지 않는다(남의 계정은 외래 키 오류). 식물을 되살리면 함께 삭제된 하위 행이 버전 +1로 살아나고, 따로 먼저 지운 이력과 객체가 사라진 `uploaded` 사진은 표식으로 남는다. 살아난 행의 `content_version`은 마지막으로 값이 바뀐 때 그대로다(CF-3). 되살린 뒤 하위 행 생성은 반영된다 |
| `children` | 식물 삭제가 아닌 요청, 배열, 세 테이블 밖의 키, 숫자가 아니거나 정수가 아닌 버전, uuid가 아닌 `id`는 400(`22023`). 소유자 검사가 먼저다 |
| 요청 기록 | 같은 식물 삭제를 다시 보내면 기록한 응답이고, 같은 `request_id`에 다른 `children`(없음 포함)은 거부한다. `children`이 생기기 전에 기록한 요청은 `children: null`로 다시 보내도 기록한 응답을 받는다 |
| 보관 | 삭제 표식은 지워지지 않고 `read_own_rows`에 나온다. 계정을 지우면 함께 지워진다 |

HTTP 경로는 `scripts/supabase_access_e2e.py`가 실제 Auth·REST·Storage로 확인한다. `supabase start` 뒤 저장소 어디서나 실행한다(Python 3 표준 라이브러리와, 두 DB 세션 검사에 `docker` 명령을 쓴다). 두 계정을 이메일로 가입시켜 Mailpit에서 확인하고, B와 로그인 안 한 요청의 거부 응답이 없는 대상에 대한 응답과 상태·본문까지 같은지(`sync_write`, S3 프로토콜 경로 포함), 한정 예외 두 경로가 정확히 `200 []`인지, 그 뒤 A의 행과 사진 바이트가 그대로인지 본다. 이어서 사진 저장 규칙([photo-storage.md](photo-storage.md) "테스트")을 실제 Storage로 보고, A의 두 기기로 SYNC-03a·04·06·07·08을 HTTP로 돌리고(충돌한 요청을 행이 바뀐 뒤 다시 보내 처음 응답이 그대로 오는지 포함), 같은 요청 8개·같은 버전의 다른 수정 8개·같은 `id` 생성 8개를 동시에 보내 하나만 반영되는지, 동시 생성 8개를 행이 바뀐 뒤 다시 보내면 충돌까지 처음 응답이 그대로 오는지 본다. 시험 계정과 행은 남으므로 `supabase db reset`으로 지운다. 다른 디렉터리에서 띄운 스택은 `SUPABASE_WORKDIR=<그 디렉터리>`로 가리킨다.

```sh
python3 scripts/supabase_access_e2e.py   # 마지막 줄 ALL PASS, 실패가 있으면 exit 1
```

탈퇴(세션 거부, 사진 → 레코드 → 사용자 순 삭제)는 `withdrawal.test.sql`과 `scripts/supabase_withdrawal_e2e.py`가 본다([withdrawal.md](withdrawal.md) "테스트").

마이그레이션이 이미 있는 데이터를 바꾸거나 막으면 새 DB의 `db reset`만으로는 드러나지 않는다. 사진 마이그레이션은 `scripts/supabase_photo_upgrade_e2e.py`가 직전 버전 DB에 이전 규칙의 사진(`<user_id>/<사진 id>.jpg`)과 메모를 실제 API로 넣고 `supabase migration up`으로 올린 뒤 보존·다운로드를 확인한다([photo-storage.md](photo-storage.md) "테스트"). 같은 실행에서 올리기 전에 이름을 바꾼 식물의 `content_version`이 `server_version`(2)에서 시작하고, 그 전 버전으로 보낸 변경이 여전히 `conflict`인지도 본다. `db reset`으로 스택 데이터를 지우므로 자기 스택에서만 돌린다.

```sh
SUPABASE_WORKDIR=<내 스택> python3 scripts/supabase_photo_upgrade_e2e.py         # 마지막 줄 ALL PASS
SUPABASE_WORKDIR=<내 스택> python3 scripts/supabase_photo_upgrade_e2e.py --app   # 이어서 앱 클라이언트(에뮬레이터)로 복원·삭제
```
