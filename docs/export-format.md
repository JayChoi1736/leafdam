# 계정 기록 내보내기

로그인한 계정의 기록과 사진을 ZIP 파일 하나로 저장한다. 저장 위치는 사용자가 시스템 파일 선택기(`다른 이름으로 저장`)에서 고른다. 앱은 그 파일 하나에만 쓰고, 아무것도 서버에 올리거나 다른 앱에 공유하지 않는다. 이 파일은 재설치 뒤 복원(후속 카드)이 읽는다.

## 담는 것과 빼는 것

| 담는다 | 빼는다 |
| --- | --- |
| 그 계정 식물(`plants.user_id`가 그 계정)과 그 아래 물주기·비료·분갈이 일정, 물주기 기록(취소한 기록 포함), 비료·분갈이 완료 기록(취소한 기록 포함), 성장 기록, 사진 메타데이터 | 다른 계정의 기록, 손님 기록(`user_id`가 없는 식물), 원래 사용자 id |
| 이 기기에 있는 사진 파일 | 사진을 고른 선택기 URI(`source_uri`), 서버 버전과 보내지 않은 변경 큐 상태, 세션·토큰 |

화면에 보이는 계정과 상관없이 내보내는 계정을 직접 지정해 읽는다. 읽기 전에 그 계정 기록 중 큐에 한 번도 들어가지 않은 것을 큐에 넣어(로그인 때와 같은 동작이고 다시 해도 바뀌는 것이 없다) 모든 행이 서버 `id`를 갖게 한다. 그 밖에는 기기 기록을 바꾸지 않는다.

## ZIP 구성 (format_version 1)

항목 순서는 아래와 같다. `manifest.json`이 마지막이라 중간에 끊긴 파일에는 매니페스트가 없다.

| 순서 | 경로 | 내용 |
| --- | --- | --- |
| 1 | `data.json` | 기록. 들여쓴 UTF-8 JSON |
| 2 | `photos/<사진 id><확장자>` (0개 이상) | 사진 파일 원본 바이트 |
| 3 | `manifest.json` | 형식·버전·계정 해시·만든 시각·파일 해시. 들여쓴 UTF-8 JSON |

확장자는 사진 MIME 형식으로 정한다: `image/jpeg` `.jpg`, `image/png` `.png`, `image/webp` `.webp`, `image/heic` `.heic`, `image/heif` `.heif`, `image/gif` `.gif`. 그 밖의 형식이나 형식을 모르면 확장자를 붙이지 않는다.

모든 항목의 시각을 만든 시각으로 맞추므로 같은 기록·같은 사진·같은 시각이면 같은 바이트가 나온다. 제안하는 파일 이름은 `leafdam-export-2027-01-12.zip`(오늘 날짜)이다.

## manifest.json

| 키 | 값 |
| --- | --- |
| `format` | 항상 `"leafdam-export"` |
| `format_version` | 정수. 지금은 `1` |
| `account_hash` | `"leafdam-account:"` 뒤에 사용자 id를 붙인 UTF-8 바이트의 SHA-256, 소문자 16진수 64자. 원래 id는 파일 어디에도 없다 |
| `created_at` | 만든 시각, UTC ISO 8601(예: `"2027-01-11T23:00:00Z"`) |
| `files` | 매니페스트를 뺀 모든 항목을 ZIP 순서대로: `path`, `sha256`(그 항목 바이트의 SHA-256, 소문자 16진수), `byte_size`(바이트 수) |

## data.json

객체 하나에 서버 표마다 배열 하나가 있다. 열 이름과 값 형식은 서버와 같고 뜻은 [sync-push.md](sync-push.md)에 있다. `user_id`는 어느 행에도 없다.

| 배열 | 열 |
| --- | --- |
| `plants` | `id`, `name`, `location` |
| `watering_schedules` | `id`, `plant_id`, `interval_days`, `next_due_on` |
| `fertilizing_schedules`, `repotting_schedules` | 물주기 일정과 같다 |
| `care_events` | `id`, `plant_id`, `kind`, `occurred_at`, `recorded_on`, `recorded_zone_id`, `closed_due_on`, `due_after_on`, `canceled_at`, `corrected_at` |
| `care_completions` | `id`, `plant_id`, `care_type`, `occurred_at`, `recorded_on`, `recorded_zone_id`, `closed_due_on`, `due_after_on`, `canceled_at` |
| `growth_records` | `id`, `plant_id`, `record_date`, `memo`, `client_created_at`, `client_updated_at` |
| `growth_photos` | `id`, `record_id`, `mime_type`, `byte_size`, `client_added_at`, `file` |

- `id`, `plant_id`, `record_id`는 기기가 만든 서버 `id`(UUID, `sync_rows.server_id`)다. 기기 안의 번호가 아니므로 다른 기기나 재설치 뒤에도 같은 행을 가리킨다. 일정의 `id`는 서버에서처럼 그 식물의 `id`다.
- 날짜는 `"2027-01-12"`, 시각은 `"2027-01-11T23:00:00Z"` 꼴이다. 값이 없으면 `null`이다.
- 순서: 식물은 기기 번호순, 나머지는 식물 번호, 시각(`occurred_at`, 기록은 만든 시각, 사진은 추가 시각), 기기 키 순이다.

