package app.leafdam.ui

import app.leafdam.Today
import app.leafdam.data.CareType
import app.leafdam.data.ConflictChoice
import app.leafdam.data.DeleteChoice
import app.leafdam.data.DeleteConflict
import app.leafdam.data.DeleteConflictKind
import app.leafdam.data.PhotoRefusal
import app.leafdam.data.PhotoSyncStatus
import app.leafdam.data.RecordValues
import app.leafdam.data.SameDayCompletions
import app.leafdam.data.SyncState
import app.leafdam.schedule.historyDay
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * The line under a record that has not reached the server (docs/sync-push.md). Every state says the
 * record is kept on this device; nothing is lost while it waits (SYNC-02).
 */
fun syncLabel(state: SyncState): String = when (state) {
    SyncState.WAITING -> "이 기기에 저장했어요. 아직 보내지 않았어요."
    SyncState.FAILED -> "보내지 못했어요. 이 기기에 저장했으며 자동으로 다시 보내요."
    SyncState.CONFLICT -> "다른 기기에서 바뀐 기록이라 보내지 않았어요. 남길 내용을 골라 주세요."
    SyncState.REJECTED -> "기록을 다른 기기에 보낼 수 없어요. 이 기기에는 저장했어요."
}

/** [syncLabel] in a word or two, on a plant's card in the list. */
fun syncBadge(state: SyncState): String = when (state) {
    SyncState.WAITING -> "보낼 기록 있음"
    SyncState.FAILED -> "다시 보낼 기록 있음"
    SyncState.CONFLICT -> "확인할 기록 있음"
    SyncState.REJECTED -> "보내지 못한 기록 있음"
}

/** In place of [photoSyncLabel] while the photo is on its way. */
const val MESSAGE_PHOTO_UPLOADING = "사진을 올리고 있어요"

/**
 * The line under a photo that has not reached the server (docs/photo-storage.md, P-4). It is
 * separate from its record's line: the record's text goes on its own way whatever the photo does
 * (P-1). A refused photo says why and is not tried again until the user asks.
 */
fun photoSyncLabel(status: PhotoSyncStatus): String = when (status.state) {
    SyncState.WAITING -> "사진은 이 기기에 저장했어요. 아직 보내지 않았어요."
    SyncState.FAILED -> "사진을 보내지 못했어요. 연결되면 자동으로 다시 보내요."
    SyncState.CONFLICT -> "다른 기기에서 바뀐 사진이라 보내지 않았어요."
    SyncState.REJECTED -> when (status.refusal) {
        PhotoRefusal.TOO_LARGE -> "사진이 너무 커서 보낼 수 없어요. 20MB 이하인 사진을 골라 주세요."
        PhotoRefusal.NOT_AN_IMAGE -> "보낼 수 없는 사진이에요. 다른 사진을 골라 주세요."
        PhotoRefusal.FILE_MISSING -> "이 기기에 사진이 없어 보내지 못했어요."
        null -> "사진을 보내지 못했어요."
    }
}

/** Under a photo the server has. A photo kept only on this device says nothing. */
const val MARK_PHOTO_UPLOADED = "사진 업로드됨"

/** Whether the photo did not get through, so that only the user can do something about it now. */
fun photoStuck(status: PhotoSyncStatus): Boolean = status.state == SyncState.FAILED || status.state == SyncState.REJECTED

/** Whether another photo is the way on: the server or this device said what is wrong with this one. */
fun photoReplaceable(status: PhotoSyncStatus): Boolean = status.state == SyncState.REJECTED && status.refusal != null

/** Whether sending the same photo again may work. */
fun photoRetryable(status: PhotoSyncStatus): Boolean = photoStuck(status) && !photoReplaceable(status)

/** The plant screen's way to the comparison when [count] records of the plant wait for a pick. */
fun conflictButtonLabel(count: Int): String = "기록 ${count}건 비교하기"

/** On 오늘, when [count] records wait for a pick. */
fun conflictNoticeTitle(count: Int): String = "확인이 필요한 기록 ${count}건"

