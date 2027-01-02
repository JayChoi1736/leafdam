package app.leafdam.ui

import app.leafdam.auth.AuthProblem
import app.leafdam.auth.SignInWay

/**
 * The words of a page that asks an account who it is (ProofPage.kt). They say what the account has
 * only when that is known, and otherwise ask for it with an "if".
 */
internal class ProofWords(
    val bar: String,
    val title: String,
    /** What to do; without a way, that this app cannot ask. */
    val steps: (way: SignInWay?, known: Boolean) -> String,
    val problem: (AuthProblem) -> String,
    /** The activity ended before the answer came. */
    val interrupted: (SignInWay) -> String,
)

/** Signing in again after the session ended (ACC-02). */
internal val REAUTH_WORDS = ProofWords(
    "다시 로그인",
    TITLE_REAUTH,
    steps = { way, known ->
        when (way) {
            SignInWay.Google -> "${if (known) "" else "Google로 로그인해 왔다면 "}기존에 쓰던 Google 계정을 골라 주세요. $KEPT_LOCAL"
            SignInWay.Password ->
                if (known) "이 계정의 비밀번호를 다시 입력해 주세요. $KEPT_LOCAL" else "$IF_BY_EMAIL $KEPT_LOCAL"
            null -> "이 버전에서는 이 계정으로 다시 로그인할 수 없어요."
        }
    },
    problem = { problem ->
        if (problem == AuthProblem.WrongCredentials) "비밀번호가 맞지 않아요. 다시 입력해 주세요. $KEPT_LOCAL" else authProblemMessage(problem, "로그인")
    },
    interrupted = { way -> if (way == SignInWay.Google) GOOGLE_INTERRUPTED else interruptedMessage("로그인") },
)

/** The re-authentication of "계정 탈퇴" (docs/withdrawal.md). Whatever went wrong here, nothing was deleted. */
internal val WITHDRAW_WORDS = ProofWords(
    "계정 탈퇴",
    "본인인지 확인할게요",
    steps = { way, known ->
        when (way) {
            SignInWay.Google -> "${if (known) "인터넷에 연결한 뒤" else "Google로 로그인했다면"} 지금 로그인한 Google 계정을 골라 주세요."
            SignInWay.Password -> if (known) "인터넷에 연결한 뒤 비밀번호를 다시 입력해 주세요." else IF_BY_EMAIL
            null -> "이 버전에서는 본인 확인을 할 수 없어요."
        }
    },
    problem = { problem ->
        when (problem) {
            AuthProblem.WrongCredentials -> "비밀번호가 맞지 않아 탈퇴하지 않았어요. 다시 입력해 주세요. $KEPT_LOCAL"
            AuthProblem.OtherAccount -> "다른 계정이라 탈퇴하지 않았어요. 지금 로그인한 계정으로 다시 확인해 주세요."
            AuthProblem.Network -> "인터넷에 연결하지 못해 탈퇴하지 않았어요. 연결을 확인한 뒤 다시 시도해 주세요. $KEPT_LOCAL"
            AuthProblem.GoogleCanceled -> "Google 계정 선택을 취소했어요. 탈퇴하지 않았어요."
            AuthProblem.GoogleNoAccount -> "${authProblemMessage(problem, "탈퇴")} 탈퇴하지 않았어요."
            AuthProblem.GoogleFailed -> "Google 계정을 확인하지 못했어요. 탈퇴하지 않았어요. 다시 시도해 주세요."
            else -> authProblemMessage(problem, "탈퇴")
        }
    },
    interrupted = { way ->
        if (way == SignInWay.Google) "Google 계정 확인이 중단됐어요. 탈퇴 상태를 확인한 뒤 다시 시도해 주세요." else interruptedMessage("본인 확인")
    },
)

private const val IF_BY_EMAIL = "이메일로 로그인해 왔다면 이 계정의 비밀번호를 입력해 주세요."

/** Under a page that has no way to ask. [known]: the account signs in with Google, which this app is built without. */
internal fun noProofHelp(known: Boolean) =
    if (known) "Google 로그인을 지원하는 잎담에서 다시 시도해 주세요." else "지금은 이 계정을 확인할 방법이 없어요."

internal const val WITHDRAW_AT_ONCE = "확인하면 이 계정의 기록과 사진이 바로 지워지고 되돌릴 수 없어요."
internal const val WITHDRAW_STOPPED = "본인 확인을 중단했어요. 탈퇴 요청을 보내지 않았어요."

/** While the server has not said whether the account was deleted (docs/withdrawal.md). */
internal const val TITLE_WITHDRAWAL_OPEN = "탈퇴 결과를 아직 확인하지 못했어요."
internal const val TITLE_WITHDRAWAL_CHECKING = "탈퇴 결과를 확인하고 있어요."
internal const val WITHDRAWAL_CHECKING = "삭제를 다시 요청하지 않아요."

internal fun withdrawalOpenMessage(checked: Boolean, byMail: Boolean) =
    if (checked && byMail) "결과를 다시 확인하거나 메일로 탈퇴를 요청할 수 있어요." else "인터넷에 연결한 뒤 탈퇴 결과를 확인해 주세요."

/** The same on the account page, in place of the way to a new withdrawal. */
internal const val TITLE_WITHDRAWAL_TO_CHECK = "탈퇴 결과 확인이 필요해요."
internal const val WITHDRAWAL_TO_CHECK = "앱에서 삭제를 다시 요청하지 않아요. 탈퇴 결과를 확인해 주세요."

internal const val WITHDRAW_BY_MAIL = "메일을 보내도 탈퇴가 완료되지는 않아요. 비밀번호, 인증 코드, 로그인 정보는 보내지 마세요."
internal const val WITHDRAW_BY_MAIL_CLOSED = "지금은 메일로 탈퇴를 요청할 수 없어요."
internal const val WITHDRAW_PAGE_FAILED = "탈퇴 요청 페이지를 열지 못했어요. 인터넷과 브라우저를 확인한 뒤 다시 열어 주세요."

/** The server refused before it deleted anything. */
internal const val TITLE_NOT_WITHDRAWN = "계정을 탈퇴하지 않았어요."
internal const val NOT_WITHDRAWN = "탈퇴하려면 삭제 안내를 다시 읽고 본인 확인을 해 주세요."
