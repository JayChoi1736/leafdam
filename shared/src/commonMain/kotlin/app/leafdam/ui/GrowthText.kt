package app.leafdam.ui

import app.leafdam.Today
import app.leafdam.data.GrowthRecord
import app.leafdam.data.MAX_GROWTH_MEMO_LENGTH
import app.leafdam.data.PhotoPick

const val ERROR_GROWTH_FUTURE = "오늘이나 지난 날짜만 기록할 수 있어요."
const val ERROR_GROWTH_EMPTY = "사진이나 메모 중 하나를 남겨 주세요."
val ERROR_GROWTH_MEMO_LONG = "메모는 ${grouped(MAX_GROWTH_MEMO_LENGTH)}자까지 쓸 수 있어요."
const val MESSAGE_PHOTO_DENIED = "이 사진을 열 수 없어요. 메모는 그대로 저장할 수 있어요."
const val MESSAGE_PHOTO_UNREADABLE = "사진을 열지 못했어요. 다른 사진을 고르거나 메모만 저장해 주세요."
const val MESSAGE_PHOTO_TOO_LARGE = "사진이 너무 커요. 20MB 이하인 사진을 고르거나 메모만 저장해 주세요."
const val MESSAGE_PHOTO_LOST = "고른 사진을 찾을 수 없어요. 사진을 다시 고르거나 빼고 저장해 주세요."
const val MESSAGE_PHOTO_MISSING = "사진을 열 수 없어요. 기록은 그대로예요."
const val MESSAGE_PHOTO_NOT_FETCHED = "다른 기기의 사진을 아직 받지 못했어요. 연결되면 받아요. 기록은 그대로예요."

/** A valid growth form: the chosen date and the trimmed memo. */
data class GrowthInput(val epochDay: Long, val memo: String)

data class GrowthInputResult(val input: GrowthInput?, val dateError: String?, val memoError: String?)

private const val COUNTED_FROM_THE_END = 200

/** How full the memo is, once it nears its end: "1,850/2,000". */
fun memoCount(memo: String): String? =
    memo.trim().length.takeIf { it >= MAX_GROWTH_MEMO_LENGTH - COUNTED_FROM_THE_END }?.let { "${grouped(it)}/${grouped(MAX_GROWTH_MEMO_LENGTH)}" }

private fun grouped(number: Int): String = number.toString().reversed().chunked(3).joinToString(",").reversed()

/** What is wrong with a growth record's memo, or null when it can be stored. It may be blank only when the record [hasPhoto]. */
fun memoProblem(memo: String, hasPhoto: Boolean): String? {
    val length = memo.trim().length
    return when {
        length > MAX_GROWTH_MEMO_LENGTH -> ERROR_GROWTH_MEMO_LONG
        length == 0 && !hasPhoto -> ERROR_GROWTH_EMPTY
        else -> null
    }
}

/**
 * Checks the growth form at the moment of saving. [epochDay] may not be after [todayEpochDay]. The
 * memo is trimmed and has to pass [memoProblem].
 */
fun checkGrowth(epochDay: Long, memo: String, hasPhoto: Boolean, todayEpochDay: Long): GrowthInputResult {
    val dateError = if (epochDay in growthDays(todayEpochDay)) null else ERROR_GROWTH_FUTURE
    val memoError = memoProblem(memo, hasPhoto)
    val input = if (dateError == null && memoError == null) GrowthInput(epochDay, memo.trim()) else null
    return GrowthInputResult(input, dateError, memoError)
}

/** Shown on the form after a pick that attached nothing; null when it attached a photo. */
fun pickMessage(pick: PhotoPick): String? = when (pick) {
    is PhotoPick.Staged -> null
    PhotoPick.Denied -> MESSAGE_PHOTO_DENIED
    PhotoPick.Unreadable -> MESSAGE_PHOTO_UNREADABLE
    PhotoPick.TooLarge -> MESSAGE_PHOTO_TOO_LARGE
}

/** [pickMessage] while a plant is being added, which has no memo to go on with. */
fun firstPhotoMessage(pick: PhotoPick): String? = when (pick) {
    is PhotoPick.Staged -> null
    PhotoPick.Denied -> "이 사진을 열 수 없어요. 다른 사진을 고르거나 사진 없이 계속해 주세요."
    PhotoPick.Unreadable -> "사진을 열지 못했어요. 다른 사진을 고르거나 사진 없이 계속해 주세요."
    PhotoPick.TooLarge -> "사진이 너무 커요. 20MB 이하인 사진을 고르거나 사진 없이 계속해 주세요."
}

/** One growth record without its memo, as a screen reader hears it: the day, whether it has a photo and was changed. */
fun growthSummary(record: GrowthRecord, today: Today): String = buildString {
    append(dateText(record.epochDay, today.epochDay))
    if (record.photo != null) append(" · 사진 1장")
    if (record.updatedAtEpochMillis != null) append(" · ").append(MARK_CHANGED)
}
