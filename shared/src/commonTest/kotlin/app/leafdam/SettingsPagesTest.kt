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
        assertEquals("아직 보내지 않은 기록 3건", syncLine(SyncOverview(unsent = 3, checks = emptyList())))
        assertEquals("보내지 못한 기록 1건", syncLine(SyncOverview(unsent = 1, checks = listOf(refused))))
        assertEquals("보내지 못한 기록 1건 · 보낼 기록 2건", syncLine(SyncOverview(unsent = 3, checks = listOf(refused))))
        assertEquals("확인이 필요한 기록 2건", syncLine(SyncOverview(unsent = 3, checks = listOf(pick, refused))))
    }

    /** The server's refusals are sent again by nothing, so they are never among what goes out by itself. */
    @Test
    fun theSyncPageTellsWhatGoesOutByItselfFromWhatWasRefused() {
        val waits = SyncOverview(unsent = 2, checks = emptyList())
        assertEquals("아직 보내지 않은 기록이 2건 있어요" to "이 기기에 저장했어요. 인터넷에 연결되면 자동으로 보내요.", syncSummary(waits))

        val refusedOnly = SyncOverview(unsent = 1, checks = listOf(refused))
        assertEquals(
            "보내지 못한 기록이 1건 있어요" to "자동으로 다시 보내지 않아요. 아래에서 식물을 눌러 이유를 확인해 주세요.",
            syncSummary(refusedOnly),
        )

        val both = SyncOverview(unsent = 5, checks = listOf(refused, refused.copy(plantId = 3, stuck = 2)))
        assertEquals(
            "보내지 못한 기록이 3건 있어요" to "자동으로 다시 보내지 않아요. 아래에서 식물을 눌러 이유를 확인해 주세요. " +
                "아직 보내지 않은 기록 2건은 인터넷에 연결되면 자동으로 보내요.",
            syncSummary(both),
        )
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

    /** Lines cut to fit a page of text are put together again, short ones stay, and what heads a section is told apart. */
    @Test
    fun aLicenceTextIsPutBackIntoSectionsWithItsShortLinesKept() {
        val text = """
            |   Copyright 2026 Someone
            |   https://example.com
            |
            |   Licensed under the Apache License, Version 2.0 (the "License"); you may
            |   not use this file except in compliance.
            |
            |
            |-----------------------------------------------------------
            |SIL OPEN FONT LICENSE
            |-----------------------------------------------------------
            |
            |   2. Grant of Copyright License. Subject to the terms and conditions of
            |      this License, each Contributor grants You a license.
            |
            |PERMISSION & CONDITIONS
            |Permission is hereby granted, free of charge.
        """.trimMargin()
        assertEquals(
            listOf(
                LicensePart.Body("Copyright 2026 Someone\nhttps://example.com"),
                LicensePart.Body("Licensed under the Apache License, Version 2.0 (the \"License\"); you may not use this file except in compliance."),
                LicensePart.Rule,
                LicensePart.Heading("SIL OPEN FONT LICENSE"),
                LicensePart.Rule,
                LicensePart.Heading("2. Grant of Copyright License."),
                LicensePart.Body("Subject to the terms and conditions of this License, each Contributor grants You a license."),
                LicensePart.Heading("PERMISSION & CONDITIONS"),
                LicensePart.Body("Permission is hereby granted, free of charge."),
            ),
            licensePartsOf(text),
        )
    }
}
