package app.leafdam.ui

import app.leafdam.data.SyncState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyncTextTest {
    @Test
    fun everyStateSaysTheRecordIsKeptOnThisDevice() {
        assertEquals("동기화 대기 · 이 기기에 저장됨", syncLabel(SyncState.WAITING))
        assertEquals("동기화 실패 · 이 기기에 저장됨, 자동으로 다시 보내요", syncLabel(SyncState.FAILED))
        assertEquals("동기화 충돌 · 다른 기기에서 바뀐 기록이라 보내지 않았어요", syncLabel(SyncState.CONFLICT))
        SyncState.entries.forEach { assertTrue(syncLabel(it).startsWith("동기화 "), it.name) }
    }
}
