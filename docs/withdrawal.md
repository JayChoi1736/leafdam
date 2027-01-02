# 탈퇴: 즉시 삭제와 확정 직후 세션 거부

계정 탈퇴는 유예 없이 바로 처리한다. 재인증 → 서버가 계정을 탈퇴 상태로 표시하고 모든 세션을 끝냄 → 사진 객체 → 레코드 → Auth 사용자 순으로 지운다. 탈퇴를 표시한 순간부터 그 계정의 모든 기기 요청과 토큰 갱신을 거부한다. 서비스 결정 문서의 TW-1~TW-4, CF-6과 [account-data-boundary.md](account-data-boundary.md)의 ACC-07·ACC-08, AC-10·AC-11을 따른다.

범위 밖: 탈퇴 유예·철회, 오프라인 탈퇴 접수(AB-6은 온라인 전용으로 구현), 이미 발급된 서명 URL의 즉시 무효화(AB-12 미결정). 백업은 7일 안에 지운다([supabase-hosted.md](supabase-hosted.md)).

## 왜 세션 검사가 필요한가

Supabase는 access token을 만료(1시간)까지 받아 준다. 세션이 끝나도(전체 로그아웃, 탈퇴) 그 토큰으로 읽고 쓸 수 있다. 그래서 모든 경로가 토큰의 `session_id`를 `auth.sessions`와 대조한다(`supabase/migrations/20261221180000_withdrawal.sql`).

| 경로 | 끝난 세션의 결과 |
| --- | --- |
| REST 전체 (`private.check_request()`, 요청마다 먼저 실행) | 401 `session_revoked`, 탈퇴한 계정이면 401 `account_deleted`. 테이블 경로 거부(403)보다 먼저다 |
| `rpc/sync_write` | 같은 401. 재전송이나 충돌처럼 쓰지 않고 답하는 경우도 거부한다 |
| 테이블 (`owner_select` 정책, 쓰기 트리거 `check_writer_session`) | 읽으면 0행, 쓰면 401 |
| Storage `growth-photos` 정책 | 받기·서명 URL 발급은 404, 올리기·삭제는 403 (본문 `statusCode`) |
| 토큰 갱신, 새 로그인 | 세션·갱신 토큰이 없어 거부. 탈퇴 중인 사용자는 로그인 금지(`banned_until`) |

이미 발급된 서명 URL은 객체가 지워지거나 5분이 지날 때까지 열린다(AB-12 미결정, 판정하지 않음). 객체를 지운 뒤에는 열리지 않는다.

## 서버 (`supabase/functions/delete-account`)

앱은 Edge Function `POST /functions/v1/delete-account`를 방금 로그인한 세션으로 부른다.

1. `rpc/begin_withdrawal`(호출자 세션): 세션이 5분 안에 로그인한 것이 아니면 403 `reauthentication_required`. 한 트랜잭션에서 계정을 `private.withdrawals`에 표시하고, 모든 세션 id를 `private.withdrawn_sessions`에 남기고, 세션을 모두 지우고(갱신 토큰도 함께), 로그인을 막는다. 커밋 순간부터 모든 기기가 거부된다. 아직 아무것도 지우지 않았다.
2. 서비스 키로 사진 객체를 Storage API로 지운다(바이트 포함).
3. `rpc/finish_withdrawal`: 계정의 객체가 하나라도 남아 있으면 거부(55000). 없으면 사진 메타데이터·성장 기록·이력·일정·식물·요청 기록을 지운다.
4. Auth admin API로 사용자를 지운다.

| 응답 | 뜻 |
| --- | --- |
| 200 `{"status":"deleted"}` | 모두 지웠다 |
| 202 `{"status":"withdrawn"}` | 탈퇴는 확정(모든 요청 거부)됐고 2~4 중 한 단계가 실패해 남은 삭제가 재시도를 기다린다 |
| 401 `session_revoked` / `account_deleted` | 호출 세션이 이미 끝났다 |
| 403 `reauthentication_required` | 다시 로그인한 뒤 5분 안에 요청해야 한다 |

실패한 단계에서 멈추고, 계정은 탈퇴 상태로 계속 거부된다. 서비스 키나 정리 비밀값(`WITHDRAWAL_SWEEP_SECRET`)을 bearer로 부르면 남은 탈퇴를 모두 마무리하고 `{"finished": n, "pending": m}`을 돌려준다.

