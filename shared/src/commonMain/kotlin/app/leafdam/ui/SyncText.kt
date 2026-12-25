package app.leafdam.ui

import app.leafdam.Today
import app.leafdam.data.DeleteChoice
import app.leafdam.data.DeleteConflict
import app.leafdam.data.DeleteConflictKind
import app.leafdam.data.PhotoRefusal
import app.leafdam.data.PhotoSyncStatus
import app.leafdam.data.RecordValues
import app.leafdam.data.SameDayCompletions
import app.leafdam.data.SyncState
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * The line under a record that has not reached the server (docs/sync-push.md). Every state says the
 * record is kept on this device; nothing is lost while it waits (SYNC-02).
 */
fun syncLabel(state: SyncState): String = when (state) {
    SyncState.WAITING -> "동기화 대기 · 이 기기에 저장됨"
    SyncState.FAILED -> "동기화 실패 · 이 기기에 저장됨, 자동으로 다시 보내요"
    SyncState.CONFLICT -> "다른 기기에서 바뀐 기록은 보내지 않았어요."
    SyncState.REJECTED -> "동기화 실패 · 서버가 받지 않았어요. 이 기기에 저장됨"
}

/**
 * The line under a photo that has not reached the server (docs/photo-storage.md, P-4). It is
 * separate from its record's line: the record's text goes on its own way whatever the photo does
 * (P-1). A refused photo says why and is not tried again until the user asks.
 */
fun photoSyncLabel(status: PhotoSyncStatus): String = when (status.state) {
    SyncState.WAITING -> "업로드 대기 · 사진은 이 기기에 저장됨"
    SyncState.FAILED -> "업로드 실패 · 연결되면 자동으로 다시 올려요"
    SyncState.CONFLICT -> "업로드 충돌 · 다른 기기에서 바뀐 사진이라 올리지 않았어요"
    SyncState.REJECTED -> when (status.refusal) {
        PhotoRefusal.TOO_LARGE -> "업로드 실패 · 사진이 너무 커서 올릴 수 없어요(최대 20MB)"
        PhotoRefusal.NOT_AN_IMAGE -> "업로드 실패 · 올릴 수 없는 사진 형식이에요"
        PhotoRefusal.FILE_MISSING -> "업로드 실패 · 이 기기에서 사진 파일을 찾을 수 없어요"
        null -> "업로드 실패 · 서버가 사진을 받지 않았어요"
    }
}

/** Under a photo the server has. A photo kept only on this device says nothing. */
const val MARK_PHOTO_UPLOADED = "사진 업로드됨"

/** Whether the user can ask for another try now: after a failure or a refusal, not while it waits or conflicts. */
fun photoRetryable(status: PhotoSyncStatus): Boolean = status.state == SyncState.FAILED || status.state == SyncState.REJECTED

/** The plant screen's way to the conflict screen when [count] records of the plant wait for a pick (CF-1). */
fun conflictButtonLabel(count: Int): String = "동기화 충돌 해결 (${count}건)"

const val CONFLICT_SCREEN_TITLE = "동기화 충돌 해결"

/** On 오늘, when [count] records wait for a pick. */
fun conflictNoticeTitle(count: Int): String = "확인이 필요한 기록 ${count}건"

/** [plantNames]: the plants those records belong to. */
fun conflictNoticeText(plantNames: List<String>): String =
    if (plantNames.size == 1) {
        "${plantNames.single()}의 기록이 다른 기기에서도 바뀌었어요. 남길 내용을 골라 주세요."
    } else {
        "식물 ${plantNames.size}개의 기록이 다른 기기에서도 바뀌었어요. 남길 내용을 하나씩 골라 주세요."
    }

const val CONFLICT_SCREEN_INTRO =
    "다른 기기에서 먼저 바뀐 기록이에요. 고른 값은 모든 기기에 반영해요. " +
        "그전까지는 이 기기의 값과 충돌 표시가 보여요."

