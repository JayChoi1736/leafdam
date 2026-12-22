# 화면 디자인

앱 화면의 색, 글꼴, 모양, 간격과 공용 컴포넌트 규칙이다. 값은 `shared/src/commonMain/kotlin/app/leafdam/Theme.kt` 한 파일에만 있고, 컴포넌트는 `Components.kt`에 있다. 화면 파일은 색이나 `dp`, `sp` 값을 직접 쓰지 않는다.

## 테마

`LeafdamTheme`이 `App`의 가장 바깥에서 `MaterialTheme`으로 토큰을 전달한다. 테마는 라이트 하나다. 시스템 다크 모드에서도 같은 색을 쓰고, 시스템 동적 색은 쓰지 않는다. 상태 표시줄과 내비게이션 바는 다크 모드에서도 `surface` 바탕에 어두운 아이콘으로 고정한다(`MainActivity`의 `SystemBarStyle.light`). 첫 화면을 그리기 전에는 창 테마 `Theme.Leafdam`이 같은 일을 한다.

Material 3 컴포넌트는 쓰지 않는다. 화면은 `BasicText`, `BasicTextField` 위에 만든 아래 컴포넌트만 쓴다.

## 색

| 토큰 | 값 | `MaterialTheme.colorScheme` | 쓰는 곳 |
|---|---|---|---|
| primary | `#245744` | `primary` | 채운 버튼, 액션 글자, 포커스와 선택 테두리 |
| primary-container | `#DCE9D8` | `primaryContainer` | 눌림, 선택, 충돌 화면에서 고를 두 값의 바탕 |
| on-primary | `#FFFFFF` | `onPrimary` | 채운 버튼 위 글자 |
| surface | `#FBFAF6` | `surface`, `background` | 화면과 입력 바탕 |
| surface-low | `#EFEEE9` | `surfaceContainerLow` | 비활성 버튼 바탕 |
| on-surface | `#202420` | `onSurface` | 제목과 본문 |
| on-surface-variant | `#50584F` | `onSurfaceVariant` | 보조 문장, 비활성 글자 |
| outline | `#70786F` | `outline` | 입력과 테두리 버튼의 경계, 목록 행의 꺾쇠 |
| outline-variant | `#D4D7CF` | `outlineVariant` | 구분선 |
| error | `#9A2637` | `error` | 입력 오류, 실패한 처리, 삭제 확정 |
| on-error | `#FFFFFF` | `onError` | 쓰는 화면 없음 |

`colorScheme`의 나머지 칸은 위 토큰 가운데 하나를 가리킨다. Material 기본색은 어디에도 그려지지 않는다.

연체, 충돌, 전송 대기는 붉은색이 아니라 문구로 구분한다. 구분선은 읽는 순서를 돕는 용도이고, 정보나 버튼의 유일한 표시로 쓰지 않는다.

## 글꼴

Noto Sans KR 400과 700을 앱에 넣었다(`shared/src/commonMain/composeResources/font/`). notofonts/noto-cjk가 배포하는 한국어판 OTF(`Sans/SubsetOTF/KR`)이고, 한글 음절 11,172자와 자모를 모두 담고 있어 사용자가 입력한 한글을 모두 그린다. 라이선스는 SIL OFL 1.1이고 전문은 `composeResources/files/NotoSansKR-OFL.txt`로 APK에 함께 들어간다.

| 스타일 | 크기/줄 높이 | 굵기 | `MaterialTheme.typography` | 쓰는 곳 |
|---|---|---|---|---|
| 제목 | 28/36sp, 자간 -0.4sp | 700 | `headlineMedium` | 화면 제목 |
| 섹션 | 18/26sp | 700 | `titleMedium` | 섹션 제목 |
| 본문 | 16/24sp | 400 | `bodyLarge` | 본문, 입력값. 이름과 값은 700 |
| 보조 | 14/21sp | 400 | `bodyMedium` | 보조 문장, 상태, 오류 문구 |
| 라벨 | 15/22sp | 700 | `labelLarge` | 버튼 글자, 입력 라벨 |

