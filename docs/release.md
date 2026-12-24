# 브랜치와 릴리스

## 브랜치

| 브랜치 | 역할 | 머지 방법 |
|--------|------|-----------|
| `dev` | 기본 브랜치. 기능·문서 PR은 모두 `dev`로 보낸다. | Squash 또는 merge commit |
| `main` | 출시된 코드. `sign-off/*` PR로만 바뀐다. | Merge commit만 허용 |
| `sign-off/vX.Y.Z-rc.N` | RC workflow가 만드는 출시 검수용 브랜치 | — |

두 브랜치 모두 저장소 ruleset으로 보호한다. 직접 push, 강제 push, 삭제가 막혀 있고, PR의 Android CI 세 job(Android build, Shared unit tests, Android lint)이 통과해야 머지할 수 있다. 리뷰 승인은 요구하지 않는다.

## 출시 흐름

1. **버전 정하기:** 출시할 버전이 정해지면 `dev`에서 `androidApp/build.gradle.kts`의 `versionName`을 올리는 PR을 머지한다. 같은 버전이 이미 출시됐다면 생략해도 된다. 그 경우 스크립트가 patch를 자동으로 올린다.
2. **RC 태그:** `dev` 최신 커밋에서 실행한다.
   ```sh
   git switch dev && git pull --ff-only
   ./scripts/release_rc.sh --dry-run   # 만들 태그 확인
   ./scripts/release_rc.sh             # vX.Y.Z-rc.N 태그 생성·push
   ```
   - HEAD가 `origin/dev`와 다르면 거부한다.
   - `vX.Y.Z`가 이미 있으면 patch를 올린다.
   - RC 번호는 기존 `vX.Y.Z-rc.N` 다음 번호를 쓴다.
3. **`release-rc.yml` 자동 실행:**
   - 공유 단위 테스트, lint, 서명 없는 release APK 빌드를 실행한다.
   - GitHub pre-release `vX.Y.Z-rc.N`에 APK를 첨부한다.
   - `sign-off/vX.Y.Z-rc.N` 브랜치를 만든다. 이 브랜치에는 versionName/versionCode가 맞춰진다.
   - `main`으로 가는 sign-off PR을 연다.
4. **검수:** pre-release의 APK로 확인한다. 문제가 있으면 `dev`에서 고치고 2번부터 다시 한다(`rc.N+1`). 이전 sign-off PR은 닫는다.
5. **sign-off PR 머지:** **Create a merge commit**으로 머지한다. 그러면 `release-promote.yml`이 실행된다.
   - 머지 커밋에 `vX.Y.Z` 태그를 붙인다.
   - GitHub Release를 만들고 RC의 APK를 첨부한다.
   - `main` → `dev` 백머지 PR을 연다.
6. **백머지 PR 머지:** **Create a merge commit**으로 머지해 버전 변경을 `dev`에 반영한다.

promote workflow가 실패하면 `./scripts/release_promote.sh vX.Y.Z-rc.N`으로 태그만 수동으로 붙일 수 있다(`./scripts/release_rc.sh --promote vX.Y.Z-rc.N`과 같다). 이때 GitHub Release와 백머지 PR은 직접 만든다.

## 버전 규칙

