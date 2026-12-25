# PR CI

모든 pull request에서 `.github/workflows/android-ci.yml`이 실행된다. 검사마다 별도 job이라 PR 검사 목록에서 각각의 성공·실패를 볼 수 있다.

`dev`에 push(머지)될 때도 같은 workflow가 실행된다. `gradle/actions/setup-gradle`은 기본 브랜치(`dev`) 실행에서만 Gradle 캐시를 저장하고, PR 실행은 그 캐시를 읽기만 한다. 그래서 `dev` 실행이 플러그인·의존성을 캐시에 남겨야 PR이 매번 전부 내려받지 않는다. PR에서는 새 push가 이전 실행을 취소하고, `dev` 실행은 캐시 저장까지 끝나도록 취소하지 않는다.

| Job | 명령 |
|-----|------|
| Android build | `./gradlew :androidApp:assembleDebug` |
| Shared unit tests | `./gradlew :shared:testAndroidHostTest` |
| Android lint | `./gradlew :androidApp:lintDebug` |

`dev`와 `main` ruleset은 이 세 job을 필수 검사로 요구한다. 그래서 job 이름을 바꾸면 ruleset도 같이 바꿔야 한다. 브랜치와 출시 workflow(`release-rc.yml`, `release-promote.yml`)는 [release.md](release.md)에 정리했다.

세 job 모두 `ubuntu-latest`, Temurin JDK 21, 러너에 설치된 Android SDK로 실행한다. 로컬에서는 JDK 17 이상과 Android SDK(`ANDROID_HOME` 또는 `local.properties`의 `sdk.dir`)가 필요하다.

앱의 최소 Android 버전은 API 26(Android 8.0)이다(`gradle/libs.versions.toml`의 `android-minSdk`). `java.time`이 기본으로 있어 core library desugaring을 쓰지 않는다.

## 참고

- `:shared:testAndroidHostTest`는 `shared/src/commonTest`를 JVM에서 실행한다. 에뮬레이터가 필요 없다.
- 프로젝트에 설정된 정적 검사는 Android Gradle Plugin에 포함된 Android lint 하나뿐이다. 별도 설정 없이 기본 규칙을 쓰며, Error 수준 이슈가 있으면 실패한다. ktlint, detekt는 설정돼 있지 않다. `shared` 모듈(KMP Android library 플러그인)에는 lint 보고 태스크가 없어 lint는 `androidApp` 소스만 검사한다.
- CI에서 실행하지 않는 것: 에뮬레이터 테스트(`:shared:api34AndroidDeviceTest`, `:androidApp:api34DebugAndroidTest`). Gradle이 에뮬레이터를 내려받아 띄우므로 로컬에서 실행한다. API 26~33은 `scripts/compat_matrix.py`로 로컬에서 확인한다([compatibility.md](compatibility.md)).
