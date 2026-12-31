# 앱 로그인과 세션

앱은 Google 계정으로 가입·로그인하고, 이미 만든 이메일 계정으로 로그인·로그아웃한다. 세션은 기기 보안 저장소에 두었다가 다시 켤 때 복원한다. 첫 Android 출시에서는 Google로만 가입을 받는다(2026-12-24 결정). 이메일 가입은 빌드 설정으로 꺼 두었고 코드는 남아 있다. 실제 Google OAuth 클라이언트, 메일 발송(SMTP), 공급자 계정은 만들지 않았다. 실제 Google 계정으로 로그인해 본 적은 없다. 계정별 로컬 구획과 로그아웃 전 미전송 확인(CF-5)은 [account-partition.md](account-partition.md)에 있다. 서버 동기화와 탈퇴는 이 문서 범위 밖이다.

## 설정

서버 주소와 공개 키(publishable 키 또는 이전 anon 키)는 빌드할 때만 넣는다. 저장소에는 아무 값도 없다. 호스팅 서버용 APK 빌드는 [supabase-hosted.md](supabase-hosted.md)의 "설치용 APK"에 있다.

| 값 | Gradle 속성 | 환경 변수 | `local.properties` |
| --- | --- | --- | --- |
| 서버 주소 | `-Pleafdam.supabase.url=` | `LEAFDAM_SUPABASE_URL` | `leafdam.supabase.url=` |
| anon 키 | `-Pleafdam.supabase.anonKey=` | `LEAFDAM_SUPABASE_ANON_KEY` | `leafdam.supabase.anonKey=` |
| Google 웹 클라이언트 ID | `-Pleafdam.google.webClientId=` | `LEAFDAM_GOOGLE_WEB_CLIENT_ID` | `leafdam.google.webClientId=` |
| 이메일 가입 | `-Pleafdam.emailSignUp=true` | `LEAFDAM_EMAIL_SIGN_UP=true` | `leafdam.emailSignUp=true` |
| 탈퇴 요청 페이지 | `-Pleafdam.withdrawalPageUrl=` | `LEAFDAM_WITHDRAWAL_PAGE_URL` | `leafdam.withdrawalPageUrl=` |

- 왼쪽부터 먼저 찾는다. 빌드가 `BuildConfig`에 넣는다(`androidApp/build.gradle.kts`).
- 주소나 키가 비어 있으면 계정 기능이 꺼진다. 설정에 로그인 입구가 없고 기록은 이 기기에서만 쓴다. CI 빌드가 이 상태다.
- Google 클라이언트 ID가 비어 있으면 Google 버튼을 숨긴다.
- 이메일 가입은 값이 `true`일 때만 켜진다. 비어 있거나 `false`이면 꺼져 있다. 다른 값이면 빌드가 실패한다. 꺼져 있으면 어느 화면에도 이메일 가입과 그 안내가 없다. 이미 만든 이메일 계정의 로그인, 재인증, 탈퇴는 그대로다. `scripts/e2e_local.sh`만 이 값을 켠다.
- 탈퇴 요청 페이지는 탈퇴 결과를 확인하지 못한 사용자에게 여는 공개 웹 주소다. `https://` 주소만 받는다. 메일로 탈퇴를 받는 절차가 승인되기 전에는 비워 둔다([withdrawal.md](withdrawal.md)의 "메일로 탈퇴 요청").
- Google 클라이언트 ID도 없고 이메일 가입도 꺼져 있으면 그 빌드에서는 새 계정을 만들 수 없다. 입구 문구가 "로그인"이 된다. 기존 계정 로그인과 계정 없이 쓰기는 그대로다.
- 에뮬레이터는 호스트의 `127.0.0.1`을 `10.0.2.2`로 부른다. 로컬 서버는 `http://10.0.2.2:54321`이다. debug 빌드만 이 주소들(`10.0.2.2`, `127.0.0.1`, `localhost`)에 평문 HTTP를 허용한다(`androidApp/src/debug/res/xml/network_security_config.xml`). release 빌드는 HTTPS만 쓴다.

