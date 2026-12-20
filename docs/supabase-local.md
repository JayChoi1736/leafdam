# 로컬 Supabase

원격 서버(인증·DB·사진 저장)를 로컬 Supabase로만 띄우고 시험한다. 실제 Supabase 프로젝트 생성, `supabase link`, 배포는 하지 않는다. 설정은 `supabase/config.toml`, 스키마는 `supabase/migrations/`, 테스트는 `supabase/tests/`에 있다.

## 준비

- Docker가 실행 중이어야 한다.
- Supabase CLI 3.7.0. 에이전트 환경은 `~/.local/bin/supabase`다. CLI 3.1 이상은 `config.jsonc`를 기본으로 만들지만 이 저장소는 이전 CLI도 읽는 `config.toml`을 쓴다.
- CI는 Docker가 필요한 이 검사를 실행하지 않는다. DB를 바꾸는 PR은 로컬에서 아래 세 명령과 `scripts/supabase_access_e2e.py`(아래 "테스트")를 돌려 결과를 PR에 적는다.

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

모든 테이블에 아래 열이 있다.

| 열 | 정하는 쪽 | 뜻 |
| --- | --- | --- |
| `id` | 기기 | 기기가 만든 UUID. 재전송해도 같다 |
| `user_id` | 기기가 보내고 서버가 검사 | `auth.users`의 사용자. 요청 세션의 사용자와 다르면 거부한다. 기본값이 없어서 대기열 항목은 언제나 소유자를 적어 보낸다 |
| `created_at`, `updated_at` | 서버 | 서버가 받은 시각. 기기가 보낸 값은 버린다. 기기 시계 시각은 `occurred_at`, `client_*` 열에 따로 둔다 |
| `server_version` | 서버 | 만들 때 1, 고칠 때마다 1씩 오른다. 기기가 보낸 값은 버린다 |
| `deleted_at` | 기기가 표시, 시각은 서버 | 삭제 표식. 값이 있으면 삭제된 항목이다 |

- 기본 키는 `(user_id, id)`다. REST upsert의 충돌 기준도 `user_id,id`다. 하위 행은 `(user_id, plant_id)`, `(user_id, record_id)`로 부모를 가리키므로 같은 소유자의 행만 참조한다. 다른 계정이 이미 쓰는 `id`로 만들어도 부딪히지 않아서, 생성 요청으로 남의 행이 있는지 알아낼 수 없다.
- `care_events.request_id`는 소유자별로 하나뿐이다. 같은 요청을 다시 보내도 이벤트가 두 번 생기지 않는다.
- `id`와 `user_id`는 만든 뒤 바꿀 수 없다.
- `base_version` 비교, 멱등 쓰기 함수, 사진 서명 URL, 탈퇴 처리는 아직 없다.

## 접근 규칙

- **로그인 사용자:** 자기 행만 읽고 만들고 고친다(RLS `owner_select`, `owner_insert`, `owner_update`).
- **삭제:** 클라이언트는 행을 지울 권한이 없다. 삭제는 `deleted_at` 표식이다. 행은 `auth.users`에서 사용자가 지워질 때만(`on delete cascade`) 함께 지워진다.
- **로그인 안 한 요청(anon):** 테이블 권한이 아예 없다.
- **사진:** `growth-photos` 버킷은 비공개다. 객체 경로의 첫 단계가 소유자 `user_id`(`<user_id>/...`)이고, 그 사용자만 읽기·올리기·덮어쓰기·삭제를 한다. 공개 URL로는 열리지 않는다.

## 클라이언트 API와 거부 응답

[account-data-boundary.md](account-data-boundary.md) 5장의 "거부"는 데이터 대신 권한 오류를 돌려주고 대상이 있는지도 드러내지 않는 것이다. RLS만 두면 남의 행을 `id`로 읽거나 고치는 요청이 빈 결과(`200 []`)로 끝난다. 그래서 대상을 찾기 전에 결정되는 거부만 쓴다(`supabase/migrations/*_uniform_refusals.sql`).

