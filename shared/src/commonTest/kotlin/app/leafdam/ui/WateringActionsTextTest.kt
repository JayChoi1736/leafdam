package app.leafdam.ui

import app.leafdam.data.CloseResult
import app.leafdam.data.EditRefusal
import app.leafdam.data.EditResult
import app.leafdam.data.RecordedDate
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind.COMPLETED
import app.leafdam.data.WateringEventKind.SKIPPED
import app.leafdam.data.WateringEventKind.SNOOZED
import app.leafdam.data.WateringSchedule
import app.leafdam.data.dueAfterIfKind
import app.leafdam.schedule.nextDueAfter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

class WateringActionsTextTest {
    private fun day(isoDate: String): Long = LocalDate.parse(isoDate).toEpochDays()
    private fun ms(isoInstant: String): Long = Instant.parse(isoInstant).toEpochMilliseconds()

    /** Completed 2027-01-13 in Seoul, closing the watering due 2027-01-12, next 2027-01-20 (every 7 days). */
    private val completed = WateringEvent(
        "e1", 1, COMPLETED, ms("2027-01-13T01:00:00Z"), RecordedDate.Fixed(day("2027-01-13"), "Asia/Seoul"),
        closedDueEpochDay = day("2027-01-12"), dueAfterEpochDay = day("2027-01-20"),
    )

    @Test
    fun nextDueAfterAppliesTheRuleOfEachKind() {
        val schedule = WateringSchedule(1, 7, day("2027-01-12"))
        assertEquals(day("2027-01-20"), schedule.nextDueAfter(COMPLETED, day("2027-01-13")))
        assertEquals(day("2027-01-14"), schedule.nextDueAfter(SNOOZED, day("2027-01-13")))
        assertEquals(day("2027-01-19"), schedule.nextDueAfter(SKIPPED, day("2027-01-13")))
        // Skipping on the due date's next rhythm day itself moves one more interval (WD-5).
        assertEquals(day("2027-01-26"), schedule.nextDueAfter(SKIPPED, day("2027-01-19")))
    }

    @Test
    fun correctionUsesTheEventsOwnActionDayNotToday() {
        assertEquals(day("2027-01-19"), completed.dueAfterIfKind(SKIPPED, 7))
        assertEquals(day("2027-01-14"), completed.dueAfterIfKind(SNOOZED, 7))
        assertEquals(day("2027-01-20"), completed.dueAfterIfKind(COMPLETED, 7))
        // Current interval is used when it changed since.
        assertEquals(day("2027-01-16"), completed.dueAfterIfKind(COMPLETED, 3))
    }

    @Test
    fun eventsWithoutAClosedDueOrFixedDateHaveNoCorrection() {
        assertNull(completed.copy(closedDueEpochDay = null).dueAfterIfKind(SKIPPED, 7))
        assertNull(completed.copy(recordedDate = RecordedDate.Legacy).dueAfterIfKind(SKIPPED, 7))
    }

    @Test
    fun historyLineShowsFixedDateKindAndState() {
        val la = TimeZone.of("America/Los_Angeles")
        assertEquals("2027-01-13 · 완료", historyLine(completed, la))
        assertEquals("2027-01-13 · 건너뛰기 · 정정됨", historyLine(completed.copy(kind = SKIPPED, correctedAtEpochMillis = 1), la))
        assertEquals("2027-01-13 · 미루기 · 취소됨", historyLine(completed.copy(kind = SNOOZED, canceledAtEpochMillis = 1), la))
        // Legacy: date of the instant in the current zone, marked not fixed.
        val legacy = completed.copy(recordedDate = RecordedDate.Legacy)
        assertEquals("2027-01-12 $LEGACY_DATE_NOTE · 완료", historyLine(legacy, la))
        assertEquals("2027-01-13 $LEGACY_DATE_NOTE · 완료", historyLine(legacy, TimeZone.of("Asia/Seoul")))
    }

    @Test
    fun confirmationNamesBothDueDates() {
        assertEquals(
            "'완료' 기록을 '건너뛰기'로 정정할까요? 기록 날짜는 그대로예요. 다음 물주기: 2027-01-20 → 2027-01-19",
            editConfirmation(completed, EventEdit.ChangeKind(SKIPPED), day("2027-01-20"), day("2027-01-19")),
        )
        assertEquals(
            "'완료' 기록을 취소할까요? 기록은 이력에 '취소됨'으로 남고 2027-01-12 회차가 다시 열려요. " +
                "다음 물주기: 2027-01-20 → 2027-01-12",
            editConfirmation(completed, EventEdit.Cancel, day("2027-01-20"), day("2027-01-12")),
        )
    }

    @Test
    fun resultMessages() {
        assertEquals(
            "몬스테라 물주기를 완료했어요. 다음 물주기: 2027-01-20. 상세의 이력에서 정정하거나 취소할 수 있어요.",
            closeMessage("몬스테라", CloseResult.Closed(completed, day("2027-01-20"))),
        )
        assertEquals(
            "몬스테라 물주기를 미뤘어요. 다음 물주기: 2027-01-14. 상세의 이력에서 정정하거나 취소할 수 있어요.",
            closeMessage("몬스테라", CloseResult.Closed(completed.copy(kind = SNOOZED), day("2027-01-14"))),
        )
        assertEquals(
            "몬스테라 물주기를 건너뛰었어요. 다음 물주기: 2027-01-19. 상세의 이력에서 정정하거나 취소할 수 있어요.",
            closeMessage("몬스테라", CloseResult.Closed(completed.copy(kind = SKIPPED), day("2027-01-19"))),
        )
        assertEquals(MESSAGE_ALREADY_CLOSED, closeMessage("몬스테라", CloseResult.AlreadyClosed))
        assertEquals(MESSAGE_NOT_DUE_YET, closeMessage("몬스테라", CloseResult.NotDueYet))
        assertEquals(MESSAGE_NO_SCHEDULE, closeMessage("몬스테라", CloseResult.NoSchedule))
        assertNull(editMessage(EditResult.Done(0)))
        assertNull(editMessage(EditResult.Unchanged))
        assertEquals(MESSAGE_EDIT_REFUSED, editMessage(EditResult.Refused(EditRefusal.NOT_LATEST)))
    }
}
