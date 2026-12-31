package app.leafdam.ui

import app.leafdam.auth.AuthProblem
import app.leafdam.auth.ServerConfig
import app.leafdam.auth.SignInWay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private const val KEPT = "이 기기의 기록은 그대로예요."

/** The words of the pages that ask an account who it is, as the design has them. */
class ProofTextTest {
    @Test
    fun whatToDoIsSaidWithAnIfUntilTheMethodIsKnown() {
        val again = REAUTH_WORDS.steps
        assertEquals("기존에 쓰던 Google 계정을 골라 주세요. $KEPT", again(SignInWay.Google, true))
        assertEquals("Google로 로그인해 왔다면 기존에 쓰던 Google 계정을 골라 주세요. $KEPT", again(SignInWay.Google, false))
        assertEquals("이 계정의 비밀번호를 다시 입력해 주세요. $KEPT", again(SignInWay.Password, true))
        assertEquals("이메일로 로그인해 왔다면 이 계정의 비밀번호를 입력해 주세요. $KEPT", again(SignInWay.Password, false))
        assertEquals("이 버전에서는 이 계정으로 다시 로그인할 수 없어요.", again(null, true))

        val withdraw = WITHDRAW_WORDS.steps
        assertEquals("인터넷에 연결한 뒤 지금 로그인한 Google 계정을 골라 주세요.", withdraw(SignInWay.Google, true))
        assertEquals("Google로 로그인했다면 지금 로그인한 Google 계정을 골라 주세요.", withdraw(SignInWay.Google, false))
        assertEquals("인터넷에 연결한 뒤 비밀번호를 다시 입력해 주세요.", withdraw(SignInWay.Password, true))
        assertEquals("이메일로 로그인해 왔다면 이 계정의 비밀번호를 입력해 주세요.", withdraw(SignInWay.Password, false))
        assertEquals("이 버전에서는 본인 확인을 할 수 없어요.", withdraw(null, false))

        assertEquals("Google 로그인을 지원하는 잎담에서 다시 시도해 주세요.", noProofHelp(known = true))
        assertEquals("지금은 이 계정을 확인할 방법이 없어요.", noProofHelp(known = false))
    }

    @Test
    fun everyProblemHasItsOwnWordsOnEachPage() {
        fun check(problem: AuthProblem, again: String, withdraw: String) {
            assertEquals(again, REAUTH_WORDS.problem(problem), "$problem")
            assertEquals(withdraw, WITHDRAW_WORDS.problem(problem), "$problem")
        }
        check(
            AuthProblem.WrongCredentials,
            "비밀번호가 맞지 않아요. 다시 입력해 주세요. $KEPT",
            "비밀번호가 맞지 않아 탈퇴하지 않았어요. 다시 입력해 주세요. $KEPT",
        )
        check(AuthProblem.GoogleCanceled, "Google 로그인을 취소했어요. $KEPT", "Google 계정 선택을 취소했어요. 탈퇴하지 않았어요.")
        check(
            AuthProblem.GoogleNoAccount,
            "이 기기에서 쓸 Google 계정이 없어요. 기기에 Google 계정을 추가한 뒤 다시 시도해 주세요.",
            "이 기기에서 쓸 Google 계정이 없어요. 기기에 Google 계정을 추가한 뒤 다시 시도해 주세요. 탈퇴하지 않았어요.",
        )
        check(
            AuthProblem.GoogleFailed,
            "Google로 로그인하지 못했어요. 다시 시도해 주세요. $KEPT",
            "Google 계정을 확인하지 못했어요. 탈퇴하지 않았어요. 다시 시도해 주세요.",
        )
        check(
            AuthProblem.OtherAccount,
            "다른 계정이에요. 전에 쓰던 계정으로 다시 로그인해 주세요. $KEPT",
            "다른 계정이라 탈퇴하지 않았어요. 지금 로그인한 계정으로 다시 확인해 주세요.",
        )
        check(
            AuthProblem.Network,
            "인터넷에 연결하지 못했어요. 연결을 확인한 뒤 다시 시도해 주세요. $KEPT",
            "인터넷에 연결하지 못해 탈퇴하지 않았어요. 연결을 확인한 뒤 다시 시도해 주세요. $KEPT",
        )
        check(AuthProblem.Server, "지금은 로그인할 수 없어요. 잠시 뒤에 다시 시도해 주세요. $KEPT", "지금은 탈퇴할 수 없어요. 잠시 뒤에 다시 시도해 주세요. $KEPT")
        check(AuthProblem.Unknown, "로그인하지 못했어요. 다시 시도해 주세요. $KEPT", "탈퇴하지 못했어요. 다시 시도해 주세요. $KEPT")
        check(AuthProblem.TooManyRequests, "시도가 너무 많았어요. 잠시 뒤에 다시 해 주세요. $KEPT", "시도가 너무 많았어요. 잠시 뒤에 다시 해 주세요. $KEPT")
    }

    @Test
    fun aRequestThatWasCutOffSaysWhatToDoNext() {
        assertEquals("Google 로그인이 중단됐어요. 다시 시도해 주세요. $KEPT", REAUTH_WORDS.interrupted(SignInWay.Google))
        assertEquals("로그인이 중단됐어요. 비밀번호를 다시 입력해 주세요.", REAUTH_WORDS.interrupted(SignInWay.Password))
        assertEquals("Google 계정 확인이 중단됐어요. 탈퇴 상태를 확인한 뒤 다시 시도해 주세요.", WITHDRAW_WORDS.interrupted(SignInWay.Google))
        assertEquals("본인 확인이 중단됐어요. 비밀번호를 다시 입력해 주세요.", WITHDRAW_WORDS.interrupted(SignInWay.Password))
    }

    @Test
    fun askingByMailIsNamedOnlyAfterACheckAndOnlyWhereItIsOpen() {
        val plain = "인터넷에 연결한 뒤 탈퇴 결과를 확인해 주세요."
        assertEquals(plain, withdrawalOpenMessage(checked = false, byMail = false))
        assertEquals(plain, withdrawalOpenMessage(checked = true, byMail = false))
        assertEquals(plain, withdrawalOpenMessage(checked = false, byMail = true))
        assertEquals("결과를 다시 확인하거나 메일로 탈퇴를 요청할 수 있어요.", withdrawalOpenMessage(checked = true, byMail = true))

        val server = "https://x.supabase.co"
        assertNull(ServerConfig(server, "key").withdrawalPage, "closed unless the build opens it")
        assertNull(ServerConfig(server, "key", withdrawalPageUrl = " ").withdrawalPage)
        assertNull(ServerConfig(server, "key", withdrawalPageUrl = "http://example.com/withdraw").withdrawalPage)
        assertEquals("https://example.com/withdraw", ServerConfig(server, "key", withdrawalPageUrl = "https://example.com/withdraw").withdrawalPage)
    }
}
