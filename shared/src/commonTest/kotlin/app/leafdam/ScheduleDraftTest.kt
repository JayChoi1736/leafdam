package app.leafdam

import androidx.compose.runtime.saveable.SaverScope
import app.leafdam.ui.ScheduleInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScheduleDraftTest {
    private val today = 20830L // 2027-01-12

    private fun savedAndRestored(draft: ScheduleDraft): ScheduleDraft {
        val saved = assertNotNull(with(ScheduleDraft.Saver) { SaverScope { true }.save(draft) })
        return assertNotNull(ScheduleDraft.Saver.restore(saved))
    }

    @Test
    fun aNewDraftIsEmptyAndUnchanged() {
        val draft = ScheduleDraft(null, null)
        assertNull(draft.interval)
        assertNull(draft.nextDue)
        assertNull(draft.intervalError)
        assertNull(draft.nextDayError)
        assertFalse(draft.changed)
    }

    @Test
    fun aDraftIsChangedWhileItDiffersFromTheSavedSchedule() {
        val draft = ScheduleDraft(7, today + 3)
        assertFalse(draft.changed)
        draft.pickInterval(10)
        assertTrue(draft.changed)
        draft.pickInterval(7)
        assertFalse(draft.changed)
        draft.pickDay(today + 4)
        assertTrue(draft.changed)
        draft.pickDay(today + 3)
        assertFalse(draft.changed)
    }

    @Test
    fun theSavedDayIsReplacedOnlyByAnotherDay() {
        val draft = ScheduleDraft(7, today + 3)
        draft.pickInterval(10)
        assertNull(draft.replacedDue)
        draft.pickDay(today + 4)
        assertEquals(today + 3, draft.replacedDue)
        draft.pickDay(today + 3)
        assertNull(draft.replacedDue)

        val new = ScheduleDraft(null, null)
        new.pickDay(today)
        assertNull(new.replacedDue)
    }

    @Test
    fun anEmptyDraftSaysBothErrorsAndEachPickClearsItsOwn() {
        val intervalFirst = ScheduleDraft(null, null)
        assertNull(intervalFirst.check(today, 365))
        assertEquals("주기를 골라 주세요.", intervalFirst.intervalError)
        assertEquals("다음 날짜를 골라 주세요.", intervalFirst.nextDayError)
        intervalFirst.pickInterval(7)
        assertNull(intervalFirst.intervalError)
        assertEquals("다음 날짜를 골라 주세요.", intervalFirst.nextDayError)

        val dayFirst = ScheduleDraft(null, null)
        assertNull(dayFirst.check(today, 365))
        dayFirst.pickDay(today + 1)
        assertEquals("주기를 골라 주세요.", dayFirst.intervalError)
        assertNull(dayFirst.nextDayError)
        dayFirst.pickInterval(7)
        assertEquals(ScheduleInput(7, today + 1), dayFirst.check(today, 365))
    }

    @Test
    fun aSavedOverdueDayMayStay() {
        val draft = ScheduleDraft(7, today - 2)
        draft.pickInterval(10)
        assertEquals(ScheduleInput(10, today - 2), draft.check(today, 365))
        assertNull(draft.nextDayError)
    }

    @Test
    fun aPickedDayMustBeInRange() {
        val draft = ScheduleDraft(7, today - 2)
        listOf(today - 1, today + 366).forEach { day ->
            draft.pickDay(day)
            assertNull(draft.check(today, 365), "day $day")
            assertNull(draft.intervalError, "day $day")
            assertEquals("달력에서 날짜를 다시 골라 주세요.", draft.nextDayError, "day $day")
        }
        assertEquals(ScheduleInput(7, today + 366), draft.check(today, 1095))
        assertNull(draft.nextDayError)
    }

    @Test
    fun picksComeBackFromSavedStateWithTheSavedScheduleBehindThem() {
        val draft = ScheduleDraft(7, today - 2)
        draft.pickInterval(10)
        draft.pickDay(today + 4)

        val restored = savedAndRestored(draft)
        assertEquals(10, restored.interval)
        assertEquals(today + 4, restored.nextDue)
        assertEquals(today - 2, restored.replacedDue)
        assertTrue(restored.changed)
        restored.pickInterval(7)
        restored.pickDay(today - 2)
        assertFalse(restored.changed)
    }

    @Test
    fun errorsComeBackFromSavedState() {
        val empty = ScheduleDraft(null, null)
        empty.check(today, 365)
        val restored = savedAndRestored(empty)
        assertNull(restored.interval)
        assertNull(restored.nextDue)
        assertFalse(restored.changed)
        assertEquals("주기를 골라 주세요.", restored.intervalError)
        assertEquals("다음 날짜를 골라 주세요.", restored.nextDayError)
    }
}
