package app.leafdam.ui

import app.leafdam.data.SyncState

/**
 * The line under a record that has not reached the server (docs/sync-push.md). Every state says the
 * record is kept on this device; nothing is lost while it waits (SYNC-02).
 */
fun syncLabel(state: SyncState): String = when (state) {
    SyncState.WAITING -> "동기화 대기 · 이 기기에 저장됨"
    SyncState.FAILED -> "동기화 실패 · 이 기기에 저장됨, 자동으로 다시 보내요"
    SyncState.CONFLICT -> "동기화 충돌 · 다른 기기에서 바뀐 기록이라 보내지 않았어요"
}
