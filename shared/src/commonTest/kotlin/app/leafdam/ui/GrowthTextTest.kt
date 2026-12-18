package app.leafdam.ui

import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthRecord
import app.leafdam.data.MAX_GROWTH_MEMO_LENGTH
import app.leafdam.data.PhotoPick
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GrowthTextTest {
    private val today = 20830L // 2027-01-12

    @Test
    fun dateIsRequiredAsYearMonthDayAndMayNotBeAfterToday() {
        listOf("", " ", "2027-1-12", "2027/01/12", "2027-02-30", "어제", "20270112").forEach {
            val result = parseGrowthInput(it, "새 잎", hasPhoto = false, todayEpochDay = today)
            assertNull(result.input, "date '$it'")
            assertEquals(ERROR_GROWTH_DATE, result.dateError, "date '$it'")
            assertNull(result.memoError)
        }
        val tomorrow = parseGrowthInput("2027-01-13", "새 잎", hasPhoto = false, todayEpochDay = today)
        assertEquals(ERROR_GROWTH_FUTURE, tomorrow.dateError)
        assertNull(tomorrow.input)
        assertEquals(GrowthInput(today, "새 잎"), parseGrowthInput(" 2027-01-12 ", "새 잎", false, today).input)
        assertEquals(GrowthInput(0, "새 잎"), parseGrowthInput("1970-01-01", "새 잎", false, today).input)
        assertEquals(GrowthInput(today - 366, "작년"), parseGrowthInput("2026-01-11", "작년", false, today).input)
    }

    @Test
    fun memoIsTrimmedAndMayBeBlankOnlyWithAPhoto() {
        val blank = parseGrowthInput("2027-01-12", " \n ", hasPhoto = false, todayEpochDay = today)
        assertEquals(ERROR_GROWTH_EMPTY, blank.memoError)
        assertNull(blank.input)
        assertEquals(GrowthInput(today, ""), parseGrowthInput("2027-01-12", " \n ", hasPhoto = true, todayEpochDay = today).input)
        assertEquals(
            GrowthInput(today, "새 잎 2장\n물 300ml"),
            parseGrowthInput("2027-01-12", "  새 잎 2장\n물 300ml \n", hasPhoto = false, todayEpochDay = today).input,
        )
    }

    @Test
    fun memoUpToTheLimitIsAcceptedAndOneMoreIsNot() {
        val atLimit = "가".repeat(MAX_GROWTH_MEMO_LENGTH)
        assertEquals(GrowthInput(today, atLimit), parseGrowthInput("2027-01-12", atLimit, false, today).input)
        val over = parseGrowthInput("2027-01-12", atLimit + "나", hasPhoto = true, todayEpochDay = today)
        assertEquals(ERROR_GROWTH_MEMO_LONG, over.memoError)
        assertNull(over.input)
    }

    @Test
    fun bothErrorsAreReportedTogether() {
        val result = parseGrowthInput("내일", "", hasPhoto = false, todayEpochDay = today)
        assertEquals(GrowthInputResult(null, ERROR_GROWTH_DATE, ERROR_GROWTH_EMPTY), result)
    }

    @Test
    fun failedPicksExplainThatTheMemoStaysAndASuccessSaysNothing() {
        val photo = GrowthPhoto("p-1", "content://media/picker/0/1", "image/jpeg", 10, 1)
        assertNull(pickMessage(PhotoPick.Staged(photo)))
        assertEquals(MESSAGE_PHOTO_DENIED, pickMessage(PhotoPick.Denied))
        assertEquals(MESSAGE_PHOTO_UNREADABLE, pickMessage(PhotoPick.Unreadable))
        assertEquals(MESSAGE_PHOTO_TOO_LARGE, pickMessage(PhotoPick.TooLarge))
    }

    @Test
    fun summaryShowsDatePhotoAndEditState() {
        val photo = GrowthPhoto("p-1", "content://x", null, 10, 1)
        assertEquals("2027-01-12", growthSummary(GrowthRecord("g", 1, today, "새 잎", null, 1)))
        assertEquals("2027-01-12 · 사진 1장", growthSummary(GrowthRecord("g", 1, today, "", photo, 1)))
        assertEquals("2027-01-11 · 사진 1장 · 수정됨", growthSummary(GrowthRecord("g", 1, today - 1, "", photo, 1, 2)))
    }
}