## 화면

| 상태 | 설정 | 계정 화면 |
| --- | --- | --- |
| 로그아웃 | 아래 표의 문구가 적힌 계정 행 | 아래 표 |
| 로그인 | 로그인한 주소가 적힌 행 | 로그인한 주소, 동기화, 백업 및 복원, 로그아웃, 계정 탈퇴 |
| 로그인, 서버 연결 안 됨 | 같은 행에 "지금은 로그인 상태를 확인할 수 없어요" 안내 | 같음 |
| 재인증 필요 | 만료 안내와 "다시 로그인". 오늘에도 같은 안내가 있다 | 만료된 계정의 주소, 그 계정의 로그인 방식에 맞는 확인 방법(아래 "로그인 방식"), "로그인 없이 계속 쓰기" |

로그아웃 상태의 화면은 빌드 설정에 따라 다르다. 계정이 필요한 화면(동기화, 백업 및 복원)의 버튼도 계정 행과 같은 문구를 쓴다.

| Google 클라이언트 ID | 이메일 가입 | 계정 행 | 계정 화면 |
| --- | --- | --- | --- |
| 있음 | 꺼짐(출시 빌드) | 로그인 또는 가입 | 시작 페이지. 하단 주 버튼 **Google 계정으로 계속하기**가 가입과 로그인을 함께 한다. 그 위에 **이메일로 로그인**과 **나중에 로그인**이 있다. **이메일로 로그인**은 이메일·비밀번호 폼을 연다. 폼에 가입 선택은 없고, 뒤로 가면 시작 페이지다 |
| 있음 | 켜짐 | 로그인 또는 가입 | 시작 페이지의 둘째 버튼이 **이메일로 로그인 또는 가입**이다. 폼에 **로그인**과 **가입** 선택이 있다 |
| 없음 | 꺼짐(기본) | 로그인 | 이메일·비밀번호 로그인 폼뿐이다. 가입이라는 말이 어디에도 없다 |
| 없음 | 켜짐(로컬 E2E) | 로그인 또는 가입 | **로그인**과 **가입** 가운데 하나, 이메일·비밀번호 |

- 이메일 가입을 켠 빌드에서 가입하면 확인 메일을 보냈다고 알린다. 로컬에서는 메일이 Mailpit(`http://127.0.0.1:54324`)에만 쌓인다. 메일의 링크를 연 뒤 로그인한다. 확인 전에 로그인하면 "아직 이메일을 확인하지 않았어요"가 나온다.
- 입력 검사: 이메일 형식, 비밀번호 6자 이상(서버 `minimum_password_length`와 같다). 통과해야 요청을 보낸다.
- 로그인·가입·Google 로그인이 실패해도 입력한 이메일과 비밀번호는 그대로 있고, 로컬 기록·사진은 건드리지 않는다(I-5). 데이터가 걱정될 만한 실패(틀린 비밀번호, 네트워크, 서버, 요청 과다, 취소)는 "이 기기의 기록은 그대로예요"를 함께 보여 준다. 문구는 `shared/.../ui/AccountText.kt`에 있다.
- 비밀번호 칸은 가려지고 화면 상태 저장(회전·프로세스 종료 복원)에 넣지 않는다.
- 로컬 기록은 계정별 구획에 있다. 로그인하면 그 계정 기록이, 로그아웃하면 계정 없이 만든 기록이 보인다. 로그인 전 기록은 다음에 로그인하는 계정이 가져간다(AB-1). 재인증을 기다리는 동안에는 지금까지처럼 그 계정 기록을 보여 준다(AB-2는 미결정). 자세한 규칙은 [account-partition.md](account-partition.md).

## 세션

`shared/.../auth/Accounts.kt`가 supabase-kt(Auth·PostgREST·Storage)를 감싼다. 화면은 `AccountState`(읽는 중, 로그아웃, 로그인, 재인증 필요)만 본다.