- 태그: 정식은 `vX.Y.Z`, 후보는 `vX.Y.Z-rc.N`이다.
- `versionCode = X*10000 + Y*100 + Z`이다(0.0.1 → 1, 1.2.3 → 10203). minor와 patch는 100 미만이어야 한다. `scripts/set_version.sh X.Y.Z`가 두 값을 함께 바꾼다.
- RC와 GitHub Release의 APK는 서명하지 않는다. Play에는 이 APK 대신 [서명한 AAB](#play-제출용-aab)를 올린다.

## Play 제출용 AAB

Play에 올릴 AAB는 `release` 빌드를 업로드 키로 서명해 로컬에서 만든다. 키는 빌드할 때 환경 변수로만 넘긴다. 저장소에는 아무 값도 없다.

| 환경 변수 | 값 |
|-----------|----|
| `LEAFDAM_UPLOAD_STORE_FILE` | 키스토어 파일(PKCS12 또는 JKS)의 절대 경로 |
| `LEAFDAM_UPLOAD_STORE_PASSWORD` | 키스토어 비밀번호 |
| `LEAFDAM_UPLOAD_KEY_ALIAS` | 키 별칭 |
| `LEAFDAM_UPLOAD_KEY_PASSWORD` | 키 비밀번호. PKCS12는 키스토어 비밀번호와 같고, 그래도 넘긴다 |

- 키스토어는 저장소 밖에 둔다.
- 서버 설정과 달리 Gradle 속성과 `local.properties`는 읽지 않는다. 저장소의 `gradle.properties`는 git이 추적하는 파일이라, 거기에 적은 비밀번호가 커밋될 수 있다.

### 만들기

1. 버전이 맞춰진 커밋을 체크아웃한다. `sign-off/vX.Y.Z-rc.N` 브랜치나 `vX.Y.Z` 태그다. Play는 이미 올린 `versionCode`를 다시 받지 않는다([Version your app](https://developer.android.com/studio/publish/versioning)). 같은 버전의 `rc.N+1`은 `versionCode`가 같으므로, 한 번 올린 뒤에는 버전을 올린다.
2. 서버 설정(`LEAFDAM_SUPABASE_URL` 등)을 [auth-client.md](auth-client.md)대로 넘긴다. 비어 있어도 빌드는 되지만 계정 기능이 꺼진 앱이 나온다.
3. 키를 넘기고 빌드한다.
   ```sh
   export LEAFDAM_UPLOAD_STORE_FILE=<키스토어의 절대 경로>
   export LEAFDAM_UPLOAD_KEY_ALIAS=<별칭>
   read -rs LEAFDAM_UPLOAD_STORE_PASSWORD && export LEAFDAM_UPLOAD_STORE_PASSWORD
   read -rs LEAFDAM_UPLOAD_KEY_PASSWORD && export LEAFDAM_UPLOAD_KEY_PASSWORD
   ./gradlew :androidApp:verifyReleaseBundle
   ```
4. 출력된 버전이 올리려는 버전인지, `Upload certificate SHA-256`이 Play Console에 등록한 업로드 키 인증서와 같은지 본다. 결과는 `androidApp/build/outputs/bundle/release/androidApp-release.aab`다.

`verifyReleaseBundle`은 AAB를 만들어 서명한 뒤 그 파일을 다시 읽는다. 모든 파일이 업로드 키로 서명됐는지, 패키지 이름과 `versionName`, `versionCode`가 `release` 빌드의 값과 같은지 확인하고, 하나라도 다르면 실패한다. `bundleRelease`는 같은 AAB를 만들지만 이 확인을 하지 않는다.

### 키가 없거나 틀릴 때

두 태스크는 앱 모듈을 컴파일하기 전에 `checkUploadKey`로 키를 열어 본다. 값이 빠졌거나 키가 열리지 않으면 종료 코드 1로 끝나고 새 AAB를 만들지 않는다. 디버그 키나 무서명으로 대신하지 않는다. 오류에는 고칠 환경 변수의 이름만 나오고 값은 나오지 않는다. 전에 만든 AAB는 같은 자리에 남아 있으므로, 실패한 뒤에 그 파일을 올리지 않는다.

APK에는 키가 필요 없다. `assembleDebug`([설치용 APK](supabase-hosted.md#설치용-apk))와 `assembleRelease`(서명 없는 RC APK)는 키 없이 빌드된다. 네 값을 모두 넘기면 `assembleRelease`도 `checkUploadKey`를 거쳐 업로드 키로 서명한 APK를 만든다.

### 테스트

`python3 scripts/play_bundle_test.py`. 일회용 키를 임시 디렉터리에 만들어 위의 성공과 실패를 실제 빌드로 확인하고, 빌드 로그에 환경 변수로 넘긴 값이 없는지 본다. JDK 17 이상과 Android SDK가 필요하다. `androidApp-release.aab`는 일회용 키로 다시 만들고 끝날 때 지우므로, 올릴 AAB가 그 자리에 있으면 먼저 옮긴다. 마지막 줄이 `ALL PASS`이고, 실패가 있으면 exit 1이다. CI에서는 실행하지 않는다.

## `GH_PAT` secret

workflow가 기본 `GITHUB_TOKEN`으로 PR을 열면, GitHub는 그 PR에서 다른 workflow를 실행하지 않는다. 그러면 sign-off PR과 백머지 PR에서 Android CI가 돌지 않아 필수 검사가 끝나지 않는다. 그래서 PR 생성에는 `GH_PAT` secret을 쓴다.

**발급:** GitHub → Settings → Developer settings → Personal access tokens → **Fine-grained tokens** → Generate new token
- Repository access: **Only select repositories** → `leafdam`
- Repository permissions: **Contents: Read and write**, **Pull requests: Read and write**
- 만료 기간은 짧게 잡고, 만료 전에 갱신한다.

**등록:** 저장소 Settings → Secrets and variables → Actions → New repository secret. 이름은 `GH_PAT`이다. CLI로는 `gh secret set GH_PAT`(값은 프롬프트에 붙여넣기)로 등록한다.

`GH_PAT`이 없어도 workflow는 기본 토큰으로 PR을 열고 경고를 남긴다. 이때는 PR을 닫았다가 다시 열면 CI가 돈다. 단, 기본 토큰으로 PR을 열려면 Settings → Actions → General → "Allow GitHub Actions to create and approve pull requests"가 켜져 있어야 한다.
