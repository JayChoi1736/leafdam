package app.leafdam.ui

import app.leafdam.data.GrowthRecord
import app.leafdam.data.MAX_GROWTH_MEMO_LENGTH
import app.leafdam.data.PhotoPick
import kotlinx.datetime.LocalDate

const val ERROR_GROWTH_DATE = "날짜는 2027-01-12처럼 연-월-일로 입력해 주세요."
const val ERROR_GROWTH_FUTURE = "오늘 이후 날짜는 기록할 수 없어요."
const val ERROR_GROWTH_EMPTY = "메모를 쓰거나 사진을 골라 주세요."
const val ERROR_GROWTH_MEMO_LONG = "메모는 ${MAX_GROWTH_MEMO_LENGTH}자까지 쓸 수 있어요."
const val MESSAGE_PHOTO_DENIED = "사진에 접근할 수 없어요. 메모는 그대로 저장할 수 있어요."
const val MESSAGE_PHOTO_UNREADABLE = "사진을 읽지 못했어요. 다른 사진을 고르거나 메모만 저장할 수 있어요."
const val MESSAGE_PHOTO_TOO_LARGE = "사진이 너무 커요(최대 20MB). 다른 사진을 고르거나 메모만 저장할 수 있어요."
const val MESSAGE_PHOTO_LOST = "고른 사진을 더 이상 찾을 수 없어요. 사진을 다시 고르거나 빼고 저장해 주세요."
const val MESSAGE_PHOTO_MISSING = "사진 파일을 열 수 없어요. 기록은 그대로예요."
const val MESSAGE_PHOTO_NOT_FETCHED = "다른 기기의 사진을 아직 받지 못했어요. 연결되면 받아요. 기록은 그대로예요."

/** A valid growth form: the chosen date and the trimmed memo. */
data class GrowthInput(val epochDay: Long, val memo: String)

data class GrowthInputResult(val input: GrowthInput?, val dateError: String?, val memoError: String?)

/**
 * Validates the growth form. [dateText] is `YYYY-MM-DD` and may not be after [todayEpochDay].
 * The memo is trimmed and may be blank only when [hasPhoto].
 */
fun parseGrowthInput(dateText: String, memo: String, hasPhoto: Boolean, todayEpochDay: Long): GrowthInputResult {
    val date = try {
        LocalDate.parse(dateText.trim()).toEpochDays()
    } catch (e: IllegalArgumentException) {
        null
    }
    val dateError = when {
        date == null -> ERROR_GROWTH_DATE
        date > todayEpochDay -> ERROR_GROWTH_FUTURE
        else -> null
    }
    val trimmed = memo.trim()
    val memoError = when {
        trimmed.length > MAX_GROWTH_MEMO_LENGTH -> ERROR_GROWTH_MEMO_LONG
        trimmed.isEmpty() && !hasPhoto -> ERROR_GROWTH_EMPTY
        else -> null
    }
    val input = if (date != null && dateError == null && memoError == null) GrowthInput(date, trimmed) else null
    return GrowthInputResult(input, dateError, memoError)
}

/** Shown on the form after a pick that attached nothing; null when it attached a photo. */
fun pickMessage(pick: PhotoPick): String? = when (pick) {
    is PhotoPick.Staged -> null
    PhotoPick.Denied -> MESSAGE_PHOTO_DENIED
    PhotoPick.Unreadable -> MESSAGE_PHOTO_UNREADABLE
    PhotoPick.TooLarge -> MESSAGE_PHOTO_TOO_LARGE
}

/** Text of one growth record in the plant's list: date, memo, and whether a photo is attached. */
fun growthSummary(record: GrowthRecord): String = buildString {
    append(formatEpochDay(record.epochDay))
    if (record.photo != null) append(" · 사진 1장")
    if (record.updatedAtEpochMillis != null) append(" · 수정됨")
}