const val CONFLICTS_NONE = "해결할 충돌이 없어요."

const val MESSAGE_CONFLICT_GONE = "이미 해결됐거나 바뀐 충돌이에요. 목록을 새로 불러왔어요."

/** What the conflict screen calls the record [values] belong to. */
fun conflictRecordLabel(values: RecordValues): String = when (values) {
    is RecordValues.PlantValues -> "식물 이름·장소"
    is RecordValues.ScheduleValues -> "물주기 일정"
    is RecordValues.EventValues -> "물주기 기록"
    is RecordValues.GrowthValues -> "성장 기록"
    is RecordValues.CareScheduleValues -> "${careLabel(values.type)} 일정"
    is RecordValues.CareCompletionValues -> "${careLabel(values.completion.type)} 기록"
}

/** One side of a conflict: the whole record as the user would see it, so the two read side by side. */
fun conflictValueText(values: RecordValues, today: Today): String = when (values) {
    is RecordValues.PlantValues -> "${values.name}, ${values.location ?: "장소 입력 안 함"}"
    is RecordValues.ScheduleValues -> "${values.intervalDays}일마다 · 다음 물주기 ${dateText(values.nextDueEpochDay, today.epochDay)}"
    is RecordValues.EventValues -> historyLine(values.event, today)
    is RecordValues.GrowthValues -> "${dateText(values.epochDay, today.epochDay)} · ${values.memo.ifEmpty { "메모 없음" }}"
    is RecordValues.CareScheduleValues ->
        "${values.intervalDays}일마다 · 다음 ${careLabel(values.type)} ${dateText(values.nextDueEpochDay, today.epochDay)}"
    is RecordValues.CareCompletionValues -> careHistoryLine(values.completion, today)
}

/** CF-4: the notice under a plant's history for a day with more than one completion. */
fun sameDayNotice(day: SameDayCompletions, today: Today): String {
    val count = day.events.size
    val times = if (count == 2) "두 번" else "${count}번"
    return "같은 날 $times 기록됨 · ${dateText(day.epochDay, today.epochDay)} 완료 ${count}건"
}

/** The time of day [epochMillis] was recorded at, in [zone]: "08:05". */
internal fun timeOf(epochMillis: Long, zone: TimeZone): String {
    val time = Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(zone).time
    return "${time.hour.toString().padStart(2, '0')}:${time.minute.toString().padStart(2, '0')}"
}

/** CF-4: asked before "하나 지우기" deletes the day's latest completion. */
fun sameDayDeleteQuestion(day: SameDayCompletions, today: Today): String =
    "${dateText(day.epochDay, today.epochDay)} ${timeOf(day.repeat.occurredAtEpochMillis, today.zone)}에 기록한 완료 1건을 지울까요? " +
        "같은 날 다른 완료 기록은 남고 다음 물주기는 그대로예요. 다른 기기에서도 지워져요."

const val MESSAGE_REPEAT_WAITS_FOR_CONFLICT = "이 기록은 동기화 충돌을 먼저 해결해야 지울 수 있어요."

const val MESSAGE_NOT_A_REPEAT = "같은 날 기록이 이제 하나뿐이라 지우지 않았어요. 목록을 새로 불러왔어요."

/** CF-3: asked before a plant is deleted with everything under it. */
fun plantDeleteQuestion(name: String): String =
    "$name${andParticle(name)} 관리 일정·이력, 성장 기록을 모든 기기에서 지워요. 되돌릴 수 없어요."

/** 을 or 를 after [word]; both for a word that does not end in Hangul. */
fun objectParticle(word: String): String = particle(word, "을", "를", "을(를)")

private fun andParticle(word: String): String = particle(word, "과", "와", "와(과)")

private fun particle(word: String, afterConsonant: String, afterVowel: String, unknown: String): String {
    val last = word.lastOrNull()
    return when {
        last == null || last !in '가'..'힣' -> unknown
        (last - '가') % 28 == 0 -> afterVowel
        else -> afterConsonant
    }
}