## 사진

- 사진 파일이 이 기기에 있으면 `photos/<사진 id><확장자>`로 넣고 `file`에 그 경로를 쓴다.
- 이 기기에 파일이 없으면(다른 기기에서 찍고 아직 내려받지 않은 사진 등) 메타데이터만 넣고 `file`은 `null`이다. 화면은 빠진 사진 수를 알린다.
- 내보내는 도중 파일이 사라지면 내보내기는 실패로 끝나고, 앱은 쓰다 만 파일을 지우려고 한다.

## 읽는 쪽이 확인할 것

1. `manifest.json`이 있고 `format`이 `"leafdam-export"`, `format_version`이 `1`이다.
2. `account_hash`가 로그인한 계정으로 계산한 값과 같다. 다르면 다른 계정의 파일이다.
3. `files`의 항목마다 ZIP에 같은 경로가 있고 SHA-256과 바이트 수가 맞는다.
4. ZIP에 `files`와 `manifest.json` 밖의 항목이 없다.

하나라도 어긋나면 손상되었거나 다른 계정의 파일로 보고 읽지 않는다.

## 버전 규칙

버전 1을 읽는 쪽이 잘못 읽을 변경(키 이름이나 뜻, 값 형식, 경로 규칙, 해시 계산 바꾸기, 필수 키 더하기)은 `format_version`을 올린다. 없어도 되는 키를 더하는 것은 올리지 않으며, 읽는 쪽은 모르는 키를 무시한다.

## 화면

- 계정 화면에서 로그인한 계정에만 `기록 내보내기` 버튼이 `로그아웃`과 `계정 탈퇴` 사이에 있다. 그 아래에 무엇을 담는지와 고른 위치에만 저장하고 어디로도 보내지 않는다는 안내가 있다. 로그아웃, 다시 로그인, 계정 삭제됨 상태와 탈퇴·로그아웃 확인 중에는 버튼이 없다.
- 버튼을 누르면 시스템 파일 선택기(`다른 이름으로 저장`, `application/zip`)가 오늘 날짜의 제안 이름으로 열린다. 위치를 고르면 그때 로그인한 계정의 기록을 쓴다. 쓰는 동안 로그아웃·내보내기·탈퇴 버튼은 눌리지 않는다. 쓰기 시작한 뒤에는 화면을 나가도 파일을 끝까지 쓴다.
- 선택기에서 취소하면 아무 파일도 쓰지 않고 아무 말도 하지 않는다.
- 결과 문구는 셋이다.
  - 저장: `기록을 내보냈어요. 식물 N개, 사진 N장.`
  - 이 기기에 파일이 없는 사진이 있을 때: 위 문구 뒤에 `이 기기에 파일이 없는 사진 N장은 빠졌어요.`
  - 실패: `내보내지 못했어요. 기록은 그대로예요. 다시 시도해 주세요.` 쓰다 만 파일은 저장 위치가 허락하면 지운다. 기기 기록은 바뀌지 않는다.

## 테스트

| 테스트 | 실행 | 확인하는 것 |
| --- | --- | --- |
| `AccountExportRulesTest` (shared, 호스트) | `./gradlew :shared:testAndroidHostTest` | 매니페스트 JSON, 형식별 사진 경로(모르는 형식·없음 포함), 제안 파일 이름 |
| `AccountExportTest` (shared, 기기) | `./gradlew :shared:api34AndroidDeviceTest` | 실제 Room 파일에 손님 식물, 계정 A, 계정 B. A의 ZIP 항목 순서와 `data.json` 전체 값(취소한 기록, 파일 없는 사진 `file: null` 포함), B·손님 기록과 원래 사용자 id가 어느 항목에도 없음. 매니페스트 해시·크기·계정 해시가 직접 계산한 값과 같음. 두 번 내보내면 같은 바이트이고 기록과 보내지 않은 변경 수가 그대로임. 쓸 수 없는 대상은 실패로 끝남. 식물 없는 계정은 빈 배열 여덟 개 |
| `AccountTextTest` (shared, 호스트) | `./gradlew :shared:testAndroidHostTest` | 저장(빠진 사진 있음·없음, 0개)과 실패 문구 |
| `AccountExportScreenTest` (앱, 기기) | `./gradlew :androidApp:api34DebugAndroidTest` | 실제 화면과 Room 파일, 가짜 계정 서버, 가짜 저장 선택기. 로그인 전에는 버튼이 없음. 계정 A·B가 기록과 사진을 가진 기기에서 A로 내보내면 선택기 요청이 `application/zip`과 `leafdam-export-2027-01-12.zip` 한 번이고, 실제 다운로드 파일에 A의 식물과 사진 바이트만 있고 B의 것과 원래 사용자 id는 없음. 매니페스트 해시·크기·계정 해시·버전이 직접 계산한 값과 같음. 취소하면 문구 없이 버튼이 다시 눌림. 쓸 수 없는 대상은 실패 문구이고 식물은 그대로. 선택기를 대신하지 않는 한 건: 실제 시스템 선택기(DocumentsUI)에서 `저장`을 누르면 `Download/leafdam-export-2027-01-12.zip`이 생기고 해시가 맞음 |