숫자는 폭이 같은 글리프를 요청한다(`tnum`). 한글은 단어 단위로 줄을 바꾼다. Android는 한글을 음절마다 끊으므로, 그릴 때만 한글 음절이 공백이 아닌 글자와 맞닿은 곳마다 단어 결합 문자(U+2060)를 넣는다(`ui/WordBreak.kt`). 접근성 서비스와 테스트가 읽는 글자는 원문 그대로다. 한 줄보다 긴 단어는 줄 끝에서 끊긴다.

글자는 `AppText(text, modifier, role)`로 그린다. `role`은 `Body`, `Strong`, `Supporting`, `Error` 넷이다.

## 모양과 간격

| 모양 | 값 | 쓰는 곳 |
|---|---|---|
| small | 4dp | 누름 영역 안의 작은 상태 요소 |
| medium | 8dp | 버튼, 입력, 비교 값 |
| large | 12dp | 사진 |

목록 행에는 모서리가 없다. 그림자는 쓰지 않는다.

| `Spacing` | 값 |
|---|---|
| xs | 4dp |
| sm | 8dp |
| md | 12dp |
| lg | 16dp |
| gutter | 20dp |
| section | 24dp |
| xl | 32dp |

`Dimens`에는 터치 영역 48dp, 아이콘 24dp, 선 1dp, 강조 선 2dp, 사진 160dp가 있다.

## 화면 배치

- `ScreenColumn`: 좌우 20dp, 위 16dp, 아래 24dp, 요소 사이 8dp. 이웃한 두 요소 가운데 하나가 더 넓은 간격을 정하면 넓은 쪽을 쓴다. 세로로 스크롤한다. 시스템 인셋은 `App`이 따로 적용한다.
- `Title`: 제목 아래 12dp.
- `Section`: 앞 요소의 아래 끝에서 24dp 내려온 곳에 1dp 구분선을 긋고, 선에서 12dp 아래에 제목을 둔다. 앞 요소가 화면 제목이어도 24dp다. 제목과 내용 사이는 8dp다. `detail`을 주면 제목 아래에 보조 문장으로 붙는다. 홈의 날짜가 그렇다.
- 누를 수 있는 것은 모두 48dp 이상이다. 높이는 최솟값만 주고, 글자가 여러 줄이면 늘어난다.
- `ActionRow`: 같은 종류의 버튼을 같은 폭으로 나란히 둔다. 내용 폭이 320dp보다 좁거나 글꼴 배율이 1.5 이상이면 세로로 쌓는다.

## 컴포넌트

### ActionButton

`style`로 표현을 고른다.

| `ButtonStyle` | 모습 | 쓰는 곳 |
|---|---|---|
| `Filled` | primary 바탕, on-primary 글자, 가운데 정렬 | 지금 할 행동 하나 |
| `Outlined` | 1dp outline 테두리, primary 글자 | 무게가 같은 선택 |
| `Text` | 바탕과 테두리 없음, primary 글자, 왼쪽 정렬 | 보통의 보조 행동 |
| `Destructive` | 1dp error 테두리, error 글자 | 삭제를 열거나 확정 |

네 표현 모두 안쪽 여백이 좌우 12dp이고 누르는 영역은 48dp 이상이다. `Text`는 바탕이 없어서 글자가 본문 왼쪽 선보다 12dp 안쪽에서 시작한다.

한 화면에 `Filled`는 하나까지만 보인다. 후보가 여럿이면 화면 위쪽의 첫 번째만 채운다.

### BackButton

앞 화면으로 돌아가는 버튼이다(**목록으로**, **돌아가기**). 글자 왼쪽에 24dp 왼쪽 꺾쇠를 버튼 글자와 같은 색으로 그리고, 꺾쇠와 글자 사이는 4dp다. 꺾쇠는 접근성 트리에 없어서 화면 낭독기는 글자만 읽는다. 누르면 시스템 뒤로 가기와 같은 곳으로 간다. 폼의 **취소**는 입력을 버리는 선택이라 꺾쇠가 없다.

