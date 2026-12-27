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
            "인터넷에 연결하지 못했어요. 연결을 확인한 뒤 다시 가입해 주세요. 이 기기의 기록은 그대로예요.",
            authProblemMessage(AuthProblem.Network, "가입"),
        )
        assertEquals(
            "인터넷에 연결하지 못해 탈퇴하지 않았어요. 연결을 확인한 뒤 다시 시도해 주세요. 이 기기의 기록은 그대로예요.",
            withdrawProblemMessage(AuthProblem.Network),
        )
        assertEquals(
            "다른 계정이에요. 전에 쓰던 계정으로 다시 로그인해 주세요. 이 기기의 기록은 그대로예요.",
            authProblemMessage(AuthProblem.OtherAccount, "로그인"),
        )
        assertEquals("다시 로그인해 주세요", TITLE_REAUTH)
        assertEquals("이 계정으로 로그인하면 돼요. 이 기기의 기록은 그대로예요.", reauthMessage(ReauthAccount("u", "a@example.com")), "under its address")
        assertEquals("기존에 쓰던 계정으로 로그인하면 돼요. 이 기기의 기록은 그대로예요.", reauthMessage(ReauthAccount("u", null)))
        assertEquals("로그인이 중단됐어요. 비밀번호를 다시 입력해 주세요.", interruptedMessage("로그인"))
    }

    @Test
    fun signOutWithUnsentChangesSaysHowManyAndWhereTheyStay() {
        assertEquals("아직 보내지 않은 기록이 3건 있어요", unsentNotice(3))
        assertEquals("기록 1건을 보내지 못해 로그아웃하지 않았어요. 인터넷 연결을 확인하고 다시 시도해 주세요.", unsentLeftMessage(1))
        for (note in listOf(NOTE_SIGN_OUT_ANYWAY, NOTE_UNSENT_STAYS)) {
            assertTrue("이 계정으로 다시 로그인할 때만 보내고, 다른 계정으로는 보내지 않아요" in note)
            assertTrue("보내지 않은 기록은 이 기기에 남아요" in note)
        }
        assertEquals("확인이 필요한 기록 1건이 있어 아직 로그아웃하지 않았어요. 남길 내용을 먼저 골라 주세요.", conflictsLeftMessage(1))
        assertFalse("먼저 보내고" in NOTE_UNSENT_STAYS, "records that wait for a pick cannot be sent first")
        // Signing out hides the account's records; it never says they are gone or still on screen.
        assertEquals("로그아웃했어요", TITLE_SIGNED_OUT)
        assertEquals("기록을 보내고 로그아웃했어요", TITLE_SENT_AND_SIGNED_OUT)
        assertEquals("이 계정의 기록은 이 기기에 남아요. 같은 계정으로 다시 로그인하면 볼 수 있어요.", MESSAGE_SIGNED_OUT)
    }

    @Test
    fun withdrawalNamesEverythingThatGoesAndThatItIsForGood() {
        assertEquals("이 계정을 탈퇴할까요?", WITHDRAW_QUESTION)
        for (part in listOf("식물", "물주기·비료·분갈이 일정과 기록", "성장 기록과 사진", "서버와 이 기기", "다른 기기에서 아직 보내지 않은 기록", "되돌릴 수 없어요")) {
            assertTrue(part in WITHDRAW_WARNING, part)
        }
    }

    @Test
    fun exportSaysWhatWasSavedAndWhichPhotosWereLeftOut() {
        val saved = "백업 파일을 저장했어요"
        assertEquals(
            BackupResult(saved, "식물 2개와 사진 3장이 들어 있어요.", done = true),
            exportResult(ExportOutcome.Saved(plants = 2, photos = 3, missingPhotos = 0)),
        )
        assertEquals(
            BackupResult(saved, "식물 1개와 사진 1장이 들어 있어요. 이 기기에 없는 사진 2장은 담지 못했어요.", done = true),
            exportResult(ExportOutcome.Saved(plants = 1, photos = 1, missingPhotos = 2)),
        )
        assertEquals(BackupResult(saved, "식물 1개가 들어 있어요.", done = true), exportResult(ExportOutcome.Saved(1, 0, 0)))
        assertEquals(BackupResult(saved, "아직 담을 식물이 없어 빈 파일이에요.", done = true), exportResult(ExportOutcome.Saved(0, 0, 0)))
        assertEquals(
            BackupResult("백업 파일을 저장하지 못했어요", "기록은 그대로예요. 다시 시도해 주세요.", done = false),
            exportResult(ExportOutcome.Failed),
        )
        assertTrue("고른 위치에만 저장하고 다른 곳으로 보내지 않아요" in NOTE_EXPORT)
    }

    @Test
    fun restoreSaysWhatWasAddedWhatWasKeptAndWhyAFileWasRefused() {
        val restored = "기록을 복원했어요"
        assertEquals(
            BackupResult(restored, "식물 3개와 사진 2장을 더했어요.", done = true),
            restoreResult(RestoreOutcome.Restored(plants = 3, photos = 2, added = 17, kept = 0, photosWithoutFile = 0)),
        )
        assertEquals(
            BackupResult(restored, "식물 2개를 더했어요. 이미 있는 기록 12건은 그대로 뒀어요.", done = true),
            restoreResult(RestoreOutcome.Restored(plants = 2, photos = 0, added = 5, kept = 12, photosWithoutFile = 0)),
        )
        assertEquals(
            BackupResult(restored, "사진 2장을 더했어요. 이미 있는 기록 12건은 그대로 뒀어요.", done = true),
            restoreResult(RestoreOutcome.Restored(plants = 0, photos = 2, added = 4, kept = 12, photosWithoutFile = 0)),
        )
        assertEquals(
            BackupResult(restored, "기록 3건을 더했어요. 이미 있는 기록 12건은 그대로 뒀어요.", done = true),
            restoreResult(RestoreOutcome.Restored(plants = 0, photos = 0, added = 3, kept = 12, photosWithoutFile = 0)),
        )
        assertEquals("되살릴지 골라야 하는 식물이 1개 있어요.", reviveNotice(1))
        assertEquals(
            BackupResult(
                restored,
                "식물 1개와 사진 1장을 더했어요. 이미 있는 기록 4건은 그대로 뒀어요. 백업 파일에 빠진 사진 2장은 복원하지 못했어요.",
                done = true,
            ),
            restoreResult(RestoreOutcome.Restored(plants = 1, photos = 1, added = 6, kept = 4, photosWithoutFile = 2)),
        )
        assertEquals(
            BackupResult(restored, "식물 1개를 더했어요. 백업 파일에 빠진 사진 1장은 복원하지 못했어요.", done = true),
            restoreResult(RestoreOutcome.Restored(plants = 1, photos = 0, added = 3, kept = 0, photosWithoutFile = 1)),
        )
        val nothingNew = "새로 더할 기록이 없어요"
        assertEquals(
            BackupResult(nothingNew, "기존 기록은 그대로예요.", done = true),
            restoreResult(RestoreOutcome.Restored(plants = 0, photos = 0, added = 0, kept = 17, photosWithoutFile = 0)),
        )
        assertEquals(
            BackupResult(nothingNew, "기존 기록은 그대로예요. 백업 파일에 빠진 사진 1장은 복원하지 못했어요.", done = true),
            restoreResult(RestoreOutcome.Restored(plants = 0, photos = 0, added = 0, kept = 16, photosWithoutFile = 1)),
        )
        val refused = mapOf(
            RestoreRefusal.DAMAGED to
                ("백업 파일을 읽을 수 없어요" to "잎담 백업 파일이 아니거나 읽을 수 없는 파일이에요. 아무것도 복원하지 않았어요."),
            RestoreRefusal.UNSUPPORTED_VERSION to
                ("이 버전에서는 열 수 없어요" to "이 버전의 잎담에서는 파일을 읽을 수 없어요. 아무것도 복원하지 않았어요. 앱을 업데이트한 뒤 다시 시도해 주세요."),
            RestoreRefusal.OTHER_ACCOUNT to
                ("다른 계정의 백업 파일이에요" to "아무것도 복원하지 않았어요. 백업을 만든 계정으로 로그인한 뒤 다시 시도해 주세요."),
            RestoreRefusal.FAILED to ("복원하지 못했어요" to "기록은 그대로예요. 다시 시도해 주세요."),
        )
        assertEquals(RestoreRefusal.entries.toSet(), refused.keys)
        refused.forEach { (reason, said) ->
            assertEquals(BackupResult(said.first, said.second, done = false), restoreResult(RestoreOutcome.Refused(reason)))
        }
        assertEquals(
            "잎담 백업 파일에서 이 계정에 없는 기록과 사진만 더해요. 이미 있는 기록은 바꾸지 않아요. 더한 내용은 이 계정의 서버에도 저장해요.",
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

    @Test
    fun joiningIsOfferedWithGoogleOrWhenTheBuildTurnsEmailSignUpOn() {
        val server = "https://x.supabase.co"
        val client = "client.apps.googleusercontent.com"
        assertFalse(ServerConfig(server, "key").emailSignUp)
        for (id in listOf("", client)) {
            for (setting in listOf(false, true)) assertFalse(ServerConfig("", "", id, setting).canJoin, "no server: $id $setting")
        }
        assertFalse(ServerConfig(server, "key").canJoin)
        assertTrue(ServerConfig(server, "key", emailSignUp = true).canJoin)
        assertTrue(ServerConfig(server, "key", client).canJoin)
        assertTrue(ServerConfig(server, "key", client, emailSignUp = true).canJoin)
        assertFalse("secret-key" in ServerConfig(server, "secret-key", client, emailSignUp = true).toString())
        assertEquals("로그인 또는 가입", signInEntry(true))
        assertEquals("로그인", signInEntry(false))
    }
}