| 요청 | 쓰는 법 | 남의 대상·없는 대상일 때 |
| --- | --- | --- |
| 읽기 | `POST /rest/v1/rpc/read_own_rows` (인자 없음). 자기 행 전부를 표별 배열로 돌려준다. 삭제 표식 포함 | `id`를 받지 않으므로 남의 행을 가리킬 수 없다 |
| 생성 | `POST /rest/v1/<표>` | 소유자를 남으로 적으면 403 |
| 수정·삭제 표식 | `POST /rest/v1/<표>?on_conflict=user_id,id`, `Prefer: resolution=merge-duplicates`, 행 전체 | 소유자를 남으로 적으면 403. 행이 있든 없든 같은 응답 |
| 그 밖의 테이블 요청 (`GET`, `HEAD`, `PATCH`, `PUT`, `DELETE`) | 쓰지 않는다 | 대상과 상관없이 403(로그인 안 하면 401), 본문도 같다. 본인 요청도 같다 |
| 사진 받기·서명 URL·이동 | Storage API | 400, 본문 `statusCode` 404 |
| 사진 올리기·덮어쓰기 | Storage API | 400, 본문 `statusCode` 403 |
| 사진 삭제 | `DELETE /storage/v1/object/growth-photos/<경로>` (한 건) | 400, 본문 `statusCode` 403 |
| 사진 여러 건 삭제 | 앱은 쓰지 않는다. `DELETE /storage/v1/object/growth-photos` + `{"prefixes": [...]}` | **한정 예외.** 200 `[]`(아무것도 지우지 않음), 대상과 상관없이 같다. 로그인 안 한 요청도 같다 |
| 사진 폴더 목록 | 앱은 쓰지 않는다. `POST /storage/v1/object/list/growth-photos` | **한정 예외.** 200 `[]`(아무것도 보여 주지 않음), 대상과 상관없이 같다. 로그인 안 한 요청도 같다 |
| S3 프로토콜 (`/storage/v1/s3/...`) | 쓰지 않는다. `config.toml`의 `[storage.s3_protocol]`을 꺼 둔다 | 경로가 없어 404, 대상과 상관없이 같다 |

- 테이블 거부는 PostgREST가 요청마다 먼저 부르는 `private.check_request()`(`pgrst.db_pre_request`)가 한다. 메서드와 경로만 보고 쿼리 문자열은 보지 않는다. `service_role`(서버 작업)은 막지 않는다.
- Storage 한 건 삭제는 원래 남의 객체에 "Access denied", 없는 키에 "Object not found"를 돌려줘 존재 여부가 드러났다. 호출자 권한으로 지운 행이 없으면 `storage.objects` 트리거가 같은 권한 오류를 낸다.
- S3 프로토콜을 켜 두면 로그인한 클라이언트가 자기 세션 토큰과 공개 anon 키로 S3 요청에 서명할 수 있다. 그때 S3 삭제는 남의 키에 403, 없는 키에 204를 돌려줘 존재가 드러난다. 로컬은 꺼 두었고 원격 프로젝트도 S3 연결을 끈다.

### 한정 예외: 사진 여러 건 삭제와 폴더 목록

[account-data-boundary.md](account-data-boundary.md) 5장의 "거부"(권한 오류)에서 이 두 Storage 경로만 뺀다. 남의 대상과 없는 대상 모두 `200 []`를 돌려주고 아무것도 지우거나 보여 주지 않는다. 존재는 드러나지 않지만 권한 오류는 아니다. 위 표의 다른 요청은 대상과 상관없는 같은 거부를 그대로 지킨다.

