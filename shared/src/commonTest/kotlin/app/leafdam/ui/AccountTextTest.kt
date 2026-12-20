package app.leafdam.ui

import app.leafdam.auth.AuthProblem
import app.leafdam.auth.ReauthAccount
import app.leafdam.auth.ServerConfig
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
            "인터넷에 연결되지 않아 가입하지 못했어요. 이 기기의 기록은 그대로 있어요. 연결을 확인하고 다시 시도해 주세요.",
            authProblemMessage(AuthProblem.Network, "가입"),
        )
        assertEquals(
            "다른 계정이에요. 이 기기의 기록은 그대로 있어요. a@example.com 계정으로 다시 로그인해 주세요.",
            authProblemMessage(AuthProblem.OtherAccount, "로그인", ReauthAccount("u", "a@example.com")),
        )
        assertEquals(
            "로그인이 만료됐어요. 이 기기의 기록은 그대로 있어요. a@example.com 계정으로 다시 로그인해 주세요.",
            reauthMessage(ReauthAccount("u", "a@example.com")),
        )
    }

    @Test
    fun signOutWithUnsentChangesSaysHowManyAndWhereTheyStay() {
        assertEquals("아직 서버에 저장되지 않은 기록 3건이 있어요. 동기화한 다음 로그아웃해 주세요.", unsentNotice(3))
        assertEquals("기록 1건을 아직 보내지 못해 로그아웃하지 않았어요. 인터넷 연결을 확인하고 다시 시도해 주세요.", unsentLeftMessage(1))
        assertTrue("이 계정으로 다시 로그인하면 보내요" in NOTE_SIGN_OUT_ANYWAY)
        assertTrue("다른 계정으로는 보내지 않아요" in NOTE_SIGN_OUT_ANYWAY)
        // Signing out hides the account's records; it never says they are gone or still on screen.
        assertTrue("다시 로그인하면 보여요" in MESSAGE_SIGNED_OUT)
        assertFalse(KEPT_LOCAL in MESSAGE_SIGNED_OUT)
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