/** [plantNames]: the plants those records belong to. */
fun conflictNoticeText(plantNames: List<String>): String =
    if (plantNames.size == 1) {
        "${plantNames.single()}의 기록이 다른 기기에서도 바뀌었어요. 남길 내용을 골라 주세요."
    } else {
        "식물 ${plantNames.size}개의 기록이 다른 기기에서도 바뀌었어요. 남길 내용을 하나씩 골라 주세요."
    }

/** What the comparison calls the record [values] belong to. */
fun conflictRecordLabel(values: RecordValues): String = when (values) {
    is RecordValues.PlantValues -> "식물 정보"
    is RecordValues.ScheduleValues -> "물주기 일정"
    is RecordValues.EventValues -> "물주기 기록"
    is RecordValues.GrowthValues -> "성장 기록"
    is RecordValues.CareScheduleValues -> "${careLabel(values.type)} 일정"
    is RecordValues.CareCompletionValues -> "${careLabel(values.completion.type)} 기록"
}

/** [conflictRecordLabel], with its day for a kind of record a plant has many of. */
fun conflictRecordName(values: RecordValues, today: Today): String {
    val day = when (values) {
        is RecordValues.PlantValues, is RecordValues.ScheduleValues, is RecordValues.CareScheduleValues -> null
        is RecordValues.EventValues -> values.event.historyDay(today.zone).epochDay
        is RecordValues.GrowthValues -> values.epochDay
        is RecordValues.CareCompletionValues -> values.completion.recordedDate.epochDay
    }
    return listOfNotNull(conflictRecordLabel(values), day?.let { dateText(it, today.epochDay) }).joinToString(" · ")
}

/**
 * One value of a record as the comparison shows it. A null [value] is one the user left empty: it is
 * drawn as a state ([EMPTY_VALUE]), so it never looks like the same words typed by the user.
 */
data class RecordField(val label: String, val value: String?)

const val EMPTY_VALUE = "비어 있음"

/** The whole record as the user would see it: the same labels in the same order for both sides of a CF-1 conflict. */
fun recordFields(values: RecordValues, today: Today): List<RecordField> = when (values) {
    is RecordValues.PlantValues -> listOf(RecordField("이름", values.name), RecordField("장소", values.location))
    is RecordValues.ScheduleValues -> scheduleFields("물주기", values.intervalDays, values.nextDueEpochDay, today)
    is RecordValues.CareScheduleValues -> scheduleFields(careLabel(values.type), values.intervalDays, values.nextDueEpochDay, today)
    is RecordValues.GrowthValues ->
        listOf(RecordField("날짜", dayLabel(values.epochDay, today.epochDay)), RecordField("메모", values.memo.ifEmpty { null }))
    is RecordValues.EventValues -> {
        val event = values.event
        val day = event.historyDay(today.zone)
        val note = if (day.isFixed) "" else "\n$NOTE_DAY_NOT_FIXED"
        listOf(
            RecordField("날짜", dayLabel(day.epochDay, today.epochDay) + note),
            RecordField("기록", wateringTitle(event.kind)),
            stateField(changed = event.correctedAtEpochMillis != null, event.isCanceled),
        )
    }
    is RecordValues.CareCompletionValues -> listOf(
        RecordField("날짜", dayLabel(values.completion.recordedDate.epochDay, today.epochDay)),
        RecordField("기록", careTitle(values.completion.type)),
        stateField(changed = false, values.completion.isCanceled),
    )
}

private fun scheduleFields(label: String, intervalDays: Int, nextDueEpochDay: Long, today: Today) =
    listOf(
        RecordField("주기", "${intervalName(intervalDays, inYears = label == careLabel(CareType.REPOTTING))}마다"),
        RecordField("다음 $label", dayLabel(nextDueEpochDay, today.epochDay)),
    )

private fun stateField(changed: Boolean, canceled: Boolean) =
    RecordField("상태", listOfNotNull(MARK_CHANGED.takeIf { changed }, MARK_CANCELED.takeIf { canceled }).joinToString(", ").ifEmpty { "그대로" })

