package app.leafdam

import androidx.compose.runtime.saveable.SaverScope
import app.leafdam.design.Snack
import app.leafdam.design.Undo
import app.leafdam.design.snackSaver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SnackSaverTest {
    private var now = 1_000_000L
    private val saver = snackSaver { now }

    private fun save(snack: Snack?): Any? = with(saver) { SaverScope { true }.save(snack) }

    @Test
    fun aMessageComesBackAfterARotationWithItsUndo() {
        val saved = assertNotNull(save(Snack("물주기를 완료했어요.", Undo(Undo.Kind.WATERING, "w-1"), aboutRecords = true, now)))
        now += 2_000
        val snack = assertNotNull(saver.restore(saved))
        assertEquals("물주기를 완료했어요.", snack.text)
        assertEquals(Undo(Undo.Kind.WATERING, "w-1"), snack.undo)
        assertEquals(true, snack.aboutRecords)
    }

    @Test
    fun aMessageOfAnAppStoppedLongAgoDoesNotComeBack() {
        val saved = assertNotNull(save(Snack("저장했어요.", undo = null, aboutRecords = false, now)))
        assertNull(assertNotNull(saver.restore(saved)).undo)
        now += 60_001
        assertNull(saver.restore(saved))
    }
}