호스팅 프로젝트에서는 DB가 10분마다 이 호출을 건다(`supabase/migrations/*_withdrawal_sweep.sql`). pg_cron이 `private.sweep_withdrawals()`를 부르고, 기다리는 탈퇴가 있으면 pg_net으로 함수를 호출한다. `private.configure_withdrawal_sweep()`으로 함수 주소와 정리 비밀값을 Vault에 넣기 전에는 작업도 요청도 없어서 로컬과 CI에서는 아무 일도 하지 않는다. 설정, 정리 비밀값을 따로 두는 이유, 확인 방법은 [supabase-hosted.md](supabase-hosted.md)의 "탈퇴 정리 주기 실행"에 있다.

함수는 플랫폼의 JWT 검사 없이 배포한다(`supabase/config.toml`의 `verify_jwt = false`). bearer가 정리 비밀값이나 서비스 키가 아니면 `begin_withdrawal`로 넘기고, PostgREST가 그 토큰을 계정의 세션으로 검증한다.

`rpc/session_withdrawn(session_id)`는 로그인 없이 부를 수 있는 유일한 함수다. 그 세션이 탈퇴한 계정의 것이었는지만 답하고 계정 데이터는 읽지 않는다. 세션 id는 그 토큰을 가졌던 기기만 안다. `withdrawn_sessions`에는 세션 id와 시각만 남고 사용자 id는 없다. 이 기록의 보존 기간은 운영에서 정한다.

## 앱

| 상황 | 동작 |
| --- | --- |
| 계정 화면 "계정 탈퇴" | 지워지는 것(식물·물주기·성장 기록·사진, 서버와 이 기기 모두)과 되돌릴 수 없음을 확인 창으로 먼저 묻는다. **본인 확인하고 탈퇴**를 누르면 탈퇴 화면(`WithdrawScreen.kt`)이 그 계정의 로그인 방식으로 본인을 확인한다([auth-client.md](auth-client.md)의 "로그인 방식"). Google 계정이면 Google 계정을 다시 고르고, 이메일 계정이면 비밀번호를 다시 입력한다(`Accounts.withdraw`). 이미 로그인해 있어도 매번 새로 확인한다. 다른 계정으로 확인하면 거부하고 그 세션을 바로 끝낸다. 키보드의 완료는 키보드만 닫는다 |
| 본인 확인이 안 됨(틀린 비밀번호, Google 취소·계정 없음·실패, 다른 계정, 연결 없음, 서버 오류) | 삭제를 요청하지 않는다. 기기와 서버 모두 그대로다(ACC-07: 온라인 전용). 이유마다 안내가 다르고 모두 탈퇴하지 않았다고 말한다 |
| 본인 확인 중에 그만둠 | **탈퇴하지 않기**와 뒤로 가기가 확인을 멈춘다. 늦게 온 세션은 쓰지 않고 삭제도 요청하지 않는다. 확인하는 동안 원래 세션이 끝나도 멈출 수 있다 |
| 삭제 요청을 보냄 | 보내기 전에 기기에 적는다. 적지 못하면 보내지 않는다. 보낸 뒤에는 멈출 수 없어서 뒤로 가기와 버튼을 잠근다. 화면이 다시 만들어져도 요청은 계속된다 |
| 서버가 삭제 전에 거부(401 `session_revoked`, 403) | 아무것도 지워지지 않았다. "계정을 탈퇴하지 않았어요"를 보이고 삭제 안내부터 다시 시작하게 한다 |
| 응답을 잃었거나 결과가 분명하지 않음 | 요청한 세션 id로 `session_withdrawn`을 물어 탈퇴됐으면 탈퇴로 처리한다. 아니면 아래 "결과를 모르는 탈퇴"다 |
| 탈퇴 확정(200·202) | 세션을 이 기기에서만 지우고 `AccountState.Deleted`가 된다. 그 계정의 식물·일정·이력·성장 기록·사진 메타데이터·사진 파일·미전송 변경·서버 id를 지운다(`AccountPartitions.removeAccount`). 화면은 "계정을 삭제했어요"를 보여 주고, 확인을 누르면 로그아웃 상태가 된다. 확인 전에는 재시작해도 안내가 남는다 |
| 기기에서 지우는 순서 | 로그인 전 구획을 먼저 보여 준 뒤, 레코드가 아직 가리키는 사진 파일을 지우고, 마지막에 레코드를 한 트랜잭션으로 지운다. 중간에 앱이 멈추면 레코드와 탈퇴 표식이 남아 다음 시작에 다시 실행되고 남은 파일을 찾아 지운다(ACC-08) |
| 사진 파일 삭제를 저장소가 거부함 | `GrowthPhotos.delete`가 false를 돌려준다(이미 없는 파일은 지운 것으로 본다). 파일이 하나라도 남으면 레코드를 지우지 않고 보이지 않게 둔다. 다음 시작과 확인 버튼이 다시 지운다. 그동안 "계정은 삭제했지만 이 기기의 사진을 모두 지우지는 못했어요"가 나오고, 확인을 눌러도 로그아웃 상태로 넘어가지 않는다(탈퇴 표식 유지) |
| 다른 기기에서 탈퇴됨 (TW-2, CF-6) | 다음 요청이 401이면 곧바로 토큰을 갱신해 본다(`Accounts.sessionRefused`). 갱신이 거부되면 끝난 세션 id로 `session_withdrawn`을 묻고, 참이면 위와 같이 안내하고 지운다. 거짓(다른 기기의 전체 로그아웃 등)이면 기존처럼 다시 로그인을 기다린다. 답이 없으면 다음 실행에서 다시 묻는다 |
| 미전송 변경 (TW-3) | 서버가 401로 거부하므로 탈퇴한 계정을 되살리지 못한다. 큐는 401에서 그 회차를 멈추고, 탈퇴가 확인되면 변경을 모두 버린다 |