`ActionButton`의 채우는 버튼 규칙은 다음과 같다.

| 화면 | 채우는 버튼 |
|---|---|
| 홈 | 로그인 만료면 **다시 로그인**. 아니면 오늘 할 일의 첫 **완료**. 할 일이 없으면 **식물 추가** |
| 식물 상세 | **물주기 일정 설정/수정**. 인라인 확인이 열리면 그 확인의 버튼 |
| 폼 | **저장** |
| 기록 정정·취소 | 확인 단계의 **확인** |
| 관리 주기 제안 | 첫 제안의 **승인** |
| 충돌 해결 | 첫 삭제 충돌에서 기록을 남기는 선택. 값 충돌의 두 선택은 둘 다 `Outlined` |
| 계정 | 로그인 화면은 **로그인**, 로그인 상태는 **기록 내보내기**, 미전송 확인은 **동기화 후 로그아웃**, 탈퇴 확인은 **탈퇴하지 않기** |
| 행동이 하나뿐인 화면 | 그 버튼 |

상태는 다음과 같다.

| 상태 | 모습 |
|---|---|
| 눌림 | primary-container 바탕, primary 글자. 삭제 버튼은 surface-low 바탕, error 글자 |
| 키보드 포커스 | 2dp primary 테두리. 채운 버튼은 안쪽에 2dp on-primary 테두리 |
| 비활성, 처리 중 | surface-low 바탕, on-surface-variant 글자. 누를 수 없다. 처리 중에는 같은 버튼을 다시 누를 수 없게 비활성으로 둔다 |
| 선택됨(`selected`) | primary-container 바탕, 1dp primary 테두리. 흙 상태 선택에 쓴다 |

### LabeledField

라벨, 입력, 오류 문구를 4dp 간격으로 세로로 둔다. 입력은 안쪽 여백 12dp, 높이 48dp 이상이고 테두리 안 어디를 눌러도 포커스를 받는다. 테두리는 평소 1dp outline, 포커스 2dp primary, 오류 2dp error다. 오류 문구는 접근성 오류로도 연결한다. 한 줄 입력은 안에서 가로로 스크롤한다.

### ListRow

눌러서 다른 화면을 여는 목록 항목이다. 행 전체가 버튼이고 아래에 1dp 구분선, 오른쪽 끝에 꺾쇠가 있다. 위아래 여백 12dp, 문장 사이 4dp다. 꺾쇠는 접근성 트리에 없다.

### InlineConfirmation

삭제나 취소를 그 자리에서 묻는다. 묻는 대상에서 24dp 아래에 영향 문장, 실패 문구, 두 선택을 차례로 둔다. 삭제 확인은 **지우기**가 `Destructive`, **그만두기**가 `Filled`다. 되돌릴 수 없는 범위는 문장에 남긴다.

### StatusLine, SyncLine

기록 아래에 상태를 보조 문장으로 적는다. 전송 대기와 충돌은 보조 색, 전송 실패만 error 색이다.

### ComparedValue

충돌 화면에서 고를 두 값을 primary-container 바탕에 나란히 보여 준다.

### PhotoView

사진은 160dp 정사각형, 모서리 12dp다. 파일이 없으면 사진 자리에 문장만 둔다. 다른 기기에서 아직 받지 못한 사진은 보조 색, 열 수 없는 파일은 error 색이다.

### Brand

앱 이름을 글자로 그린다. 홈 제목과 로그인 화면 위에 쓴다. 로고가 정해지면 이 함수만 바꾼다. 런처 아이콘과 스플래시 그림은 없다.

## 문구

상태와 실제 동작만 짧게 적는다. 권유 문구와 느낌표를 쓰지 않는다. 기록이 이 기기에 남는다는 것, 미전송 기록, 삭제 범위와 되돌릴 수 없다는 점은 문장을 줄여도 빼지 않는다.