const val CONFLICT_SCREEN_TITLE = "기록 비교"

const val EDIT_CONFLICT_TITLE = "기록이 서로 달라요"

/** Both devices made the same change: there is nothing to pick, only to confirm. */
const val EDIT_SAME_TITLE = "두 기기의 내용이 같아요"
const val EDIT_SAME_KEEP = "이대로 두기"
const val EDIT_SAME_DONE = "두 기기의 내용을 그대로 뒀어요."

/**
 * CF-1: names what differs between [mine] and [theirs] and which side is empty, as bold type and a
 * pill alone tell a screen reader nothing. Only equal values are called equal: two records can look
 * the same here and still differ, for example in when they were canceled.
 */
fun editConflictText(mine: RecordValues, theirs: RecordValues, today: Today): String {
    if (mine == theirs) return "두 기기에서 똑같이 바꿨어요. 이대로 두면 확인이 끝나요."
    val different = recordFields(mine, today).zip(recordFields(theirs, today)).filter { (here, there) -> here != there }
    if (different.isEmpty()) return "여기에 보이는 내용은 같지만, 고친 시각처럼 보이지 않는 정보가 서로 달라요."
    val names = different.joinToString(", ") { (here, _) -> here.label }
    val empty = different.filter { (here, there) -> here.value == null || there.value == null }.joinToString("") { (here, _) ->
        " ${if (here.value == null) "이 기기" else "다른 기기"}에는 ${here.label}${subjectParticle(here.label)} 비어 있어요."
    }
    return "$names${subjectParticle(names)} 두 기기에서 다르게 바뀌었어요.$empty"
}

/** CF-2, CF-3: what the account says about the record. A plant brought back from a backup was perhaps deleted on this very device. */
fun deleteConflictTitle(kind: DeleteConflictKind): String = when (kind) {
    DeleteConflictKind.CHANGED_DELETED_RECORD -> "다른 기기에서 기록을 지웠어요"
    DeleteConflictKind.DELETED_CHANGED_RECORD -> "다른 기기에서 기록을 바꿨어요"
    DeleteConflictKind.CHANGED_DELETED_PLANT -> "계정에서는 지워진 식물이에요"
    DeleteConflictKind.DELETED_CHANGED_PLANT -> "다른 기기에서 식물을 바꿨어요"
}

/** What this device did meanwhile. */
fun deleteConflictText(kind: DeleteConflictKind): String = when (kind) {
    DeleteConflictKind.CHANGED_DELETED_RECORD -> "이 기기에서는 이 기록을 바꿨어요. 바꾼 내용은 아직 남아 있어요."
    DeleteConflictKind.DELETED_CHANGED_RECORD -> "이 기기에서는 이 기록을 지웠어요. 다른 기기에는 아직 남아 있어요."
    DeleteConflictKind.CHANGED_DELETED_PLANT -> "이 기기에는 식물과 아직 보내지 못한 내용이 남아 있어요."
    DeleteConflictKind.DELETED_CHANGED_PLANT -> "이 기기에서는 이 식물을 지웠어요. 다른 기기에는 아직 남아 있어요."
}

/** What the record or plant is now on this device, and on the other one. */
fun deleteConflictSides(conflict: DeleteConflict, today: Today): Pair<List<RecordField>, List<RecordField>> {
    val record = conflict.values?.let(::conflictRecordLabel) ?: "기록"
    val values = conflict.values?.let { recordFields(it, today) }.orEmpty()
    val name = RecordField("식물", conflict.plantName)
    return when (conflict.kind) {
        DeleteConflictKind.CHANGED_DELETED_RECORD -> values to listOf(RecordField(record, "삭제됨"))
        DeleteConflictKind.DELETED_CHANGED_RECORD -> listOf(RecordField(record, "삭제 대기")) to values
        DeleteConflictKind.CHANGED_DELETED_PLANT -> {
            val unsent = if (conflict.records > 0) "기록 ${conflict.records}건" else "식물 정보"
            listOf(name, RecordField("보내지 못한 내용", unsent)) to listOf(RecordField("식물", "삭제됨"))
        }
        DeleteConflictKind.DELETED_CHANGED_PLANT ->
            listOf(RecordField("식물", "삭제 대기")) to listOf(name, RecordField("기록", "${conflict.records}건"))
    }
}