- **저장:** supabase-kt의 세션 저장소를 `StoredSessions`로 바꿨다. 값은 `KeystoreSecretStore`가 Android Keystore 안의 AES-256-GCM 키로 암호화해 `files/auth/session.bin`에 둔다. 키는 Keystore 밖으로 나오지 않는다. 값 이름을 연관 데이터로 묶어 파일을 바꿔 끼우면 풀리지 않는다. 풀리지 않는 파일(키 분실, 손상)은 지우고 로그아웃 상태로 시작한다. supabase-kt 기본 저장소(SharedPreferences)는 쓰지 않는다.
- **백업:** `files/` 전체가 OS 백업·기기 간 이전에서 빠진다(AB-11). `BackupRulesTest`가 이 두 파일 경로를 확인한다.
- **로그:** supabase-kt 로그를 끈다(`LogLevel.NONE`). 디버그 로그는 세션을 출력하기 때문이다(I-4). 예외 메시지는 화면에 보여 주지 않는다.
- **복원:** 앱을 켜면 저장된 세션을 읽는다. 액세스 토큰이 아직 유효하면 요청 없이 로그인 상태다. 만료됐으면 갱신한다.
- **네트워크 오류:** 갱신이 네트워크 때문에 실패하면 세션을 지우지 않고 "로그인, 서버 연결 안 됨"으로 보여 주며 supabase-kt가 10초마다 다시 시도한다.
- **만료·폐기:** 서버가 갱신을 거부하면(다른 기기에서 전체 로그아웃, 갱신 토큰 폐기) supabase-kt가 세션을 지운다. supabase-kt는 이것과 사용자가 고른 로그아웃을 구별하지 않는다. 그래서 사용자 로그아웃이 아닌데 세션이 지워지면 `StoredSessions`가 그 계정(id, 주소, 끝난 세션 id, 로그인 방식)을 재인증 표식으로 남기고, 앱은 그 계정에 다시 로그인하라고 안내한다. 표식은 재시작 뒤에도 남는다. 같은 계정으로 로그인하거나 "로그인 없이 계속 쓰기"를 누르면 지운다.
- **재인증 중 다른 계정:** 서버가 준 새 세션을 앱이 먼저 받아 계정을 확인한다. 재인증을 기다리는 계정과 다르면 그 세션을 저장하지도, 클라이언트 세션으로 쓰지도, 화면에 로그인 상태로 보이지도 않고 서버에서 바로 끝낸 뒤 "다른 계정이에요"라고 알린다(ACC-02). 서버 종료 요청은 앱 범위에서 돌아서 사용자가 화면을 떠나 로그인 요청이 취소돼도 끝까지 보낸다. 그동안과 그 뒤에도 상태는 재인증 대기다. 계정 전환은 로그아웃 → 로그인 순서로만 일어난다([account-partition.md](account-partition.md)).
- **로그아웃:** 서버에 이 기기 세션만 끝내라고 요청한다(`scope=local`). 네트워크가 없어도 기기의 토큰은 지운다. 그때 서버 쪽 갱신 토큰은 사용되지 않은 채 만료를 기다린다. Google 계정 선택 상태도 지운다(`clearCredentialState`). 세션을 끝내기 전에 화면을 손님 구획으로 바꾸고, 미전송 항목이 있으면 먼저 묻는다(CF-5, [account-partition.md](account-partition.md)).
- **알려진 한계:** 로그아웃·폐기 뒤에도 이미 발급된 액세스 토큰은 `exp`(1시간)까지 서버가 받는다(Supabase 기본 동작). 이 기기는 그 토큰을 지웠다. 즉시 거부는 탈퇴 카드(TW-1)에서 다룬다.

## 로그인 방식

재인증과 탈퇴는 그 계정이 실제로 쓰는 방법으로 본인을 확인한다. Google로만 가입한 계정에는 비밀번호가 없으므로 비밀번호를 묻지 않는다.

