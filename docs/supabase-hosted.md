# 호스팅 Supabase: 배포, 탈퇴 정리, 백업

잎담 서버를 Supabase Cloud 무료 플랜(서울, `ap-northeast-2`)에 올리는 절차다. 스크립트는 로컬 Supabase와 가짜 CLI로만 검증했다([테스트](#테스트)). 호스팅 프로젝트 생성과 실제 배포는 이 문서의 단계를 따라 따로 한다.

범위 밖: 도메인, 외부 SMTP, Google OAuth 클라이언트, 유료 플랜과 부가 기능, Play 출시. 로컬 개발은 [supabase-local.md](supabase-local.md)다.

## 준비

- Supabase CLI 3(검증한 버전 3.7.0), Python 3.11 이상, Docker.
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
| `preflight` | CLI 버전, 자격 증명 파일, 마이그레이션, 함수, 올릴 설정을 확인한다. 프로젝트에 접속하지 않는다 | 같음 |
| `link` | `supabase link <ref>`. 이 체크아웃의 기본 대상을 정한다 | 같음 |
| `migrations` | `db push --dry-run`으로 적용될 마이그레이션을 보여 준다 | dry run을 다시 보여 준 뒤 `db push`, 이어서 `migration list` |
| `function` | 배포할 함수 이름을 보여 준다 | `functions deploy delete-account --no-verify-jwt` |
| `config` | `config diff`로 프로젝트 설정과의 차이를 보여 준다 | 차이를 다시 본 뒤 `config push` |
| `secrets` | 설정할 이름을 보여 준다 | 함수 비밀값과 Vault에 새 정리 비밀값을 넣고 정리 작업을 예약한다 |
| `sweep-check` | 할 일을 보여 준다 | DB가 함수를 한 번 부르게 하고 응답이 200인지 본다 |
| `smoke` | 할 일을 보여 준다 | `scripts/supabase_smoke.py`를 프로젝트에 실행한다. 첫 배포에는 `--expect-empty`를 붙인다 |

- 모든 CLI 호출은 `--remote=<ref>`로 대상을 명시한다. 스크립트가 실행하는 CLI 명령은 정해져 있다. `db reset`, 프로젝트·함수·비밀값·객체 삭제, `--prune`, 이력 수정(`migration repair`)은 단계 이름으로도 CLI 명령으로도 거부한다.
- `function`: `delete-account`는 플랫폼의 JWT 검사 없이 배포한다(`supabase/config.toml`의 `verify_jwt = false`). 정리 비밀값이 JWT가 아니기 때문이다. 함수는 호출자를 직접 확인한다. 계정의 세션은 PostgREST가 검증하고, 그 밖에는 정리 비밀값이나 서비스 키와 같은 bearer만 받는다.
- `smoke`: 메일을 보내지 않는다. Auth admin API로 확인된 계정 두 개를 만들고, 동기화, 사진, 다른 계정 차단, 서명 URL 만료, 탈퇴를 확인한 뒤 계정과 객체를 지운다. 탈퇴한 시험 계정의 세션 id는 `private.withdrawn_sessions`에 남는다([withdrawal.md](withdrawal.md)).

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

올리지 않는 값: `site_url`과 리디렉션 주소(`127.0.0.1`), 메일 빈도와 한도(로컬 시험값), Mailpit, 포트, Google 로그인 자리. 차이 출력에 로컬 주소가 보이면 `config --apply`가 올리지 않고 멈춘다.

`site_url`은 프로젝트 기본값으로 남는다. 가입 확인 링크는 확인을 마친 뒤 `site_url`로 이동하는데, 그 주소에 잎담 페이지가 없다. 확인 뒤에는 앱으로 돌아가 로그인한다. 이 동작은 호스팅 프로젝트에서 아직 확인하지 않았다. 도메인이 정해지면 `site_url`을 설정한다.

### API 키

Supabase는 2027년 초에 `anon`·`service_role` 키를 폐기한다([API keys](https://supabase.com/docs/guides/api/api-keys), 2026-12-22 확인). 그래서 새 키를 쓴다.

- 앱에는 publishable 키(`sb_publishable_...`)를 넣는다([설치용 APK](#설치용-apk)).
- `delete-account`는 플랫폼이 주는 `SUPABASE_PUBLISHABLE_KEYS`, `SUPABASE_SECRET_KEYS`의 `default` 키를 쓰고, 없으면 이전 키(`SUPABASE_ANON_KEY`, `SUPABASE_SERVICE_ROLE_KEY`)를 쓴다.
- `smoke`는 `supabase projects api-keys --reveal`의 출력을 화면에 내지 않고 시험 스크립트에 넘긴다.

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
- **예약:** 이 저장소는 예약을 설치하지 않는다. 배포 뒤 운영 쪽에서 `backup`을 하루 한 번 실행하도록 건다.

### 로컬 복원

`restore-local`은 로컬 스택에만 쓴다. 계정이 하나도 없는 스택이어야 한다(`supabase start` 직후나 `supabase db reset` 뒤).

1. `SHA256SUMS`와 파일을 대조한다. 다르면 거부한다.
2. `data.sql`을 한 트랜잭션으로 넣는다. 마이그레이션이 만든 행(버킷)은 덤프의 행으로 바뀐다.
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

기본 메일 제한 때문에 외부 SMTP를 설정하기 전에는 팀 주소로만 이메일 가입을 할 수 있고, 확인 메일은 시간당 2통까지 나간다.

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
- debug 빌드가 평문 HTTP를 허용하는 주소는 `10.0.2.2`, `127.0.0.1`, `localhost`뿐이다(`androidApp/src/debug/res/xml/network_security_config.xml`). 호스팅 주소는 HTTPS로만 붙는다.
- release 빌드는 서명 설정이 없어 설치할 수 없다. 출시 서명은 Play 출시 작업에서 다룬다.
- 버전은 `androidApp/build.gradle.kts`의 `versionName`, `versionCode`다.

## 테스트

호스팅 프로젝트 없이 실행한다. 로컬 스택 사본을 쓰는 방법은 [e2e-local.md](e2e-local.md)의 `SUPABASE_WORKDIR`를 따른다.

| 무엇 | 어디서 | 실행 |
| --- | --- | --- |
| 자격 증명 없음·권한·빠진 값·잘못된 ref 거부, 이 문서의 자격 증명 예시(비운 채로는 거부, 채우면 주석을 빼고 읽음), 위험한 단계와 CLI 명령 거부, 환경 변수 무시, 단계별 CLI 명령과 `--apply` 없는 실행, 올리는 설정, 비밀값 파일 권한과 출력, 호스팅 백업 명령과 탈퇴 계정 제외, 설치된 CLI에 있는 명령·플래그인지 | `scripts/supabase_hosted_test.py` (가짜 CLI) | `python3 scripts/supabase_hosted_test.py`. `SUPABASE_WORKDIR=<스택>`을 주면 `smoke` 단계를 로컬 스택에 실제로 돌린다 |
| 서버 smoke(새 키와 이전 키) | `scripts/supabase_smoke.py` | `SUPABASE_WORKDIR=<스택> python3 scripts/supabase_smoke.py --local` |
| 설정 전에는 요청 없음, 202로 남은 탈퇴를 예약 작업만으로 마무리, 이후 실행은 요청 없음, 다시 설정해도 작업·Vault 항목 하나씩, 틀린 비밀값 거부 | `scripts/supabase_sweep_e2e.py` | 스택의 `supabase/functions/.env`에 `WITHDRAWAL_SWEEP_SECRET=<32자 이상>`을 넣고 스택을 시작한 뒤 `SUPABASE_WORKDIR=<스택> python3 scripts/supabase_sweep_e2e.py` |
| 정리 함수의 권한, 설정 전 무동작, 설정 덮어쓰기, 요청에 API 키가 없는지 | `supabase/tests/database/withdrawal_sweep.test.sql` (19개) | `supabase test db` |
| 백업 권한과 내용, 탈퇴한 계정 셋(삭제 대기, 8일째 삭제 대기, 삭제 완료)의 id·주소·사진이 백업에 없음, 다른 스택으로 복원한 뒤 모든 표의 행과 사진 바이트 비교, 복원한 계정 로그인, 손상된 백업과 두 번째 복원 거부, 6일 이상 지난 백업 삭제 | `scripts/supabase_backup_e2e.py` | `SUPABASE_WORKDIR=<원본 스택> RESTORE_WORKDIR=<빈 스택> python3 scripts/supabase_backup_e2e.py` |

모든 스크립트는 마지막 줄이 `ALL PASS`이고, 실패가 있으면 exit 1이다.
