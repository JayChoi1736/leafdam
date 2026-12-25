package app.leafdam.ui

import app.leafdam.Today
import app.leafdam.data.CloseResult
import app.leafdam.data.EditRefusal
import app.leafdam.data.EditResult
import app.leafdam.data.RecordValues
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

    private val today = Today(day("2027-01-13"), TimeZone.of("Asia/Seoul"))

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
        val la = Today(day("2027-01-12"), TimeZone.of("America/Los_Angeles"))
        fun shown(event: WateringEvent, today: Today) = recordFields(RecordValues.EventValues(event), today).map { it.value }
        assertEquals(listOf("1월 13일 (수)", "물 줌", "그대로"), shown(completed, la))
        assertEquals(listOf("1월 13일 (수)", "물주기 건너뜀", "바뀜"), shown(completed.copy(kind = SKIPPED, correctedAtEpochMillis = 1), la))
        assertEquals(listOf("1월 13일 (수)", "물주기 미룸", "취소됨"), shown(completed.copy(kind = SNOOZED, canceledAtEpochMillis = 1), la))
        assertEquals("2027년 1월 13일 (수)", shown(completed, today.copy(epochDay = day("2028-01-01"))).first())
        // Legacy: date of the instant in the current zone, marked not fixed.
        val legacy = completed.copy(recordedDate = RecordedDate.Legacy)
        assertEquals("1월 12일 (화)\n$NOTE_DAY_NOT_FIXED", shown(legacy, la).first())
        assertEquals("1월 13일 (수)\n$NOTE_DAY_NOT_FIXED", shown(legacy, today).first())
    }

    @Test
    fun confirmationNamesBothDueDates() {
        assertEquals("물주기 기록을 건너뛰기로 바꿀까요?", editQuestion(COMPLETED, EventEdit.ChangeKind(SKIPPED)))
        assertEquals(
            "기록 날짜는 그대로예요. 다음 물주기가 1월 20일 (수)에서 1월 19일 (화)로 바뀌어요.",
            editEffect(EventEdit.ChangeKind(SKIPPED), day("2027-01-20"), day("2027-01-19"), today),
        )
        assertEquals("물주기 완료를 취소할까요?", editQuestion(COMPLETED, EventEdit.Cancel))
        assertEquals(
            "기록은 취소됨으로 남아요. 다음 물주기가 1월 20일 (수)에서 1월 12일 (화)로 돌아가요.",
            editEffect(EventEdit.Cancel, day("2027-01-20"), day("2027-01-12"), today),
        )
    }

    @Test
    fun confirmationNamesTheKindOfTheRecord() {
        assertEquals("물주기 미루기를 취소할까요?", editQuestion(SNOOZED, EventEdit.Cancel))
        assertEquals("물주기 기록을 완료로 바꿀까요?", editQuestion(SNOOZED, EventEdit.ChangeKind(COMPLETED)))
    }

    @Test
    fun confirmationSaysWhenTheDueDateStays() {
        val due = day("2027-01-19")
        assertEquals(
            "기록 날짜는 그대로예요. 다음 물주기는 1월 19일 (화)로 같아요.",
            editEffect(EventEdit.ChangeKind(SKIPPED), due, due, today),
        )
        assertEquals("기록은 취소됨으로 남아요. 다음 물주기는 1월 19일 (화)로 같아요.", editEffect(EventEdit.Cancel, due, due, today))
    }

    @Test
    fun resultMessages() {
        assertEquals(
            "몬스테라에 물을 줬어요. 다음 물주기는 1월 20일이에요.",
            closeMessage("몬스테라", CloseResult.Closed(completed, day("2027-01-20")), today),
        )
        assertEquals(
            "몬스테라의 물주기를 미뤘어요. 다음 물주기는 1월 14일이에요.",
            closeMessage("몬스테라", CloseResult.Closed(completed.copy(kind = SNOOZED), day("2027-01-14")), today),
        )
        assertEquals(
            "몬스테라의 물주기를 건너뛰었어요. 다음 물주기는 1월 19일이에요.",
            closeMessage("몬스테라", CloseResult.Closed(completed.copy(kind = SKIPPED), day("2027-01-19")), today),
        )
        assertEquals(MESSAGE_ALREADY_CLOSED, closeMessage("몬스테라", CloseResult.AlreadyClosed, today))
        assertEquals(MESSAGE_NOT_DUE_YET, closeMessage("몬스테라", CloseResult.NotDueYet, today))
        assertEquals(MESSAGE_NO_SCHEDULE, closeMessage("몬스테라", CloseResult.NoSchedule, today))
        assertNull(editMessage(EditResult.Done(0)))
        assertNull(editMessage(EditResult.Unchanged))
        assertEquals(MESSAGE_EDIT_REFUSED, editMessage(EditResult.Refused(EditRefusal.NOT_LATEST)))
    }
}