서버는 사용자의 로그인 방식을 두 곳에 적는다. `identities[].provider`와 `app_metadata.providers`다([Supabase Identities](https://supabase.com/docs/guides/auth/identities), supabase-kt 3.9.0의 `UserInfo.identities`, `UserInfo.appMetadata`). `signInMethodsOf`(`auth/SignInMethods.kt`)는 두 곳이 같을 때만 방식을 안다고 본다. 이메일 주소로 짐작하지 않는다.

| 두 곳의 값 | `SignInMethods` |
| --- | --- |
| `google` | `Google` |
| `email` | `Password`. 이 앱은 이메일 계정을 비밀번호로만 만든다 |
| `email`과 `google` | `Both` |
| 비었거나 서로 다르거나 다른 공급자가 있음 | `Unknown` |

방식은 세션과 함께 저장하고, 세션이 끝나면 재인증 표식에 옮겨 적는다. 그래서 오프라인이거나 세션이 만료된 뒤에도 안다. 이전 버전이 저장한 세션과 표식에는 방식이 없다. 그대로 읽고 `Unknown`으로 두었다가 서버가 새 세션을 주면(갱신, 로그인) 채운다.

두 화면은 같은 본인 확인 페이지(`ProofPage.kt`)를 쓴다. 무엇을 보일지는 `proofOf`가 정한다.

| 계정 | 이 빌드에 Google 클라이언트 ID 있음 | 없음 |
| --- | --- | --- |
| `Google` | Google 버튼. 비밀번호 칸은 없다 | 확인할 방법이 없다고 알리고 Google 로그인을 지원하는 잎담을 쓰라고 한다 |
| `Password` | 비밀번호 | 비밀번호 |
| `Both` | Google 버튼, **비밀번호로 확인 방식 바꾸기** | 비밀번호 |
| `Unknown` | `Both`와 같다. 문구는 "Google로 로그인해 왔다면"처럼 조건으로 말한다 | 비밀번호. 문구는 조건으로 말한다 |

비밀번호는 주소가 있어야 쓸 수 있다. 서버가 주소를 주지 않은 계정에는 비밀번호를 묻지 않고, `Google`이 아니면 `Unknown`으로 다룬다. 페이지를 열 때 키보드를 띄우지 않는다. 방식을 비밀번호로 바꿀 때만 그 입력에 포커스를 준다. 바꾸면 입력한 값과 안내가 지워진다.

## Google 로그인

`androidApp/.../GoogleCredentials.kt`가 Credential Manager로 Google ID 토큰을 받는다. 버튼을 눌렀을 때만 요청하는 "Sign in with Google" 버튼 흐름(`GetSignInWithGoogleOption`)을 쓴다. 바텀 시트(`GetGoogleIdOption`)는 기기에 Google 계정이 없으면 뜨지 않고, 버튼 흐름은 그때 계정을 추가하게 해 준다([Google 안내](https://developer.android.com/identity/sign-in/credential-manager-siwg), 2026-12-27 확인). Google이 유일한 가입 방법이라 버튼 흐름으로 바꿨다. Google Play가 있는 API 36 에뮬레이터에서 Google 계정 없이, 자리만 채운 클라이언트 ID로 두 방식을 눌러 봤다(2026-12-27). 바텀 시트는 Google 화면 없이 "계정 없음"으로 끝났다. 버튼 흐름은 Google의 계정 추가 화면을 열었고, 거기서 뒤로 가면 취소 안내가 나왔다.

1. 요청마다 32바이트 난수 nonce를 만들고, 그 SHA-256(hex)을 `GetSignInWithGoogleOption`에 넣는다. 대상(audience)은 설정한 웹 클라이언트 ID다.
2. 받은 ID 토큰과 원래 nonce를 Supabase `token?grant_type=id_token`(provider `google`)으로 보낸다. 서버가 토큰의 `nonce`와 해시를 맞춰 본다. 라이브러리가 정한 두 자격 증명 타입(`TYPE_GOOGLE_ID_TOKEN_CREDENTIAL`, `TYPE_GOOGLE_ID_TOKEN_SIWG_CREDENTIAL`)을 모두 받는다.
3. 취소, 기기에 계정 없음, 그 밖의 실패를 구별해 안내한다. 어느 경우도 요청을 보내지 않는다.

버튼은 Google이 정한 모양과 공식 로고를 쓴다([design.md](design.md)의 "Google 버튼"). 시작 페이지와 다시 로그인 페이지에 있다. 탈퇴 페이지의 버튼은 계정을 지우는 버튼이라 Google 모양을 쓰지 않는다.

실제 클라이언트 ID가 없으므로 모의 테스트로만 확인한다. 실제 Google 계정으로 하는 가입과 로그인은 확인하지 않았다. 실제로 쓰려면 Google Cloud에서 웹 클라이언트를 만들고, 그 ID를 위 설정과 서버의 Google 공급자 설정(로컬은 `supabase/.env`의 `[auth.external.google]`, 호스팅은 대시보드)에 넣고, Android 클라이언트(패키지 이름, 서명 SHA-1)도 등록해야 한다. 이 작업은 하지 않았다.

## 테스트

| 테스트 | 실행 | 확인하는 것 |
| --- | --- | --- |
| `AccountsTest` (shared, 16개) | `./gradlew :shared:testAndroidHostTest` (CI 포함) | Ktor 모의 서버로: 로그인 후 저장과 재시작 복원(요청 없음), 틀린 비밀번호·미확인 메일·네트워크·서버·요청 과다 오류, 가입 확인 메일, 갱신 거부 → 재인증과 재시작 뒤 유지, 같은 계정 재로그인, 다른 계정 거부(이메일·Google·세션 있는 가입 모두, 그 세션은 한 번도 저장·활성·표시되지 않음), 다른 계정 거부가 늦거나 취소돼도 재인증 대기 유지와 서버 종료, 오프라인 시작, 로그아웃(온라인·오프라인), Google 토큰·nonce 전달, 취소 시 요청 없음 |
| `SignInMethodsTest` (shared) | 같음 | 로그인 방식 판별(두 곳이 다르거나 비면 `Unknown`), 주소·클라이언트 ID 유무마다 보일 확인 방법, 재시작·오프라인·만료 뒤 유지, 이전 버전이 저장한 세션과 표식은 새 세션을 받을 때까지 `Unknown` |
| `ProofTextTest` (shared) | 같음 | 본인 확인 페이지의 문구, 실패마다 다른 안내, 탈퇴 요청 페이지는 `https://` 주소일 때만 열림 |
| `AccountTextTest` (shared) | 같음 | 입력 검사, 실패 문구의 "기록은 그대로" 안내, 설정이 비면 기능·Google 버튼 꺼짐, Google 클라이언트 ID와 이메일 가입 설정의 네 조합에서 가입할 수 있는지와 입구 문구, 키를 출력하지 않음 |
| `KeystoreSecretStoreTest` (shared, 기기) | `./gradlew :shared:api34AndroidDeviceTest` | 새 인스턴스에서 읽힘, 파일에 평문 없음, 삭제, 파일 바꿔 끼우기·손상·키 분실 → 없음 |
| `GoogleCredentialsTest` (app, 기기) | `./gradlew :androidApp:api34DebugAndroidTest` | 가짜 Credential Manager로: 요청에 버튼 흐름 옵션 하나(웹 클라이언트 ID, 해시 nonce), 두 자격 증명 타입에서 토큰 추출, 취소·계정 없음·기타 실패 구별, 상태 지우기 |
| `AccountScreenTest` (app, 기기) | 같음 | 설정 없으면 입구 없음. 기본 빌드(클라이언트 ID 없음, 이메일 가입 꺼짐)에는 어느 화면에도 가입이 없고 기존 계정 로그인과 "나중에 로그인"은 된다. 클라이언트 ID가 있으면 Google이 하단 주 버튼이고 이메일 폼은 로그인만 한다. Google 취소·계정 없음·실패·서버 연결 실패가 각각 안내되고 식물과 로그아웃 상태가 그대로다. 이메일 가입을 켜면 로그인·가입 실패 후 식물·입력 유지와 재시작 뒤 로그아웃 상태, 입력 오류는 값이 맞아질 때까지 남음 |
| `AccountProofTest` (app, 기기) | 같음 | 다시 로그인과 탈퇴 두 화면에서: 방식·주소·클라이언트 ID의 열 가지 경우마다 보이는 버튼과 문구, 오프라인 시작·만료·이전 버전 세션, Google 취소·계정 없음·실패·다른 계정의 안내, Google 버튼의 이름과 역할, 방식 바꾸기, 360dp에 글자 1.5배와 2배에서 키보드가 열려도 모든 버튼에 닿음. 탈퇴 상태는 [withdrawal.md](withdrawal.md) |
| `AccountSwitchTest#aGoogleAccountJoinsSignsInAgainAndWithdrawsWithGoogle` (app, 기기) | 같음 | 가짜 Credential Manager와 모의 서버로: 시작 페이지의 Google 버튼으로 로그인(서버가 provider `google`, ID 토큰, 원래 nonce를 받음), 세션이 끊긴 뒤 Google로 다시 로그인, Google 계정 확인으로 탈퇴 |
| `SmallScreenTest#theStartPageShowsEveryWayInWhole` (app, 기기) | 같음 | 360dp, 글자 1.5배에서 시작 페이지의 세 버튼이 잘리지 않음 |
| `AuthLocalSupabaseTest` (app, 기기) | `scripts/auth_e2e_local.sh` | 아래 |

`AuthLocalSupabaseTest`는 실제 앱 화면으로 로컬 Supabase에 붙는다. 서버 설정 없이 빌드하면 건너뛴다(위 Gradle 명령에서는 건너뜀으로 보고된다). 화면에서 이메일로 가입하므로 이메일 가입을 켠 빌드가 필요하고, 스크립트가 켠다.

1. 식물 하나를 기록하고 가입한다. 확인 전 로그인은 거부된다.
2. Mailpit에서 확인 메일의 링크를 연다.
3. 로그인한다. 세션 파일에 갱신 토큰 평문이 없고, 서버가 그 세션으로 `read_own_rows`를 받는다.
4. 액티비티·DB·계정 클라이언트를 닫고 다시 연다. 같은 계정으로 복원되고 서버가 세션을 받는다.
5. 로그아웃한다. 저장소가 비고, 서버가 옛 갱신 토큰을 거부한다(400). 다시 열어도 로그아웃 상태이고 식물은 그 계정 구획에 숨는다. 같은 계정으로 다시 로그인하면 식물이 다시 보인다.
6. 다른 테스트: 다른 기기에서 전체 로그아웃(`scope=global`)한 뒤 액세스 토큰 만료를 흉내 내고 다시 연다. 재인증 안내가 나오고 식물이 남는다. 같은 비밀번호로 다시 로그인하면 안내가 사라진다.
7. 다른 테스트: 실제 두 계정 A·B로 번갈아 로그인한다. 각자 자기 식물만 보이고, 재시작 뒤에도 같다.

```sh
scripts/auth_e2e_local.sh   # 스택이 꺼져 있으면 띄운다. 마지막 줄 ALL PASS. 건너뛰거나 실패하면 exit 1
```

스크립트는 스택을 `supabase db reset`으로 초기화하고 `supabase status`에서 주소·anon 키·Mailpit 주소를 읽어 환경 변수로만 빌드에 넘기고, 에뮬레이터용으로 `127.0.0.1`을 `10.0.2.2`로 바꾼다. 같은 방법으로 이메일 가입을 켠다(`LEAFDAM_EMAIL_SIGN_UP=true`). 다른 디렉터리에서 띄운 스택은 `SUPABASE_WORKDIR`로 가리킨다. 시험 계정은 남지만 다음 실행의 초기화로 지워진다([e2e-local.md](e2e-local.md)).
