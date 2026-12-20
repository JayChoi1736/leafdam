package app.leafdam.ui

import app.leafdam.data.PhotoRefusal
import app.leafdam.data.PhotoSyncStatus
import app.leafdam.data.SyncState

/**
 * The line under a record that has not reached the server (docs/sync-push.md). Every state says the
 * record is kept on this device; nothing is lost while it waits (SYNC-02).
 */
fun syncLabel(state: SyncState): String = when (state) {
    SyncState.WAITING -> "동기화 대기 · 이 기기에 저장됨"
    SyncState.FAILED -> "동기화 실패 · 이 기기에 저장됨, 자동으로 다시 보내요"
    SyncState.CONFLICT -> "동기화 충돌 · 다른 기기에서 바뀐 기록이라 보내지 않았어요"
    SyncState.REJECTED -> "동기화 실패 · 서버가 받지 않았어요. 이 기기에 저장됨"
}

/**
 * The line under a photo that has not reached the server (docs/photo-storage.md, P-4). It is
 * separate from its record's line: the record's text goes on its own way whatever the photo does
 * (P-1). A refused photo says why and is not tried again until the user asks.
 */
fun photoSyncLabel(status: PhotoSyncStatus): String = when (status.state) {
    SyncState.WAITING -> "업로드 대기 · 사진은 이 기기에 저장됨"
    SyncState.FAILED -> "업로드 실패 · 연결되면 자동으로 다시 올려요"
    SyncState.CONFLICT -> "업로드 충돌 · 다른 기기에서 바뀐 사진이라 올리지 않았어요"
    SyncState.REJECTED -> when (status.refusal) {
        PhotoRefusal.TOO_LARGE -> "업로드 실패 · 사진이 너무 커서 올릴 수 없어요(최대 20MB)"
        PhotoRefusal.NOT_AN_IMAGE -> "업로드 실패 · 올릴 수 없는 사진 형식이에요"
        PhotoRefusal.FILE_MISSING -> "업로드 실패 · 이 기기에서 사진 파일을 찾을 수 없어요"
        null -> "업로드 실패 · 서버가 사진을 받지 않았어요"
    }
}

/** Whether the user can ask for another try now: after a failure or a refusal, not while it waits or conflicts. */
fun photoRetryable(status: PhotoSyncStatus): Boolean = status.state == SyncState.FAILED || status.state == SyncState.REJECTED