다른 계정과 로그인 전 기록은 그대로 둔다.

### 결과를 모르는 탈퇴

`Accounts.withdrawals`가 계정마다 탈퇴가 어디까지 갔는지 갖고 있다(`auth/Withdrawal.kt`).

| 상태 | 뜻 | 할 수 있는 것 |
| --- | --- | --- |
| `Confirming` | 본인 확인 중. 아무것도 보내지 않았다 | 멈추기 |
| `Sending` | 삭제 요청을 보냈고 답을 기다린다 | 없음 |
| `Unconfirmed` | 삭제됐는지 알 수 없다 | 결과 확인만 |
| `Refused` | 서버가 삭제 전에 거부했다 | 처음부터 다시 |

`Unconfirmed`에서는 삭제를 다시 요청하지 않는다. `session_withdrawn`의 false는 서버가 요청을 받지 못한 것과 아직 처리하는 것을 구별하지 않기 때문이다. 화면에는 **탈퇴 결과 확인**과 **돌아가기**만 있고, 계정 화면의 **계정 탈퇴** 자리에도 결과 확인이 온다. 계정 id와 요청한 세션 id를 기기 보안 저장소에 적어 두므로 재시작하거나 세션이 끝나도 그대로다. 다시 로그인은 할 수 있다. 서버가 탈퇴됐다고 답하면 탈퇴 확정과 똑같이 처리한다.

로그아웃해도 이 확인은 끝나지 않는다. 지워야 할 기록이 이 기기에 남아 있기 때문이다. 로그인한 계정이 없으면 로그아웃한 때와 앱을 시작할 때마다 한 번 묻고, 탈퇴됐다고 답하면 안내하고 그 계정의 기록을 지운다(`Accounts.settleWhileSignedOut`). 다른 계정이 로그인해 있는 동안에는 묻지 않는다.

알려진 한계: 요청이 서버에 닿지 못했으면 서버는 계속 false로 답한다. 그 기기의 앱에서는 탈퇴를 다시 시작할 수 없고, 다른 기기에서는 할 수 있다.

### 메일로 탈퇴 요청

결과를 모르는 사용자에게 공개 탈퇴 요청 페이지를 여는 버튼을 보일 수 있다. 버튼은 빌드에 `leafdam.withdrawalPageUrl`을 넣을 때만 나온다. 지금은 비워 둔다. 앱 밖에서 본인을 확인하고, 계정을 지우고, 지운 것을 확인해 알리는 운영 절차가 승인되지 않았기 때문이다. 비어 있으면 "지금은 메일로 탈퇴를 요청할 수 없어요"라고 알린다. 버튼은 주소만 브라우저로 연다. 계정 정보를 주소에 넣지 않고, 메일을 보내도 앱의 탈퇴 상태는 바뀌지 않는다.

## 테스트