/** Shown before the pick, so nobody hurries: neither side is lost while it waits. */
const val CONFLICT_KEPT_UNTIL_PICKED = "고르기 전까지는 두 내용이 모두 남아 있어요."

fun conflictChoiceLabel(choice: ConflictChoice): String = when (choice) {
    ConflictChoice.MINE -> "이 기기 내용 남기기"
    ConflictChoice.THEIRS -> "다른 기기 내용 남기기"
}

/** What the pick does, said before the user picks. */
fun conflictChoiceEffect(choice: ConflictChoice): String = when (choice) {
    ConflictChoice.MINE -> "다른 기기도 이 내용으로 바뀌어요."
    ConflictChoice.THEIRS -> "이 기기에서 바꾼 내용은 사라져요."
}

fun conflictChoiceDone(choice: ConflictChoice): String = when (choice) {
    ConflictChoice.MINE -> "이 기기 내용을 남겼어요."
    ConflictChoice.THEIRS -> "다른 기기 내용을 남겼어요."
}

/** The two ways out of a deletion conflict. */
fun deleteChoiceLabel(kind: DeleteConflictKind, choice: DeleteChoice): String = when (kind) {
    DeleteConflictKind.CHANGED_DELETED_RECORD -> if (choice == DeleteChoice.DELETE) "삭제 유지" else "수정한 내용으로 되살리기"
    DeleteConflictKind.CHANGED_DELETED_PLANT -> if (choice == DeleteChoice.DELETE) "식물 삭제 유지" else "식물 되살리기"
    DeleteConflictKind.DELETED_CHANGED_RECORD, DeleteConflictKind.DELETED_CHANGED_PLANT ->
        if (choice == DeleteChoice.DELETE) "그래도 삭제" else "삭제 취소"
}

fun deleteChoiceEffect(kind: DeleteConflictKind, choice: DeleteChoice): String = when (kind) {
    DeleteConflictKind.CHANGED_DELETED_RECORD ->
        if (choice == DeleteChoice.DELETE) "이 기기의 기록도 지워져요." else "고친 내용이 모든 기기에 다시 보여요."
    DeleteConflictKind.DELETED_CHANGED_RECORD ->
        if (choice == DeleteChoice.DELETE) "모든 기기에서 기록이 지워져요." else "바뀐 기록을 이 기기에서 다시 볼 수 있어요."
    DeleteConflictKind.CHANGED_DELETED_PLANT ->
        if (choice == DeleteChoice.DELETE) "이 기기의 식물과 기록도 지워져요." else "식물과 지난 기록, 이 기기의 기록이 모든 기기에 다시 나타나요."
    DeleteConflictKind.DELETED_CHANGED_PLANT ->
        if (choice == DeleteChoice.DELETE) "모든 기기에서 식물과 기록이 지워져요." else "식물과 기록을 이 기기에서 다시 볼 수 있어요."
}

fun deleteChoiceDone(conflict: DeleteConflict, choice: DeleteChoice): String {
    val plant = conflict.plantName
    return when (conflict.kind) {
        DeleteConflictKind.CHANGED_DELETED_RECORD, DeleteConflictKind.DELETED_CHANGED_RECORD ->
            if (choice == DeleteChoice.DELETE) "기록을 지웠어요. 식물과 다른 기록은 그대로예요." else "기록을 되살렸어요."
        DeleteConflictKind.CHANGED_DELETED_PLANT, DeleteConflictKind.DELETED_CHANGED_PLANT ->
            "${quoted(plant)} ${if (choice == DeleteChoice.DELETE) "삭제했어요." else "되살렸어요."}"
    }
}