- **이유:** 여러 건 삭제에서 Storage(v1.112)는 없는 키에 대해 `service_role` 조회만 하고 호출자 권한 SQL을 하나도 실행하지 않는다. DB는 이 요청을 알아챌 수 없어 오류로 바꾸거나 막을 수 없고, 있는 키에만 오류를 내면 존재가 드러난다. 폴더 목록은 RLS가 거른 결과라 남의 폴더와 없는 폴더가 같은 빈 목록이다. 권한 오류로 바꾸려면 Storage 앞 프록시나 서버 변경이 필요하다.
- **사용 규칙:** 클라이언트는 두 응답을 권한 판단(허용·거부·존재 여부)에 쓰지 않는다. `[]`는 "지운 것·보이는 것 없음"일 뿐이다. 앱은 사진을 지울 때 위 표의 한 건 삭제만 쓰고, 폴더 목록을 부르지 않는다(사진 경로는 `growth_photos.object_path`에 있다). 사진 저장·탈퇴 같은 후속 작업도 이 규칙을 따른다.
- **S3:** 같은 삭제를 S3 프로토콜로 하면 존재가 드러나므로(위 목록) 이 예외는 S3가 꺼져 있을 때만 성립한다.
- **회귀 검사:** `scripts/supabase_access_e2e.py`가 B와 로그인 안 한 요청 각각 두 경로에서 A의 키·폴더와 없는 키·폴더에 정확히 `200 []`이고 본문이 같은지, 그 뒤 A 사진 바이트와 폴더 내용이 그대로인지 본다. 먼저 A 본인의 목록과 여러 건 삭제가 실제로 결과를 돌려주는지 확인해, 늘 `[]`만 돌려주는 상태로는 통과하지 못한다.

## 테스트

`supabase/tests/database/owner_access.test.sql`(pgTAP 71개). 사례 번호는 [account-data-boundary.md](account-data-boundary.md) 5장이다.

| 사례 | 확인하는 것 |
| --- | --- |
| AC-01, AC-02 | 본인은 다섯 테이블에 만들고 `read_own_rows`로 읽고 고치고(upsert 포함) 표식으로 지운다. 사진을 올리고 덮어쓰고 지운다 |
| AC-03, AC-04 | 다른 계정은 `id`나 경로를 알아도 읽기·수정·삭제, 사진 받기·덮어쓰기·올리기·삭제를 못 한다. 테이블 `GET`·`PATCH`·`DELETE` 등은 대상과 상관없이 거부되고, 사진 한 건 삭제는 없는 키와 같은 권한 오류다 |
| AC-05, AC-06 | 다른 계정 세션으로 A 소유 내용을 만들거나 고치거나 upsert하지 못한다(없는 `id`도 같은 오류). 소유자를 A로 적은 생성, A의 식물에 붙이는 생성도 거부한다 |
| AC-07 | 로그인 안 한 요청은 읽기·생성·수정·삭제, `read_own_rows`, 사진 접근이 모두 거부된다 |
| 서버 열 | 기기가 보낸 `server_version`·`created_at`은 무시되고, 수정·upsert·표식 삭제마다 버전이 오른다. 같은 `request_id`는 두 번 들어가지 않는다 |
| 구조 | 모든 `public` 테이블에 RLS와 공통 열이 있고, anon 권한과 물리 삭제 권한이 없다. anon은 `public` 함수를 못 부른다. 사전 요청 검사가 걸려 있고 모든 테이블 경로에 적용된다. 나중에 테이블을 더해도 이 규칙을 지켜야 통과한다 |

HTTP 경로는 `scripts/supabase_access_e2e.py`가 실제 Auth·REST·Storage로 확인한다. `supabase start` 뒤 저장소 어디서나 실행한다(Python 3 표준 라이브러리만 쓴다). 두 계정을 이메일로 가입시켜 Mailpit에서 확인하고, B와 로그인 안 한 요청의 거부 응답이 없는 대상에 대한 응답과 상태·본문까지 같은지(S3 프로토콜 경로 포함), 한정 예외 두 경로가 정확히 `200 []`인지, 그 뒤 A의 행과 사진 바이트가 그대로인지 본다. 시험 계정과 행은 남으므로 `supabase db reset`으로 지운다.

```sh
python3 scripts/supabase_access_e2e.py   # 마지막 줄 ALL PASS, 실패가 있으면 exit 1
```
