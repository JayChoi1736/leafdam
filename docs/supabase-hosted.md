# 호스팅 Supabase: 배포, 탈퇴 정리, 백업

잎담 서버를 Supabase Cloud 무료 플랜(도쿄, `ap-northeast-1`)에 올리는 절차다. 리전은 프로젝트를 만든 뒤에 바꿀 수 없다. 2026-12-23에 이 단계로 도쿄 프로젝트에 처음 배포했다. 자동 테스트는 로컬 Supabase, 가짜 CLI, `127.0.0.1`의 가짜 Management API로 돈다([테스트](#테스트)).

범위 밖: 도메인, 외부 SMTP, Google OAuth 클라이언트, 유료 플랜과 부가 기능, Play 출시. 로컬 개발은 [supabase-local.md](supabase-local.md)다.

## 준비

- Supabase CLI 3(검증한 버전 3.7.0), Python 3.11 이상, Docker.
- Python이 HTTPS 인증서를 검증할 수 있어야 한다. `smoke`가 프로젝트를 Python으로 호출한다. python.org 설치본처럼 CA 인증서가 없는 Python이면 `preflight`와 `smoke`가 거부한다. 그때는 `SSL_CERT_FILE=/etc/ssl/cert.pem`(macOS)처럼 CA 묶음 파일을 지정하거나 다른 Python으로 실행한다.
- 자격 증명 파일 `.env-leafdam-supabase`. 저장소 주 체크아웃의 상위 디렉터리에 둔다(`<상위>/leafdam`과 `<상위>/.env-leafdam-supabase`). worktree에서 실행해도 같은 파일을 읽는다. `LEAFDAM_HOSTED_ENV_FILE`로 다른 경로를 줄 수 있다.

```sh
SUPABASE_ACCESS_TOKEN=   # Supabase 계정의 access token
SUPABASE_PROJECT_REF=    # 프로젝트 ref (소문자 20자)
SUPABASE_DB_PASSWORD=    # 프로젝트 DB 비밀번호
```

- 파일 권한은 600이어야 한다. 다른 사용자가 읽을 수 있으면 스크립트가 거부한다.
- 한 줄에 `이름=값` 하나를 쓴다. 공백 뒤의 `#`부터 줄 끝까지는 주석이다. 공백이나 따옴표가 든 값은 따옴표로 감싼다. 읽을 수 없는 줄은 거부한다.
- 스크립트는 세 값을 이 파일에서만 읽는다. 환경 변수(`SUPABASE_ACCESS_TOKEN`, `SUPABASE_YES` 등)와 명령줄 인자는 쓰지 않고 CLI에 넘기지도 않는다. 값은 출력하지 않고, CLI 출력에 섞여 나오면 `[redacted]`로 바꾼다.
- 값이 하나라도 비면 모든 단계를 거부하고 빠진 이름만 알려 준다.

## 배포 단계

`scripts/supabase_hosted.py <단계> [--apply]`를 위에서 아래로 실행한다. `--apply`가 없으면 프로젝트를 바꾸지 않고 무엇을 할지만 보여 준다. 모든 단계는 다시 실행해도 된다.

| 단계 | `--apply` 없이 | `--apply` |
| --- | --- | --- |
| `preflight` | CLI 버전, Python의 CA 인증서, 자격 증명 파일, 마이그레이션, 함수, 올릴 설정을 확인한다. 프로젝트에 접속하지 않는다 | 같음 |
| `link` | `supabase link <ref>`. 이 체크아웃의 기본 대상을 정한다 | 같음 |
| `migrations` | `db push --dry-run`으로 적용될 마이그레이션을 보여 준다 | dry run을 다시 보여 준 뒤 `db push`, 이어서 `migration list` |
| `function` | 배포할 함수 이름을 보여 준다 | `functions deploy delete-account --no-verify-jwt` |
| `config` | `config diff`로 [올리는 설정](#올리는-설정) 가운데 프로젝트와 다른 것을 보여 준다 | 다른 설정이 있으면 `config push`를 하고, `config diff`로 같아졌는지 확인한다 |
| `secrets` | 설정할 이름을 보여 준다 | 함수 비밀값과 Vault에 새 정리 비밀값을 넣고 정리 작업을 예약한다 |
| `sweep-check` | 할 일을 보여 준다 | DB가 함수를 한 번 부르게 하고 응답이 200인지 본다 |
| `smoke` | 할 일을 보여 준다 | `scripts/supabase_smoke.py`의 검사를 프로젝트에 실행한다. 첫 배포에는 `--expect-empty`를 붙인다 |

- 모든 CLI 호출은 `--remote=<ref>`로 대상을 명시한다. 스크립트가 실행하는 CLI 명령은 정해져 있다. `db reset`, 프로젝트·함수·비밀값·객체 삭제, `--prune`, 이력 수정(`migration repair`)은 단계 이름으로도 CLI 명령으로도 거부한다.
- `function`: `delete-account`는 플랫폼의 JWT 검사 없이 배포한다(`supabase/config.toml`의 `verify_jwt = false`). 정리 비밀값이 JWT가 아니기 때문이다. 함수는 호출자를 직접 확인한다. 계정의 세션은 PostgREST가 검증하고, 그 밖에는 정리 비밀값이나 서비스 키와 같은 bearer만 받는다.
- `smoke`: 메일을 보내지 않는다. Auth admin API로 확인된 계정 두 개를 만들고, 동기화, 사진, 다른 계정 차단, 서명 URL 만료, 탈퇴를 확인한 뒤 계정과 객체를 지운다. 탈퇴한 시험 계정의 세션 id는 `private.withdrawn_sessions`에 남는다([withdrawal.md](withdrawal.md)).
- `smoke`의 행 수 확인: 배포한 프로젝트에서 서비스 역할로 Data API의 표를 읽으면 403(`42501`)이었다(2026-12-22 운영 기록). 서비스 역할에 표 SELECT 권한이 없기 때문이다. 그래서 `supabase db query --read-only`로 센다. `user_id` 열이 있는 `public`, `private`의 표가 대상이다. 권한은 넓히지 않는다. 탈퇴 전에는 시험 계정의 식물, 기록, 사진 행이 1개씩 세어지는지와 사진 객체가 목록에 나오는지도 확인한다. 탈퇴 뒤의 0행과 빈 목록이 못 봐서 나온 답이 아니라는 근거다.

#### smoke가 거부와 삭제를 확인하는 방법

막혔는지, 지워졌는지, 비었는지를 보는 검사는 서버가 그것을 증명하는 답을 했을 때만 통과한다. 장애나 엉뚱한 오류는 증명이 아니다. 결과는 셋이고, `PASS`가 아니면 `smoke`는 종료 코드 1로 끝난다.

| 결과 | 출력 |
| --- | --- |
| 아래 표의 거부, 0행, 빈 목록 | `PASS` |
| 허용됨, 데이터가 남음 | `FAIL ... [allowed: HTTP 200]`, `FAIL ... [rows left: {'public.plants': 1}]` |
| 확인 못 함: 5xx, 60초(SQL은 120초) 안에 답 없음, 끊긴 연결, 표에 없는 다른 오류, SQL 실패, 표가 빠진 답 | `FAIL ... [not verified: <받은 답>]` |

"확인 못 함"이면 받은 답의 원인을 고친 뒤 `smoke`를 다시 실행한다.

| 검사 | API | 통과하는 거부 |
| --- | --- | --- |
| 다른 계정의 표 요청 | Data API | 403 `42501` |
| 다른 계정의 사진 다운로드와 서명 URL 요청 | Storage | 404 `NoSuchKey` |
| 사진의 공개 URL | Storage | 404 `NoSuchBucket` |
| 만료된 서명 URL | Storage | 400이나 401 `InvalidJWT`, 메시지 `"exp" claim timestamp check failed` |
| 탈퇴한 계정의 다른 기기 | Data API | 401 `PT401`, 메시지 `account_deleted` |
| 탈퇴한 계정의 로그인 | Auth | 400 `invalid_credentials` |
| 지워진 Auth 사용자 조회 | Auth | 404 `user_not_found` |

답은 그 답을 한 API의 방식으로만 읽는다.

| API | 상태 | 오류 코드 | 메시지 |
| --- | --- | --- | --- |
| Auth | HTTP 상태 | `error_code` | `msg` |
| Data API | HTTP 상태 | `code` | `message` |
| Storage | 본문에 `statusCode`가 있으면 그 값, 없으면 HTTP 상태 | `code` | `message` |

Storage는 404를 HTTP 400으로 보내고 본문의 `statusCode`에 404를 적는다. 그래서 Storage의 답만 `statusCode`로 읽는다. `statusCode`가 세 자리 숫자가 아니거나, HTTP 상태가 400도 아니고 `statusCode`와도 다르면 통과하지 않는다. Auth나 Data API의 답에 `statusCode`가 있어도 읽지 않는다. HTTP 400에 `statusCode` 404를 담은 Auth의 답은 "확인 못 함"이다.

로컬 스택(CLI 3.7.0)의 답을 [Auth](https://supabase.com/docs/guides/auth/debugging/error-codes), [Storage](https://supabase.com/docs/guides/storage/debugging/error-codes), [Data API](https://supabase.com/docs/guides/api/rest/postgrest-error-codes) 오류 코드 문서와 맞춰 정했다(2026-12-23 확인). `InvalidJWT`는 문서에 401, 로컬에서 400이라 둘 다 받는다. `PT401`은 이 저장소의 마이그레이션이 정한 코드다. 도쿄 프로젝트에서 `smoke`가 이 표의 답으로 통과했다(2026-12-23, 27/27). 답이 표와 다르면 통과하지 않고 받은 답을 출력한다.

### 올리는 설정

`config`는 `supabase/config.toml`에서 앱이 기대는 값만 골라 올린다(`HOSTED_SETTINGS`). 파일에 없는 설정은 CLI가 건드리지 않는다.

| 설정 | 값 | 이유 |
| --- | --- | --- |
| `auth.enable_signup` | `true` | 앱에서 가입한다 |
| `auth.enable_anonymous_sign_ins` | `false` | 익명 로그인을 쓰지 않는다 |
| `auth.minimum_password_length` | `6` | 앱의 입력 검사와 같다 |
| `auth.jwt_expiry` | `3600` | 액세스 토큰 1시간 |
| `auth.enable_refresh_token_rotation`, `auth.refresh_token_reuse_interval` | `true`, `10` | 갱신 토큰 회전 |
| `auth.email.enable_confirmations` | `true` | 메일 확인 뒤 로그인 |
| `storage.s3_protocol.enabled` | `false` | S3 경로는 남의 키와 없는 키를 다르게 답한다([supabase-local.md](supabase-local.md)) |

올리지 않는 값: `site_url`과 리디렉션 주소(`127.0.0.1`), 메일 빈도와 한도(로컬 시험값), Mailpit, 포트, Google 로그인 자리.

`config`는 `supabase config diff --output-format json`의 보고서를 읽는다. 보고서의 항목은 두 가지다.

- 파일이 선언한 설정(`declared: true`). `config push`가 프로젝트에 쓰는 것은 이 항목뿐이다. 위 표의 설정이면 프로젝트의 값과 올릴 값을 출력하고, `--apply`일 때 올린다.
- 파일이 선언하지 않은 설정(`remote_only`). 프로젝트의 값이 CLI 기본값과 다르다는 표시일 뿐이고 쓰지 않는다. 새 프로젝트의 `site_url`(`http://localhost:3000`)이 여기에 나온다. 이름만 출력하고 넘어간다.

다음 경우에는 아무것도 올리지 않고 종료 코드 2로 멈춘다.

- 위 표에 없는 설정을 쓰게 되는 보고서. 로컬 주소가 프로젝트에 올라가는 경우가 여기에 든다.
- 위 표의 설정이 다른데 CLI가 선언하지 않은 것으로 본 보고서. 올려도 그 값은 바뀌지 않는다.
- 읽을 수 없는 보고서. JSON이 아니거나, `schema_version`이 1이 아니거나, auth나 storage를 비교하지 못했거나, 같은 설정이 두 번 나오는 보고서다. CLI 버전이 달라졌을 때 생긴다.

멈췄을 때는 `config push`를 손으로 실행하지 않는다. `preflight`가 출력하는 값을 대시보드에서 직접 맞춘다. Auth 값은 Authentication 설정에, S3 프로토콜은 Storage 설정에 있다. 맞춘 뒤 `config`를 다시 실행해 "the project already has the settings"가 나오는지 본다.

올린 뒤의 확인이 실패하면 종료 코드 1이다. "still differs in"은 올렸는데도 값이 다르다는 뜻이고, "the push ran, but the difference could not be read afterwards"는 올린 결과를 읽지 못했다는 뜻이다. 두 경우 모두 `config`를 `--apply` 없이 다시 실행해 남은 차이를 본다.

이 절의 보고서 구조는 CLI 3.7.0을 `127.0.0.1`의 가짜 Management API에 붙여 확인했다(2026-12-22). 새 프로젝트를 흉내 낸 예에서 CLI가 보낸 쓰기는 `PATCH /v1/projects/<ref>/config/storage` 한 건이고 본문은 `{"features":{"s3Protocol":{"enabled":false}}}`다. 도쿄 프로젝트의 첫 배포(2026-12-23)에서도 `config --apply`가 올린 값은 `storage.s3_protocol.enabled` 하나였다. 파일이 선언하지 않은 설정 10개는 그대로 남았다.

`site_url`은 프로젝트 기본값으로 남는다. 이메일 가입의 확인 링크는 확인을 마친 뒤 `site_url`로 이동하는데, 그 주소에 잎담 페이지가 없다. 확인 뒤에는 앱으로 돌아가 로그인한다. 이 동작은 호스팅 프로젝트에서 아직 확인하지 않았다. 첫 출시 앱은 이메일 가입을 숨기므로([auth-client.md](auth-client.md)) 이 경로를 쓰지 않는다. 도메인이 정해지면 `site_url`을 설정한다.

### API 키

Supabase는 2027년 초에 `anon`·`service_role` 키를 폐기한다([API keys](https://supabase.com/docs/guides/api/api-keys), 2026-12-22 확인). 그래서 새 키를 쓴다.

- 앱에는 publishable 키(`sb_publishable_...`)를 넣는다([설치용 APK](#설치용-apk)).
- `delete-account`는 플랫폼이 주는 `SUPABASE_PUBLISHABLE_KEYS`, `SUPABASE_SECRET_KEYS`의 `default` 키를 쓰고, 없으면 이전 키(`SUPABASE_ANON_KEY`, `SUPABASE_SERVICE_ROLE_KEY`)를 쓴다.
- `smoke`는 `supabase projects api-keys --reveal`의 출력을 화면에 내지 않고 검사에 쓴다.

## 탈퇴 정리 주기 실행

`delete-account`가 202로 답한 탈퇴는 사진·레코드·Auth 사용자가 남아 재시도를 기다린다([withdrawal.md](withdrawal.md)). 호스팅 프로젝트에서는 DB가 10분마다 재시도를 건다.

1. pg_cron 작업 `leafdam-finish-withdrawals`가 `private.sweep_withdrawals()`를 부른다.
2. 기다리는 탈퇴가 있으면 pg_net으로 `POST https://<ref>.supabase.co/functions/v1/delete-account`를 보낸다. bearer는 Vault의 정리 비밀값이다.
3. 함수가 남은 탈퇴를 모두 마무리하고 `{"finished": n, "pending": m}`으로 답한다.

- **설정 전에는 아무 일도 하지 않는다.** 마이그레이션은 함수만 만든다. 작업 예약과 Vault 값은 `private.configure_withdrawal_sweep(url, secret)`이 만들고, `secrets --apply`가 이 함수를 부른다. 로컬과 CI의 DB에는 작업도 요청도 없다.
- **다시 실행해도 같다.** `secrets --apply`를 다시 실행하면 비밀값을 새로 만들어 함수와 Vault 양쪽을 바꾼다. 작업과 Vault 항목은 이름마다 하나다. 기다리는 탈퇴가 없으면 요청을 보내지 않는다.
- **프로젝트 API 키를 보내지 않는다.** pg_net은 대기 중인 요청을 헤더까지 `net.http_request_queue`에 두고, DB에 로그인할 수 있는 역할은 누구나 이 표를 읽는다. 표의 소유자가 `supabase_admin`이라 프로젝트에서 권한을 줄일 수 없다([Supabase 안내](https://supabase.com/kb/troubleshooting/database-roles-can-read-request-headers-queued-by-pg_net-ad6357), 2026-12-22 확인). 그래서 secret 키 대신 이 재시도만 걸 수 있는 정리 비밀값(`WITHDRAWAL_SWEEP_SECRET`)을 보낸다. Data API는 `net` 스키마를 열지 않는다. `api.schemas`에 `net`을 넣지 않고, DB 로그인 역할을 새로 만들지 않는다.
- 정리 비밀값은 함수 비밀값과 Vault에만 있다. 자격 증명 파일이나 저장소에 두지 않는다.
- `leafdam-trim-cron-log` 작업이 매일 pg_cron 실행 기록 중 7일 넘은 것을 지운다.

확인과 중지는 SQL로 한다.

```sql
select jobname, schedule, active from cron.job where jobname like 'leafdam-%';
select status, return_message, start_time from cron.job_run_details order by start_time desc limit 5;
select private.sweep_withdrawals(true);                   -- 기다리는 탈퇴가 없어도 한 번 호출한다
select cron.unschedule('leafdam-finish-withdrawals');     -- 중지
```

## 백업

무료 플랜에는 자동 백업이 없다([Database Backups](https://supabase.com/docs/guides/platform/backups), 2026-12-22 확인). `scripts/supabase_backup.py`가 백업을 만든다.

```sh
scripts/supabase_backup.py backup                  # 지난 백업을 지우고 새 백업을 만든다
scripts/supabase_backup.py prune                   # 지난 백업만 지운다
SUPABASE_WORKDIR=<빈 로컬 스택> scripts/supabase_backup.py restore-local <백업 디렉터리>
```

- **위치:** `LEAFDAM_BACKUP_DIR`, 없으면 `~/leafdam-backups`. 저장소 안의 경로는 거부한다. 디렉터리는 700, 파일은 600이다. 백업에는 모든 계정의 주소, 비밀번호 해시, 기록, 사진이 들어 있고 암호화하지 않는다.
- **내용:** `<UTC 시각>/` 아래 `schema.sql`, `data.sql`(`supabase db dump`), `storage/growth-photos/...`(`supabase storage cp`로 계정 폴더마다 받은 사진 객체), `SHA256SUMS`. Vault 값과 pg_cron 작업은 덤프에 없다. Auth 감사 기록(`auth.audit_log_entries`)은 삭제된 계정의 주소를 계속 담고 있어서 백업하지 않는다. 덤프에 있는 사진을 하나라도 못 받으면 백업을 남기지 않고 실패한다.
- **대상:** 자격 증명 파일의 프로젝트에서 읽기만 한다. `--local`을 붙이면 로컬 스택을 백업한다.
- **백업은 7일을 넘기지 않는다:** `backup`과 `prune`은 이름의 UTC 날짜가 6일 이상 지난 백업을 지운다. 다음 날 실행 전에 7일을 넘길 백업이다. 그래서 하루에 한 번 실행하면 7일보다 오래된 백업이 없고, 최근 6일치 백업이 남는다. 끝나지 않은 백업(`.partial`)도 같은 규칙으로 지운다. 백업 이름이 아닌 항목은 건드리지 않는다.
- **탈퇴한 계정:** 탈퇴가 확정된 계정은 그 뒤에 만드는 백업에 들어가지 않는다. `delete-account`가 202로 답해 서버가 행과 사진을 아직 지우지 못한 계정도 같다. `backup`은 `private.withdrawals`에 있는 계정의 행을 덤프에서 뺀 다음 파일로 쓰고, 그 계정의 사진은 받지 않는다. 뺀 계정 수를 출력한다. 탈퇴 확정 전에 만든 백업은 7일 안에 지워진다. 그래서 `backup`이나 `prune`을 하루에 한 번 실행하면 탈퇴한 계정의 데이터는 탈퇴 확정부터 7일 안에 백업에서 사라진다. 서버의 정리가 그보다 오래 실패해도, 손으로 만든 백업이 있어도 같다. 실행을 거르면 그만큼 늦어진다.
- **어느 행이 탈퇴한 계정의 것인가:** 행에 그 계정의 id가 보이는지로 정하지 않는다. 다른 계정의 식물 id가 우연히 같아도 그 행은 남는다. 빼는 행은 네 가지다.
  1. `auth.users`에서 `id`가 그 계정인 행.
  2. `user_id` 열이 그 계정인 행. 표마다 같다.
  3. `storage` 스키마의 행 가운데 소유자(`owner`, `owner_id`)가 그 계정이거나, `growth-photos` 버킷에서 경로가 `<계정 id>/`로 시작하는 행. 서버가 탈퇴 때 지우는 사진 객체(`public.withdrawal_objects`)와 끝나지 않은 업로드가 여기에 든다. 사진 파일은 행이 남은 것만 백업에 둔다. 남은 계정의 폴더에 탈퇴한 계정 소유의 파일이 있으면 받은 뒤 지운다.
  4. 위 행을 외래 키로 가리키는 행. `backup`이 `supabase db query --read-only`로 DB의 외래 키를 읽어 따라간다. 세션의 `auth.mfa_amr_claims`처럼 `user_id` 열이 없는 표가 여기에 든다. 값이 비어 있는(null) 키는 따라가지 않는다.
- **판단할 수 없으면 백업을 남기지 않는다:** 외래 키 목록을 전부 읽지 못했을 때, 덤프에 `auth.users`나 `private.withdrawals`가 없을 때, 덤프의 표가 가리키는 표가 덤프에 없을 때 `backup`은 종료 코드 1로 끝나고 만들던 백업을 지운다. 마지막 경우는 로컬 스택과 도쿄 프로젝트의 백업(2026-12-23)에서 생기지 않았다.
- **예약:** 이 저장소는 예약을 설치하지 않는다. 배포 뒤 운영 쪽에서 `backup`을 하루 한 번 실행하도록 건다.

### 로컬 복원

`restore-local`은 로컬 스택에만 쓴다. 계정이 하나도 없는 스택이어야 한다(`supabase start` 직후나 `supabase db reset` 뒤).

1. `SHA256SUMS`와 파일을 대조한다. 다르면 거부한다.
2. `data.sql`을 한 트랜잭션으로 넣는다. 마이그레이션이 만든 행(버킷)은 덤프의 행으로 바뀐다. 덤프에 없는 표라도 바뀌는 표를 외래 키로 가리키면 비운다. 호스팅 프로젝트의 덤프에는 로컬 스택에만 있는 `storage.iceberg_namespaces`, `storage.iceberg_tables`가 없다.
3. 사진 객체를 Storage API로 같은 이름과 형식으로 올린다.

복원한 스택의 마이그레이션이 백업한 프로젝트와 같아야 한다. 열이 다르면 넣는 중에 실패하고 아무것도 남지 않는다.

백업에서 복원하면 백업 뒤에 탈퇴한 계정이 되살아난다. 서버에는 탈퇴한 사용자 id가 남지 않으므로(세션 id만 남는다) 복원한 DB만으로는 누가 탈퇴했는지 알 수 없다. 원래 프로젝트를 아직 읽을 수 있으면 `auth.users`를 비교해, 백업에만 있는 계정을 복원 직후 지운다.

## 무료 플랜 한도

2026-12-22에 Supabase 공식 문서에서 확인한 값이다. 유료 플랜이나 부가 기능은 새 승인이 필요하다.

| 항목 | 한도 | 출처 |
| --- | --- | --- |
| 일시 중지 | 7일 동안 활동이 적은 프로젝트는 중지된다. 하루 몇 건의 DB 요청이 일주일 이어지면 보통 중지되지 않는다. 중지 약 일주일 전에 경고 메일이 온다. 중지 뒤 1년 안에는 대시보드에서 되살린다 | [Project Pausing](https://supabase.com/docs/guides/platform/free-plan-pausing) |
| 기본 메일 | 프로젝트 조직의 팀 주소로만 보낸다. 다른 주소는 `Email address not authorized`로 실패한다. 시간당 2통이고 플랜을 올려도 같다. 외부 SMTP나 Send Email hook을 설정해야 풀린다 | [Custom SMTP](https://supabase.com/docs/guides/auth/auth-smtp), [Rate limits](https://supabase.com/docs/guides/auth/rate-limits) |
| DB 크기 | 프로젝트당 500 MB. 디스크는 2 GB 고정이고 95%에서 읽기 전용이 된다 | [Billing](https://supabase.com/docs/guides/platform/billing-on-supabase), [Database size](https://supabase.com/docs/guides/platform/database-size) |
| 파일 저장 | 1 GB. 파일 하나는 50 MB까지(앱 버킷은 20 MiB) | [Billing](https://supabase.com/docs/guides/platform/billing-on-supabase), [File limits](https://supabase.com/docs/guides/storage/uploads/file-limits) |
| Egress | 5 GB, 캐시된 egress 5 GB 따로 | [Egress](https://supabase.com/docs/guides/platform/manage-your-usage/egress) |
| 월 활성 사용자 | 50,000 | [Billing](https://supabase.com/docs/guides/platform/billing-on-supabase) |
| Edge Function 호출 | 월 500,000. 정리 작업은 기다리는 탈퇴가 있을 때만 호출한다 | 같음 |
| 프로젝트 수 | 무료 프로젝트 2개(중지된 프로젝트 제외) | 같음 |
| 백업 | 자동 백업 없음. `supabase db dump`를 권한다 | [Database Backups](https://supabase.com/docs/guides/platform/backups) |
| 사용자 지정 도메인 | 유료 플랜의 유료 부가 기능이다. `supabase.co`의 vanity 서브도메인도 유료 플랜이 필요하다 | [Custom domains](https://supabase.com/docs/guides/platform/custom-domains) |

기본 메일 제한 때문에 외부 SMTP를 설정하기 전에는 팀 주소로만 이메일 가입을 할 수 있고, 확인 메일은 시간당 2통까지 나간다. 첫 출시 앱은 Google로만 가입을 받고 이메일 가입을 숨겨서([auth-client.md](auth-client.md)) 이 제한에 걸리지 않는다. 메일 도메인과 SMTP는 만들지 않는다. 호스팅 프로젝트의 이메일 공급자는 끄지 않는다. 끄면 이미 만든 이메일 계정의 로그인도 막히는지 확인하지 않았다.

## 설치용 APK

debug APK는 디버그 키로 서명돼 바로 설치할 수 있다. 서버 주소와 키는 기존 설정([auth-client.md](auth-client.md))으로 빌드할 때만 넣는다. 저장소와 `local.properties`에는 넣지 않는다.

```sh
supabase projects api-keys --remote=<ref>     # publishable 키를 확인한다(공개해도 되는 키)
LEAFDAM_SUPABASE_URL=https://<ref>.supabase.co \
LEAFDAM_SUPABASE_ANON_KEY=<publishable 키> \
./gradlew :androidApp:assembleDebug
shasum -a 256 androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

- `-Pleafdam.supabase.url=`, `-Pleafdam.supabase.anonKey=`로 넘겨도 같다. secret 키나 `service_role` 키는 절대 넣지 않는다.
- Google 로그인을 넣으려면 `LEAFDAM_GOOGLE_WEB_CLIENT_ID=<웹 클라이언트 ID>`를 함께 준다. 이 값이 없는 APK에는 Google 버튼이 없고 이메일 가입도 기본으로 꺼져 있어서, 새 계정을 만들 수 없고 이미 만든 계정으로만 로그인한다. Google 클라이언트 secret은 빌드에 넣지 않는다.
- debug 빌드가 평문 HTTP를 허용하는 주소는 `10.0.2.2`, `127.0.0.1`, `localhost`뿐이다(`androidApp/src/debug/res/xml/network_security_config.xml`). 호스팅 주소는 HTTPS로만 붙는다.
- 키 없이 만든 release APK는 서명이 없어 설치할 수 없다. Play에 올릴 서명한 AAB는 [release.md](release.md#play-제출용-aab)에 있다.
- 버전은 `androidApp/build.gradle.kts`의 `versionName`, `versionCode`다.

## 테스트

호스팅 프로젝트 없이 실행한다. 로컬 스택 사본을 쓰는 방법은 [e2e-local.md](e2e-local.md)의 `SUPABASE_WORKDIR`를 따른다.

| 무엇 | 어디서 | 실행 |
| --- | --- | --- |
| 자격 증명 없음·권한·빠진 값·잘못된 ref 거부, 이 문서의 자격 증명 예시(비운 채로는 거부, 채우면 주석을 빼고 읽음), 위험한 단계와 CLI 명령 거부, 환경 변수 무시, 단계별 CLI 명령과 `--apply` 없는 실행, 올리는 설정, `config`가 보고서를 읽고 올리거나 거부하는 경우, 설치된 CLI가 가짜 Management API에 보내는 쓰기, CA 인증서 없는 Python 거부, 비밀값 파일 권한과 출력, 호스팅 백업 명령과 탈퇴 계정 제외(외래 키, id가 같은 다른 계정의 행 보존), 설치된 CLI에 있는 명령·플래그인지 | `scripts/supabase_hosted_test.py` (가짜 CLI, `config`는 설치된 CLI도) | `python3 scripts/supabase_hosted_test.py`. `SUPABASE_WORKDIR=<스택>`을 주면 `smoke` 단계를 로컬 스택에 실제로 돌린다. 이때 서비스 역할의 표 SELECT 권한을 잠시 빼서 호스팅과 같게 하고, 행 수 확인의 세 결과(0행, 행이 남음, 확인 못 함)를 본다 |
| 서버 smoke(새 키와 이전 키) | `scripts/supabase_smoke.py` | `SUPABASE_WORKDIR=<스택> python3 scripts/supabase_smoke.py --local`. 이전 키는 `--legacy-keys`를 붙인다 |
| `smoke`의 거부·삭제·빈 상태 검사 16개에 503, 답 없음, 끊긴 연결, 429, 같은 상태 코드의 다른 오류, 기대한 본문을 담은 500을 넣으면 모두 "not verified"로 실패하고 종료 코드 1, 거부 대신 200이면 허용으로 실패, 오류가 없으면 통과. 일부 답만 바꾸면 그 답을 받는 검사만 "not verified"로 실패: HTTP 400만으로는 상태가 400인 거부만 통과, 본문 `statusCode`에 원래 상태를 적은 HTTP 400은 Storage의 거부만 통과, `statusCode`가 503인 Storage의 답, 다른 API의 필드에 적은 오류 코드와 메시지, 표 하나가 빠진 다른 계정의 행. Storage가 상태를 HTTP 상태로 보내면 통과 | `scripts/supabase_smoke_test.py` (로컬 스택 앞의 `127.0.0.1` 프록시) | `SUPABASE_WORKDIR=<계정 없는 스택> python3 scripts/supabase_smoke_test.py` |
| 설정 전에는 요청 없음, 202로 남은 탈퇴를 예약 작업만으로 마무리, 이후 실행은 요청 없음, 다시 설정해도 작업·Vault 항목 하나씩, 틀린 비밀값 거부 | `scripts/supabase_sweep_e2e.py` | 스택의 `supabase/functions/.env`에 `WITHDRAWAL_SWEEP_SECRET=<32자 이상>`을 넣고 스택을 시작한 뒤 `SUPABASE_WORKDIR=<스택> python3 scripts/supabase_sweep_e2e.py` |
| 정리 함수의 권한, 설정 전 무동작, 설정 덮어쓰기, 요청에 API 키가 없는지 | `supabase/tests/database/withdrawal_sweep.test.sql` (19개) | `supabase test db` |
| 백업 권한과 내용, 탈퇴한 계정 셋(삭제 대기, 8일째 삭제 대기, 삭제 완료)의 주소·사진·행이 백업에 없음, 탈퇴한 계정의 id와 같은 id를 가진 다른 계정의 식물·기록·사진이 백업과 복원에 남음, 다른 스택으로 복원한 뒤 모든 표의 행과 사진 바이트 비교, 덤프에 없는 표가 바뀌는 표를 가리키는 스택으로 복원, 복원한 계정 로그인, 손상된 백업과 두 번째 복원 거부, 6일 이상 지난 백업 삭제 | `scripts/supabase_backup_e2e.py` | `SUPABASE_WORKDIR=<원본 스택> RESTORE_WORKDIR=<빈 스택> python3 scripts/supabase_backup_e2e.py` |

모든 스크립트는 마지막 줄이 `ALL PASS`이고, 실패가 있으면 exit 1이다.