/** Asked before [DeleteChoice.DELETE]: the title and what is lost. */
fun deleteChoiceQuestion(conflict: DeleteConflict): Pair<String, String> {
    val plant = conflict.plantName
    val values = conflict.values
        ?: return plantDeleteQuestion(plant) to PLANT_DELETE_LOSS
    val record = conflictRecordLabel(values)
    val lost = if (values is RecordValues.GrowthValues) "이 기록과 연결된 사진이" else "이 ${record}${subjectParticle(record)}"
    return "${plant}의 $record${objectParticle(record)} 지울까요?" to "$lost 모든 기기에서 지워져요. 식물과 다른 기록은 남아요. 되돌릴 수 없어요."
}

const val CONFLICTS_NONE = "확인할 기록이 없어요"

const val CONFLICT_GONE = "기록이 이미 달라졌어요"

/** CF-4: the notice under a plant's history for a day with more than one completion. */
fun sameDayNotice(day: SameDayCompletions, today: Today): String = repeatedText(day.epochDay, "물주기", day.events.size, today)

internal fun repeatedText(epochDay: Long, label: String, count: Int, today: Today) =
    "${dateText(epochDay, today.epochDay)}에 $label 완료가 ${count}건 기록됐어요."

/** The time of day [epochMillis] was recorded at, in [zone]: "오전 8시 5분". */
internal fun timeOf(epochMillis: Long, zone: TimeZone): String {
    val time = Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(zone).time
    val hour = (time.hour + 11) % 12 + 1
    return "${if (time.hour < 12) "오전" else "오후"} ${hour}시${if (time.minute == 0) "" else " ${time.minute}분"}"
}

/** CF-4: asked before "하나 지우기" deletes the day's latest completion. [onlyHere]: no account has the plant. */
fun sameDayDeleteQuestion(day: SameDayCompletions, today: Today, onlyHere: Boolean): String =
    deleteRepeatText(day.epochDay, day.repeat.occurredAtEpochMillis, "물주기", today, onlyHere)

internal fun deleteRepeatText(epochDay: Long, atMillis: Long, label: String, today: Today, onlyHere: Boolean) =
    "${dateText(epochDay, today.epochDay)} ${timeOf(atMillis, today.zone)}에 남긴 $label 완료 1건을 지워요. " +
        "같은 날 다른 완료 기록은 남고 다음 $label 날짜는 그대로예요." + if (onlyHere) "" else " 다른 기기에서도 지워져요."

const val MESSAGE_REPEAT_WAITS_FOR_CONFLICT = "다른 기기에서 바뀐 내용부터 확인해야 이 기록을 지울 수 있어요."

const val MESSAGE_NOT_A_REPEAT = "같은 날 기록이 이제 하나뿐이에요. 지우지 않고 목록을 다시 불러왔어요."

/** CF-3: asked before a plant is deleted with everything under it. */
fun plantDeleteQuestion(name: String): String = "${quoted(name)} 삭제할까요?"

const val PLANT_DELETE_LOSS = "식물과 일정, 돌봄 기록, 성장 기록과 사진이 모든 기기에서 지워져요. 되돌릴 수 없어요."

/** [PLANT_DELETE_LOSS] for a plant that no account has. */
const val PLANT_DELETE_LOSS_HERE = "이 기기에서 식물과 일정, 돌봄·성장 기록, 사진이 지워져요. 되돌릴 수 없어요."

const val MESSAGE_PLANT_WAITS_FOR_CONFLICT = "다른 기기에서 바뀐 내용부터 확인해야 이 식물을 지울 수 있어요."

/** 을 or 를 after [word]; both for a word that does not end in Hangul. */
fun objectParticle(word: String): String = particle(word, "을", "를", "을(를)")

private fun subjectParticle(word: String): String = particle(word, "이", "가", "이(가)")

private fun particle(word: String, afterConsonant: String, afterVowel: String, unknown: String): String {
    val last = word.lastOrNull()
    return when {
        last == null || last !in '가'..'힣' -> unknown
        (last - '가') % 28 == 0 -> afterVowel
        else -> afterConsonant
    }
}
