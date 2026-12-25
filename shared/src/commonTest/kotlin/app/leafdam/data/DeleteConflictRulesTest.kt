package app.leafdam.data

import app.leafdam.Today
import app.leafdam.data.DeleteConflictKind.CHANGED_DELETED_PLANT
import app.leafdam.data.DeleteConflictKind.CHANGED_DELETED_RECORD
import app.leafdam.data.DeleteConflictKind.DELETED_CHANGED_PLANT
import app.leafdam.data.DeleteConflictKind.DELETED_CHANGED_RECORD
import app.leafdam.ui.deleteChoiceEffect
import app.leafdam.ui.deleteChoiceLabel
import app.leafdam.ui.deleteChoiceQuestion
import app.leafdam.ui.deleteConflictSides
import app.leafdam.ui.deleteConflictText
import app.leafdam.ui.deleteConflictTitle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.datetime.TimeZone

/** Which conflict answers are a deletion against a change (CF-2, CF-3; docs/sync-conflicts.md), and what the screen says. */
class DeleteConflictRulesTest {
    private val live = """{"id": "r", "server_version": 2, "deleted_at": null}"""
    private val tombstone = """{"id": "r", "server_version": 2, "deleted_at": "2027-01-12T00:00:00+00:00"}"""
    private val deadPlant = """{"id": "p", "server_version": 3, "deleted_at": "2027-01-12T00:00:00+00:00"}"""

    private fun answer(row: String?, plant: String? = null, children: String? = null) = buildString {
        append("""{"status": "conflict", "server_version": 2, "row": ${row ?: "null"}""")
        plant?.let { append(""", "plant": $it""") }
        children?.let { append(""", "children": $it""") }
        append("}")
    }

    @Test
    fun aChangeThatMetATombstoneIsSync07AndADeletionThatMetAChangeIsSync08() {
        assertEquals(CHANGED_DELETED_RECORD, deleteConflictKind("care_events", "upsert", answer(tombstone)))
        assertEquals(DELETED_CHANGED_RECORD, deleteConflictKind("care_events", "delete", answer(live)))
        assertEquals(CHANGED_DELETED_RECORD, deleteConflictKind("growth_records", "upsert", answer(tombstone)))
    }

    @Test
    fun anythingUnderADeletedPlantIsAboutThePlantWhateverTheRecord() {
        assertEquals(CHANGED_DELETED_PLANT, deleteConflictKind("care_events", "upsert", answer(null, deadPlant)), "a new record")
        assertEquals(CHANGED_DELETED_PLANT, deleteConflictKind("watering_schedules", "upsert", answer(tombstone, deadPlant)))
        assertEquals(CHANGED_DELETED_PLANT, deleteConflictKind("care_events", "delete", answer(live, deadPlant)))
        assertEquals(CHANGED_DELETED_PLANT, deleteConflictKind("plants", "upsert", answer(deadPlant)), "a change of the plant itself")
    }

    @Test
    fun aPlantDeletionThatMetAChangeIsTheDeletingDevicesToPick() {
        val children = """{"watering_schedules": [], "care_events": [$live], "growth_records": []}"""
        assertEquals(DELETED_CHANGED_PLANT, deleteConflictKind("plants", "delete", answer(live, children = children)))
    }

    @Test
    fun editConflictsBothDeletedAndUnreadableAnswersAreNotDeletionConflicts() {
        assertNull(deleteConflictKind("care_events", "upsert", answer(live)), "CF-1")
        assertNull(deleteConflictKind("plants", "upsert", answer(live)), "CF-1")
        assertNull(deleteConflictKind("care_events", "delete", answer(tombstone)), "both deleted: settled before it is a conflict")
        assertNull(deleteConflictKind("plants", "delete", answer(tombstone)))
        assertNull(deleteConflictKind("care_events", "upsert", answer(null)), "no row and no plant")
        assertNull(deleteConflictKind("care_events", "upsert", "not json"))
    }

    @Test
    fun everyKindSaysWhatHappenedAndWhatEachPickDoes() {
        for (kind in DeleteConflictKind.entries) {
            assertTrue(deleteConflictTitle(kind).isNotBlank())
            assertTrue(deleteConflictText(kind).isNotBlank())
            assertTrue(DeleteChoice.entries.map { deleteChoiceEffect(kind, it) }.distinct().size == 2, kind.name)
        }
        assertEquals("삭제 유지" to "수정한 내용으로 되살리기", labels(CHANGED_DELETED_RECORD))
        assertEquals("식물 삭제 유지" to "식물 되살리기", labels(CHANGED_DELETED_PLANT))
        assertEquals("그래도 삭제" to "삭제 취소", labels(DELETED_CHANGED_RECORD))
        assertEquals("그래도 삭제" to "삭제 취소", labels(DELETED_CHANGED_PLANT))
    }

    @Test
    fun theDeletedSideSaysSoTheOtherShowsWhatIsLeftAndADeletionAsksWithWhatIsLost() {
        val today = Today(20_830, TimeZone.of("Asia/Seoul"))
        val note = RecordValues.GrowthValues(20_830, "새 잎이 한 장 나왔어요.")
        fun conflict(kind: DeleteConflictKind, values: RecordValues?, records: Int) = DeleteConflict(kind, 1, "몬스테라", values, records, emptyList())
        fun sides(conflict: DeleteConflict) = deleteConflictSides(conflict, today).let { (mine, theirs) -> mine.last().value to theirs.last().value }

        assertEquals("새 잎이 한 장 나왔어요." to "삭제됨", sides(conflict(CHANGED_DELETED_RECORD, note, 1)))
        assertEquals("삭제 대기" to "새 잎이 한 장 나왔어요.", sides(conflict(DELETED_CHANGED_RECORD, note, 1)))
        assertEquals("기록 3건" to "삭제됨", sides(conflict(CHANGED_DELETED_PLANT, null, 3)))
        assertEquals("식물 정보" to "삭제됨", sides(conflict(CHANGED_DELETED_PLANT, null, 0)), "only the plant itself was changed here")
        assertEquals("삭제 대기" to "4건", sides(conflict(DELETED_CHANGED_PLANT, null, 4)))

        assertEquals(
            "몬스테라의 성장 기록을 지울까요?" to "이 기록과 연결된 사진이 모든 기기에서 지워져요. 식물과 다른 기록은 남아요. 되돌릴 수 없어요.",
            deleteChoiceQuestion(conflict(CHANGED_DELETED_RECORD, note, 1)),
        )
        assertEquals(
            "몬스테라의 물주기 일정을 지울까요?" to "이 물주기 일정이 모든 기기에서 지워져요. 식물과 다른 기록은 남아요. 되돌릴 수 없어요.",
            deleteChoiceQuestion(conflict(DELETED_CHANGED_RECORD, RecordValues.ScheduleValues(7, 20_830), 1)),
        )
        assertEquals(
            "“몬스테라” 삭제할까요?" to "식물과 일정, 돌봄 기록, 성장 기록과 사진이 모든 기기에서 지워져요. 되돌릴 수 없어요.",
            deleteChoiceQuestion(conflict(DELETED_CHANGED_PLANT, null, 4)),
        )
    }

    private fun labels(kind: DeleteConflictKind) = deleteChoiceLabel(kind, DeleteChoice.DELETE) to deleteChoiceLabel(kind, DeleteChoice.KEEP)
}
