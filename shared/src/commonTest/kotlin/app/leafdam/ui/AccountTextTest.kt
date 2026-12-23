package app.leafdam.ui

import app.leafdam.auth.AuthProblem
import app.leafdam.auth.ReauthAccount
import app.leafdam.auth.ServerConfig
import app.leafdam.data.ExportOutcome
import app.leafdam.data.RestoreOutcome
import app.leafdam.data.RestoreRefusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountTextTest {
    @Test
    fun credentialsAreCheckedBeforeAnyRequest() {
        assertEquals(CredentialsInput("a@example.com", null, null), parseCredentials("  a@example.com ", "secret"))
        assertEquals(CredentialsInput(null, ERROR_EMAIL, null), parseCredentials("a@example", "secret"))
        assertEquals(CredentialsInput(null, ERROR_EMAIL, null), parseCredentials("", "secret"))
        assertEquals(CredentialsInput("a@example.com", null, ERROR_PASSWORD), parseCredentials("a@example.com", "12345"))
        assertTrue(parseCredentials("a@example.com", "123456").valid)
        assertFalse(parseCredentials("a b@example.com", "123456").valid)
        // The password is taken as typed: spaces count.
        assertTrue(parseCredentials("a@example.com", "  a   ").valid)
    }

    @Test
    fun failuresThatCouldWorryAboutDataSayLocalRecordsStay() {
        val worrying = listOf(
            AuthProblem.WrongCredentials,
            AuthProblem.TooManyRequests,
            AuthProblem.Network,
            AuthProblem.Server,
            AuthProblem.OtherAccount,
            AuthProblem.GoogleCanceled,
            AuthProblem.GoogleFailed,
            AuthProblem.Unknown,
        )
        worrying.forEach { assertTrue(KEPT_LOCAL in authProblemMessage(it, "로그인"), it.name) }
        assertEquals(
            "인터넷에 연결하지 못했어요. 연결을 확인한 뒤 가입해 주세요. 기록은 이 기기에 남아요.",
            authProblemMessage(AuthProblem.Network, "가입"),
        )
        assertEquals(
            "인터넷에 연결하지 못해 탈퇴하지 않았어요. 연결을 확인한 뒤 다시 시도해 주세요. 기록은 이 기기에 남아요.",
            withdrawProblemMessage(AuthProblem.Network, "a@example.com"),
        )
        assertEquals(
            "다른 계정이에요. a@example.com으로 다시 로그인해 주세요. 기록은 이 기기에 남아요.",
            authProblemMessage(AuthProblem.OtherAccount, "로그인", ReauthAccount("u", "a@example.com")),
        )
        assertEquals(
            "로그인이 만료됐어요. a@example.com으로 다시 로그인해 주세요. 기록은 이 기기에 남아요.",
            reauthMessage(ReauthAccount("u", "a@example.com")),
        )
    }

    @Test
    fun signOutWithUnsentChangesSaysHowManyAndWhereTheyStay() {
        assertEquals("미전송 기록 3건이 있어요. 동기화한 뒤 로그아웃해 주세요.", unsentNotice(3))
        assertEquals("기록 1건을 보내지 못해 로그아웃하지 않았어요. 인터넷 연결을 확인해 주세요.", unsentLeftMessage(1))
        assertTrue("이 계정으로 다시 로그인할 때만 전송해요" in NOTE_SIGN_OUT_ANYWAY)
        assertTrue("미전송 기록은 이 기기에 남아요" in NOTE_SIGN_OUT_ANYWAY)
        // Signing out hides the account's records; it never says they are gone or still on screen.
        assertTrue("다시 로그인하면 볼 수 있어요" in MESSAGE_SIGNED_OUT)
        assertEquals("로그아웃했어요. 기록은 이 기기에 남아요. 이 계정으로 다시 로그인하면 볼 수 있어요.", MESSAGE_SIGNED_OUT)
    }

    @Test
    fun exportSaysWhatWasSavedAndWhichPhotosWereLeftOut() {
        assertEquals("식물 2개, 사진 3장을 내보냈어요.", exportMessage(ExportOutcome.Saved(plants = 2, photos = 3, missingPhotos = 0)))
        assertEquals(
            "식물 1개, 사진 1장을 내보냈어요. 이 기기에 없는 사진 2장은 제외했어요.",
            exportMessage(ExportOutcome.Saved(plants = 1, photos = 1, missingPhotos = 2)),
        )
        assertEquals("식물 0개, 사진 0장을 내보냈어요.", exportMessage(ExportOutcome.Saved(0, 0, 0)))
        assertEquals(MESSAGE_EXPORT_FAILED, exportMessage(ExportOutcome.Failed))
        assertEquals("내보내지 못했어요. 기록은 그대로예요. 다시 시도해 주세요.", MESSAGE_EXPORT_FAILED)
        assertTrue("고른 위치에만 저장하며 전송하지 않아요" in NOTE_EXPORT)
    }

    @Test
    fun restoreSaysWhatWasAddedWhatWasKeptAndWhyAFileWasRefused() {
        assertEquals(
            "식물 3개, 사진 2장을 복원했어요.",
            restoreMessage(RestoreOutcome.Restored(plants = 3, photos = 2, added = 17, kept = 0, photosWithoutFile = 0)),
        )
        assertEquals(
            "식물 2개, 사진 0장을 복원했어요. 기존 기록 12건은 유지했어요.",
            restoreMessage(RestoreOutcome.Restored(plants = 2, photos = 0, added = 5, kept = 12, photosWithoutFile = 0)),
        )
        assertEquals(
            "식물 1개, 사진 1장을 복원했어요. 기존 기록 4건은 유지했어요. 파일이 없는 사진 2장은 복원하지 못했어요.",
            restoreMessage(RestoreOutcome.Restored(plants = 1, photos = 1, added = 6, kept = 4, photosWithoutFile = 2)),
        )
        assertEquals(
            "식물 1개, 사진 0장을 복원했어요. 파일이 없는 사진 1장은 복원하지 못했어요.",
            restoreMessage(RestoreOutcome.Restored(plants = 1, photos = 0, added = 3, kept = 0, photosWithoutFile = 1)),
        )
        assertEquals(
            "새로 복원할 기록이 없어 기존 기록을 유지했어요.",
            restoreMessage(RestoreOutcome.Restored(plants = 0, photos = 0, added = 0, kept = 17, photosWithoutFile = 0)),
        )
        assertEquals(
            "새로 복원할 기록이 없어 기존 기록을 유지했어요. 파일이 없는 사진 1장은 복원하지 못했어요.",
            restoreMessage(RestoreOutcome.Restored(plants = 0, photos = 0, added = 0, kept = 16, photosWithoutFile = 1)),
        )
        assertEquals(
            "잎담에서 내보낸 파일이 아니거나 손상된 파일이에요. 아무것도 복원하지 않았어요.",
            restoreMessage(RestoreOutcome.Refused(RestoreRefusal.DAMAGED)),
        )
        assertEquals(
            "이 앱이 읽을 수 없는 버전의 파일이에요. 아무것도 복원하지 않았어요. 앱을 업데이트한 뒤 다시 시도해 주세요.",
            restoreMessage(RestoreOutcome.Refused(RestoreRefusal.UNSUPPORTED_VERSION)),
        )
        assertEquals(
            "다른 계정에서 내보낸 파일이에요. 아무것도 복원하지 않았어요. 내보낸 계정으로 로그인한 뒤 다시 시도해 주세요.",
            restoreMessage(RestoreOutcome.Refused(RestoreRefusal.OTHER_ACCOUNT)),
        )
        assertEquals("복원하지 못했어요. 기록은 그대로예요. 다시 시도해 주세요.", restoreMessage(RestoreOutcome.Refused(RestoreRefusal.FAILED)))
        assertEquals(
            "잎담 ZIP 파일에서 이 계정에 없는 기록과 사진만 복원해요. 기존 기록은 유지하고, 복원한 내용은 서버에도 저장해요.",
            NOTE_RESTORE,
        )
    }

    @Test
    fun blankSettingsTurnAccountsOffAndAMissingGoogleClientHidesGoogle() {
        assertFalse(ServerConfig("", "").remoteEnabled)
        assertFalse(ServerConfig("http://10.0.2.2:54321", "").remoteEnabled)
        assertFalse(ServerConfig("10.0.2.2:54321", "key").remoteEnabled)
        assertTrue(ServerConfig("http://10.0.2.2:54321", "key").remoteEnabled)
        assertFalse(ServerConfig("http://10.0.2.2:54321", "key").googleEnabled)
        assertFalse(ServerConfig("http://10.0.2.2:54321", "key", " ").googleEnabled)
        assertFalse(ServerConfig("", "", "client.apps.googleusercontent.com").googleEnabled)
        assertTrue(ServerConfig("https://x.supabase.co", "key", "client.apps.googleusercontent.com").googleEnabled)
        assertFalse("secret-key" in ServerConfig("https://x.supabase.co", "secret-key").toString())
    }
}