const val MESSAGE_PLANT_WAITS_FOR_CONFLICT = "이 식물은 동기화 충돌을 먼저 해결해야 지울 수 있어요."

/** CF-2, CF-3: what the conflict screen says happened, one line per deletion conflict. */
fun deleteConflictTitle(kind: DeleteConflictKind): String = when (kind) {
    DeleteConflictKind.CHANGED_DELETED_RECORD -> "다른 기기에서 삭제된 기록을 수정했어요"
    DeleteConflictKind.DELETED_CHANGED_RECORD -> "다른 기기에서 바뀐 기록을 삭제할까요?"
    DeleteConflictKind.CHANGED_DELETED_PLANT -> "다른 기기에서 삭제된 식물에 기록했어요"
    DeleteConflictKind.DELETED_CHANGED_PLANT -> "다른 기기에서 바뀐 식물이에요. 삭제할까요?"
}

/** The content the user decides on: this device's change, or what the other device left. */
fun deleteConflictText(conflict: DeleteConflict, today: Today): String = when (conflict.kind) {
    DeleteConflictKind.CHANGED_DELETED_RECORD ->
        "이 기기에서 고친 ${conflict.values?.let(::conflictRecordLabel) ?: "기록"}: ${conflict.values?.let { conflictValueText(it, today) }}"
    DeleteConflictKind.DELETED_CHANGED_RECORD ->
        "다른 기기의 ${conflict.values?.let(::conflictRecordLabel) ?: "기록"}: ${conflict.values?.let { conflictValueText(it, today) }}"
    DeleteConflictKind.CHANGED_DELETED_PLANT -> "${conflict.plantName} · 이 기기에서 보내지 못한 기록 ${conflict.records}건"
    DeleteConflictKind.DELETED_CHANGED_PLANT -> "다른 기기의 식물: ${conflict.plantName} · 기록 ${conflict.records}건"
}

/** What each pick does, said before the user picks; nothing is lost until then. */
fun deleteConflictHint(kind: DeleteConflictKind): String = when (kind) {
    DeleteConflictKind.CHANGED_DELETED_RECORD ->
        "삭제를 유지하면 이 기기의 기록도 지워져요. 되살리면 고친 내용이 모든 기기에 보여요."
    DeleteConflictKind.DELETED_CHANGED_RECORD ->
        "삭제하면 모든 기기에서 지워져요. 취소하면 바뀐 기록을 볼 수 있어요."
    DeleteConflictKind.CHANGED_DELETED_PLANT ->
        "식물 삭제를 유지하면 이 기기의 기록도 지워져요. 되살리면 식물과 지난 기록, 이 기기의 기록이 모든 기기에 다시 나타나요."
    DeleteConflictKind.DELETED_CHANGED_PLANT ->
        "삭제하면 모든 기기에서 식물과 기록이 지워져요. 취소하면 이 기기에서 다시 볼 수 있어요."
}

/** The two buttons of a deletion conflict. */
fun deleteChoiceLabel(kind: DeleteConflictKind, choice: DeleteChoice): String = when (kind) {
    DeleteConflictKind.CHANGED_DELETED_RECORD -> if (choice == DeleteChoice.DELETE) "삭제 유지" else "수정한 내용으로 되살리기"
    DeleteConflictKind.CHANGED_DELETED_PLANT -> if (choice == DeleteChoice.DELETE) "식물 삭제 유지" else "식물 되살리기"
    DeleteConflictKind.DELETED_CHANGED_RECORD, DeleteConflictKind.DELETED_CHANGED_PLANT ->
        if (choice == DeleteChoice.DELETE) "그래도 삭제" else "삭제 취소"
}

/** The plant list's line for a plant this device deleted whose deletion waits for the user. */
fun deletedPlantNotice(conflict: DeleteConflict): String =
    "${conflict.plantName} 삭제 보류: 다른 기기에서 바뀌어 지우지 않았어요."