| 무엇 | 어디서 | 실행 |
| --- | --- | --- |
| 세션 거부 구조(모든 테이블·사진 정책), 재인증, 탈퇴 표시·세션 종료·로그인 금지, TW-1 모든 경로 거부, TW-3, TW-4 순서(객체가 남으면 레코드 삭제 거부), `session_withdrawn` | `supabase/tests/database/withdrawal.test.sql` (56개) | `supabase test db` |
| 실제 HTTP: 재인증 없는 탈퇴 거부, **사진 삭제 실패를 주입한 상태에서** 다른 기기 Y의 기존 토큰이 읽기·쓰기·테이블·사진 받기/올리기/삭제/서명 URL·Auth에서 거부되고 갱신·새 로그인도 거부됨, 사진·레코드·사용자가 모두 남아 있음, 장애가 풀린 뒤 서비스 키 재시도로 모두 삭제, B는 그대로, 장애 없는 탈퇴는 한 번에 200, 같은 주소 재가입은 빈 새 계정 | `scripts/supabase_withdrawal_e2e.py` | `SUPABASE_WORKDIR=<스택> python3 scripts/supabase_withdrawal_e2e.py` (마지막 줄 ALL PASS) |
| 주기 정리: 설정 전에는 작업·요청 없음, 설정 덮어쓰기, API 역할은 실행 불가, 요청에 정리 비밀값만 실림 | `supabase/tests/database/withdrawal_sweep.test.sql` (19개) | `supabase test db` |
| 주기 정리 실제 경로: 202로 남은 탈퇴를 수동 호출 없이 pg_cron → pg_net → 함수가 마무리, 이후 실행은 요청 없음, 틀린 비밀값 거부 | `scripts/supabase_sweep_e2e.py` | [supabase-hosted.md](supabase-hosted.md) "테스트" |
| `Accounts.withdraw`, 탈퇴 표식 유지, 갱신 거부 뒤 `session_withdrawn` 판정, 401 직후 갱신, 보내기 전 중단과 늦은 답, 보낸 뒤 계속됨, 응답별 판정, 결과를 모르는 동안 다시 보내지 않음(재시작 포함), 로그아웃한 뒤에도 결과 확인 | `AccountDeletionTest` (host) | `./gradlew :shared:testAndroidHostTest` |
| 계정 구획 삭제(다른 계정·로그인 전 기록 유지, 파일을 지우는 동안 레코드 유지), 사진 파일 삭제 중 앱이 멈춘 뒤 재시작하면 남은 파일까지 삭제, 저장소가 파일 삭제를 거부하면 레코드 유지·복구 뒤 재시작하면 삭제, 이미 없는 파일과 삭제 거부 구분, 401에서 큐 회차 멈춤 | `AccountPartitionsTest`, `GrowthRecordsTest`, `ChangeQueueTest` (기기) | `:shared:api34AndroidDeviceTest` |
| 탈퇴 화면(가짜 서버): 틀린 비밀번호, 취소, 탈퇴 뒤 그 계정만 삭제, 재시작 뒤 안내 유지, 사진 파일 삭제 거부 중 확인을 눌러도 안내·문구 유지, 복구 뒤 시작에서 삭제 | `AccountSwitchTest` (앱) | `:androidApp:api34DebugAndroidTest` |
| 탈퇴 화면(가짜 서버와 가짜 Google): 로그인 방식마다 보이는 것, 본인 확인 중 그만두기, 보낸 뒤 잠김과 회전, 결과를 모르는 동안 결과 확인만, 거부 뒤 처음부터, 메일 페이지 | `AccountProofTest` (앱) | `:androidApp:api34DebugAndroidTest` |
| 앱 + 로컬 Supabase: 다른 기기 탈퇴 뒤 오프라인 미전송 식물이 서버에 닿지 않고 앱이 안내·삭제, 앱에서 탈퇴하면 다른 기기 첫 요청 거부 | `WithdrawalLocalSupabaseTest` | `scripts/e2e_local.sh WithdrawalLocalSupabaseTest` |

기존 pgTAP의 `tests.act_as`는 이제 `auth.sessions` 행과 `session_id` 클레임을 함께 만든다. 세션 없는 토큰은 거부되기 때문이다.

새 테이블을 더할 때: `owner_select` 정책에 `(select private.session_ok())`, 쓰기 트리거 `check_writer_session`을 붙이고(`withdrawal.test.sql` 구조 검사가 빠진 것을 잡는다), `finish_withdrawal`의 삭제 목록에 넣는다. 새 pgTAP 파일의 `act_as`도 세션을 만들어야 한다.
