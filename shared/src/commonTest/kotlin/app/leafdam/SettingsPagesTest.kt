package app.leafdam

import app.leafdam.data.SyncStateRow
import app.leafdam.data.SyncStatuses
import app.leafdam.data.SyncTable
import app.leafdam.ui.RecordKind
import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsPagesTest {
    private val pick = PlantCheck(plantId = 1, name = "몬스테라", conflicts = 2, stuck = 0, stuckIn = emptySet())
    private val refused = PlantCheck(plantId = 2, name = "스투키", conflicts = 0, stuck = 1, stuckIn = setOf(SyncTable.PHOTOS))

    @Test
    fun theSyncRowSaysWhatNeedsTheUserBeforeWhatOnlyWaits() {
        assertEquals("보낼 기록이 없어요", syncLine(SyncOverview(unsent = 0, checks = emptyList())))
        assertEquals("아직 보내지 않은 기록 3건", syncLine(SyncOverview(unsent = 3, checks = listOf(refused))))
        assertEquals("보내지 못한 기록 1건", syncLine(SyncOverview(unsent = 1, checks = listOf(refused))))
        assertEquals("확인이 필요한 기록 2건", syncLine(SyncOverview(unsent = 3, checks = listOf(pick, refused))))
    }

    /** What nothing sends again by itself is the user's to look at: a conflict of a record is a pick instead, a waiting one goes out. */
    @Test
    fun refusedRecordsAndPhotosAnotherDeviceWasFirstWithAreStuck() {
        fun row(table: SyncTable, localId: String, plantId: Long, state: String) = SyncStateRow(plantId, table.stored, localId, state)
        val statuses = SyncStatuses(
            listOf(
                row(SyncTable.PHOTOS, "p-1", 1, "conflict"),
                row(SyncTable.PHOTOS, "p-2", 1, "rejected"),
                row(SyncTable.PHOTOS, "p-3", 1, "waiting"),
                row(SyncTable.GROWTH_RECORDS, "g-1", 1, "rejected"),
                row(SyncTable.GROWTH_RECORDS, "g-1", 1, "rejected"),
                row(SyncTable.PLANTS, "2", 2, "conflict"),
                row(SyncTable.PHOTOS, "p-4", 3, "failed"),
            ),
        )
        assertEquals(listOf(3, 0, 0), listOf(1L, 2L, 3L).map(statuses::stuckOfPlant))
        assertEquals(setOf(SyncTable.PHOTOS, SyncTable.GROWTH_RECORDS), statuses.stuckTablesOfPlant(1))
        assertEquals(emptySet(), statuses.stuckTablesOfPlant(2))
    }

    /** The plant's own page says why the plant or a schedule was refused; a record's reason stands with the record in the history. */
    @Test
    fun aPlantToCheckOpensWhereTheReasonStands() {
        fun opened(vararg stuckIn: SyncTable) = refused.copy(stuckIn = stuckIn.toSet()).opens
        assertEquals(Screen.Conflicts(1), pick.opens)
        assertEquals(Screen.Conflicts(1), pick.copy(stuck = 1, stuckIn = setOf(SyncTable.PLANTS)).opens)
        assertEquals(Screen.PlantDetail(2), opened(SyncTable.PLANTS))
        assertEquals(Screen.PlantDetail(2), opened(SyncTable.REPOTTING_SCHEDULES, SyncTable.CARE_EVENTS))
        assertEquals(Screen.History(2), opened(SyncTable.CARE_EVENTS))
        assertEquals(Screen.History(2), opened(SyncTable.CARE_COMPLETIONS, SyncTable.PHOTOS))
        assertEquals(Screen.History(2, RecordKind.GROWTH), opened(SyncTable.GROWTH_RECORDS, SyncTable.PHOTOS))
    }

    /** Nothing is said about the records until they were counted: an unread count is not "nothing to send". */
    @Test
    fun theSyncRowClaimsNothingWithoutACount() {
        assertEquals("다른 기기와 기록을 맞춰요", syncLine(null))
        assertEquals("다른 기기와 기록을 맞춰요", syncLine(SyncOverview(unsent = null, checks = listOf(pick))))
    }

    @Test
    fun aLicenceTextIsPutBackIntoParagraphsWithItsShortLinesKept() {
        val text = """
            |   Copyright 2026 Someone
            |   https://example.com
            |
            |   Licensed under the Apache License, Version 2.0 (the "License"); you may
            |   not use this file except in compliance.
            |
            |
            |   END
            |
        """.trimMargin()
        assertEquals(
            listOf(
                "Copyright 2026 Someone\nhttps://example.com",
                "Licensed under the Apache License, Version 2.0 (the \"License\"); you may not use this file except in compliance.",
                "END",
            ),
            paragraphsOf(text),
        )
    }
}
