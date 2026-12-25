package app.leafdam.ui

import app.leafdam.Today
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthRecord
import app.leafdam.data.MAX_GROWTH_MEMO_LENGTH
import app.leafdam.data.PhotoPick
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.datetime.TimeZone

class GrowthTextTest {
    private val today = 20830L // 2027-01-12

    @Test
    fun dateMayBeAnyDayUpToToday() {
        val tomorrow = checkGrowth(today + 1, "새 잎", hasPhoto = false, todayEpochDay = today)
        assertEquals(GrowthInputResult(null, ERROR_GROWTH_FUTURE, null), tomorrow)
        assertEquals(GrowthInput(today, "새 잎"), checkGrowth(today, "새 잎", false, today).input)
        assertEquals(GrowthInput(0, "새 잎"), checkGrowth(0, "새 잎", false, today).input)
        assertEquals(GrowthInput(today - 366, "작년"), checkGrowth(today - 366, "작년", false, today).input)
    }

    @Test
    fun memoIsTrimmedAndMayBeBlankOnlyWithAPhoto() {
        val blank = checkGrowth(today, " \n ", hasPhoto = false, todayEpochDay = today)
        assertEquals(ERROR_GROWTH_EMPTY, blank.memoError)
        assertNull(blank.input)
        assertEquals(GrowthInput(today, ""), checkGrowth(today, " \n ", hasPhoto = true, todayEpochDay = today).input)
        assertEquals(
            GrowthInput(today, "새 잎 2장\n물 300ml"),
            checkGrowth(today, "  새 잎 2장\n물 300ml \n", hasPhoto = false, todayEpochDay = today).input,
        )
    }

    @Test
    fun memoUpToTheLimitIsAcceptedAndOneMoreIsNot() {
        val atLimit = "가".repeat(MAX_GROWTH_MEMO_LENGTH)
        assertEquals(GrowthInput(today, atLimit), checkGrowth(today, atLimit, false, today).input)
        val over = checkGrowth(today, atLimit + "나", hasPhoto = true, todayEpochDay = today)
        assertEquals(ERROR_GROWTH_MEMO_LONG, over.memoError)
        assertNull(over.input)
    }

    @Test
    fun aMemoIsCountedOnlyNearItsLimitAndLikeTheLimitWithoutTheSpacesAroundIt() {
        assertNull(memoCount("가".repeat(MAX_GROWTH_MEMO_LENGTH - 201)))
        assertEquals("1,800/2,000", memoCount("가".repeat(1800)))
        assertEquals("2,001/2,000", memoCount("  " + "가".repeat(2001) + "\n"))
    }

    @Test
    fun bothErrorsAreReportedTogether() {
        val result = checkGrowth(today + 1, "", hasPhoto = false, todayEpochDay = today)
        assertEquals(GrowthInputResult(null, ERROR_GROWTH_FUTURE, ERROR_GROWTH_EMPTY), result)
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
    fun failedPicksOfAFirstPhotoOfferToGoOnWithoutOne() {
        val photo = GrowthPhoto("p-1", "content://media/picker/0/1", "image/jpeg", 10, 1)
        assertNull(firstPhotoMessage(PhotoPick.Staged(photo)))
        assertEquals("이 사진을 열 수 없어요. 다른 사진을 고르거나 사진 없이 계속해 주세요.", firstPhotoMessage(PhotoPick.Denied))
        assertEquals("사진을 열지 못했어요. 다른 사진을 고르거나 사진 없이 계속해 주세요.", firstPhotoMessage(PhotoPick.Unreadable))
        assertEquals("사진이 너무 커요. 20MB 이하인 사진을 고르거나 사진 없이 계속해 주세요.", firstPhotoMessage(PhotoPick.TooLarge))
    }

    @Test
    fun summaryShowsDatePhotoAndEditState() {
        val now = Today(today, TimeZone.of("Asia/Seoul"))
        val photo = GrowthPhoto("p-1", "content://x", null, 10, 1)
        assertEquals("1월 12일", growthSummary(GrowthRecord("g", 1, today, "새 잎", null, 1), now))
        assertEquals("1월 12일 · 사진 1장", growthSummary(GrowthRecord("g", 1, today, "", photo, 1), now))
        assertEquals("1월 11일 · 사진 1장 · 바뀜", growthSummary(GrowthRecord("g", 1, today - 1, "", photo, 1, 2), now))
        assertEquals("2026년 1월 11일", growthSummary(GrowthRecord("g", 1, today - 366, "작년", null, 1), now))
    }
}
