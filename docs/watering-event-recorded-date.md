# 물주기 이력의 기록 날짜 (WD-2) 저장과 레거시 표시

> 사용자 확정 WD-2(원요청 1583322472311160885, 답변 1583323905698046005): 완료·미루기·건너뛰기 이력의 표시 날짜는 이벤트를 기록한 순간 기기의 현지 날짜로 고정한다. 이후 기기 시간대가 바뀌어도 그 날짜는 바뀌지 않는다. 판정 규칙과 사례(TZ-03, DS-01, DS-02)는 `docs/watering-date-timezone-rules.md`(브랜치 `docs/t_85c2c49e-watering-date-timezone`, 커밋 `a101c03`)를 따른다.

## 1. 저장 (스키마 V5)

`watering_events`에 두 열을 추가한다. 기존 열은 그대로다.

| 열 | 형식 | 뜻 |
|----|------|----|
| `recorded_epoch_day` | INTEGER, NULL 허용 | 기록한 순간 기기 시간대 기준 달력 날짜(1970-01-01부터의 일수). 행동일과 같다. |
| `recorded_zone_id` | TEXT, NULL 허용 | 기록한 순간 기기 시간대 ID(예: `Asia/Seoul`). 동기화 명세 D-1 제안 "발생 시각과 기록한 기기의 시간대"에 대응한다. |

- 새 이벤트는 기록 순간 `recordedDateAt(지금, TimeZone.currentSystemDefault())`로 두 값을 만든다. 저장소(`WateringRepository.record`)는 둘 중 하나라도 없거나, 날짜가 `occurred_at_epoch_ms`를 그 시간대로 바꾼 날짜와 다르거나, 시간대 ID를 해석할 수 없으면 저장을 거부한다.
- 두 값은 한 번 쓰면 다시 계산하지 않는다. 시간대 변경, 일광 절약 시간 전환, 앱 재시작은 이 값을 바꾸지 않는다(WR-4, WR-5).
- 이력의 순서는 계속 `occurred_at_epoch_ms`, `id` 순이다(F-3, WR-5).
- UTC 오프셋은 저장하지 않는다. 날짜는 이미 고정되어 있고, 같은 순간의 오프셋은 시간대 ID와 `occurred_at_epoch_ms`로 구할 수 있다. 동기화 계약이 오프셋을 별도로 요구하면 그때 V6에서 추가한다.

## 2. 마이그레이션 V4 → V5

- `ALTER TABLE ... ADD COLUMN` 두 번. 기존 행의 `id`, `plant_id`, `occurred_at_epoch_ms`, `kind`는 바이트 단위로 그대로이고 행 수도 같다(M-1).
- 기존 행의 두 새 열은 NULL로 둔다. V4까지는 발생 순간(UTC)만 저장했으므로 기록 당시 시간대를 알 수 없다. 현재 기기 시간대, 서울, UTC 등 어느 값으로도 채우지 않는다. 채우면 추측한 값이 사용자 기록처럼 보이게 된다(M-1 "앱이 추측해 채운 값").
- V1~V3 파일도 순서대로 V5까지 올라가며 같은 규칙을 따른다.
- 마이그레이션이 빠진 빌드는 파괴적 초기화 없이 실패하고 V4 레코드를 건드리지 않는다(M-4, MF-04).

## 3. 레거시 이력의 허용 표시

읽기 경계는 `WateringEvent.recordedDate`다.

- `RecordedDate.Fixed(epochDay, zoneId)`: V5 이후 기록. 표시 날짜는 `epochDay` 그대로다.
- `RecordedDate.Legacy`: V5 이전 기록. 기록 날짜가 확정되지 않았다.

화면은 `WateringEvent.historyDay(현재 기기 시간대)`가 돌려주는 `HistoryDay(epochDay, isFixed)`를 쓴다.

| 경우 | `epochDay` | `isFixed` | 화면에서 허용하는 표시 |
|------|-----------|-----------|------------------------|
| Fixed | 저장된 기록 날짜 | true | 그 날짜를 기록 날짜로 표시. |
| Legacy | `occurred_at_epoch_ms`를 **현재** 기기 시간대로 바꾼 날짜 | false | 날짜와 함께 "날짜 미확정(이전 버전 기록)"처럼 확정 날짜가 아님을 함께 보여 준다. 시간대가 바뀌면 이 날짜도 바뀔 수 있다. |

금지:

- Legacy 이벤트의 날짜를 확정 표시(`isFixed = true`와 같은 모양)로 보여 주는 것.
- Legacy 이벤트에 시간대를 추정해 `recorded_*` 열을 나중에 채우는 것. 사용자가 이력을 고치는 기능은 이력 수정 명세에서 따로 정한다.
- Legacy 이벤트를 숨기거나 지우는 것. 건수와 순서는 그대로 보인다.

Legacy 날짜를 현재 시간대로 계산하는 이유: V5 이전 앱이 보여 줄 수 있던 날짜와 같아(MIG-02 "같은 표시 날짜") 업데이트 직후 이력이 달라 보이지 않는다. 대신 확정이 아님을 표시해 사실처럼 보이지 않게 한다.

## 4. 검증

| 확인 | 위치 |
|------|------|
| 서울→LA, LA→서울 이동 뒤 세 종류 모두 기록 날짜 고정 | `RecordedDateTest`(host), `WateringRepositoryTest`(기기, 시스템 시간대 변경 + 재시작) |
| 일광 절약 시간 시작·종료 경계 | `RecordedDateTest.springForward…`, `fallBack…`, `WateringRepositoryTest.fallBackNight…` |
| V4→V5 무손실(행 수, `occurred_at_epoch_ms`, `kind`, 일정, 식물) 및 Legacy 표시 | `LeafdamMigrationTest.v4HistoryOfEveryKind…` |
| V1~V3→V5 | `LeafdamMigrationTest` 기존 사례(사용자 버전 5) |
| 마이그레이션 누락 시 V4 무변경 실패 | `LeafdamMigrationTest.missingV4ToV5Migration…` |
| 반쪽 기록 날짜 행은 조용히 넘어가지 않고 실패, 행 보존 | `LeafdamMigrationTest.rowWithHalfARecordedDate…` |
| 새 설치(빈 DB)에서 기록·재시작 | `WateringRepositoryTest` 전체 |

실행: `./gradlew :shared:testAndroidHostTest`(JVM), `./gradlew :shared:api34AndroidDeviceTest`(Gradle 관리 에뮬레이터).
