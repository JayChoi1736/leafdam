package app.leafdam.ui

import app.leafdam.auth.AuthProblem
import app.leafdam.auth.ReauthAccount
import app.leafdam.data.ExportOutcome
import app.leafdam.data.RestoreOutcome
import app.leafdam.data.RestoreRefusal

const val ERROR_EMAIL = "name@example.com 형식으로 입력해 주세요."
const val ERROR_PASSWORD = "비밀번호는 6자 이상이어야 해요."

/** Every failure says local records are untouched (I-5): sign-in never deletes them. */
const val KEPT_LOCAL = "기록은 이 기기에 남아요."

/** After sign-out the account's records are hidden, not deleted (CF-5, docs/account-partition.md). */
const val MESSAGE_SIGNED_OUT = "로그아웃했어요. 기록은 이 기기에 남아요. 이 계정으로 다시 로그인하면 볼 수 있어요."
const val MESSAGE_ACCOUNT_OFFLINE = "로그인 상태를 확인할 수 없어요. 기록은 계속 이 기기에 저장돼요."

/** Under "그래도 로그아웃" (CF-5): where the unsent records stay and where they never go. */
const val NOTE_SIGN_OUT_ANYWAY =
    "로그아웃해도 미전송 기록은 이 기기에 남아요. 이 계정으로 다시 로그인할 때만 전송해요."

/** Under "로그인하지 않고 계속 쓰기": the expired account's records are hidden until it signs in again. */
const val NOTE_CONTINUE_SIGNED_OUT = "이 계정의 기록은 이 기기에 남고, 다시 로그인하면 보여요."

/** CF-5: shown before signing out while [count] changes of the account wait to be sent. */
fun unsentNotice(count: Int) = "미전송 기록 ${count}건이 있어요. 동기화한 뒤 로그아웃해 주세요."

/** "동기화 후 로그아웃" could not send everything; the account stays signed in. */
fun unsentLeftMessage(count: Int) = "기록 ${count}건을 보내지 못해 로그아웃하지 않았어요. 인터넷 연결을 확인해 주세요."

/** Matches the server minimum (supabase/config.toml `minimum_password_length`). */
const val MIN_PASSWORD_LENGTH = 6

private val EMAIL = Regex("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")

data class CredentialsInput(val email: String?, val emailError: String?, val passwordError: String?) {
    val valid: Boolean get() = email != null && passwordError == null
}

/** Trims the email; the password is taken as typed. */
fun parseCredentials(email: String, password: String): CredentialsInput {
    val trimmed = email.trim()
    val emailOk = EMAIL.matches(trimmed)
    return CredentialsInput(
        email = trimmed.takeIf { emailOk },
        emailError = if (emailOk) null else ERROR_EMAIL,
        passwordError = if (password.length >= MIN_PASSWORD_LENGTH) null else ERROR_PASSWORD,
    )
}

fun confirmationSentMessage(email: String) = "${email}으로 확인 메일을 보냈어요. 확인 링크를 누른 뒤 로그인해 주세요."

fun reauthMessage(account: ReauthAccount) =
    "로그인이 만료됐어요. ${account.email?.let { "${it}으로" } ?: "같은 계정으로"} 다시 로그인해 주세요. $KEPT_LOCAL"

/** TW-2: the server deleted the account (here or on another device); its records are gone from this device too. */
fun deletedMessage(account: ReauthAccount) =
    "계정을 삭제했어요. ${account.email ?: "이 계정"}의 기록과 사진을 서버와 이 기기에서 지웠어요."

/** Under the deletion notice while storage would not delete a photo file of the account (ACC-08). */
const val MESSAGE_DELETED_FILES_LEFT =
    "이 기기의 사진을 모두 지우지 못했어요. 계정 기록은 보이지 않아요. 확인을 다시 누르거나 앱을 다시 열면 삭제를 재시도해요."

/** Above the re-authentication of "계정 탈퇴" (docs/withdrawal.md): what goes, at once and for good. */
const val WITHDRAW_WARNING =
    "탈퇴하면 이 계정의 식물, 물주기 기록, 성장 기록과 사진을 서버와 이 기기에서 바로 지워요. " +
        "다른 기기의 미전송 기록도 업로드하지 않고 지워요. 되돌릴 수 없어요."

const val WITHDRAW_REAUTH = "인터넷에 연결한 뒤 비밀번호를 다시 입력해 주세요."
const val WITHDRAW_REAUTH_GOOGLE =
    "인터넷에 연결한 뒤 비밀번호를 다시 입력해 주세요. Google로 로그인했다면 Google 계정을 다시 골라 주세요."

/** Why "계정 탈퇴" did not go through; nothing was deleted, here or on the server. */
fun withdrawProblemMessage(problem: AuthProblem, email: String?): String = when (problem) {
    AuthProblem.OtherAccount -> "다른 계정을 골라 탈퇴하지 않았어요. ${email ?: "지금 로그인한 계정"}을 골라 주세요."
    else -> authProblemMessage(problem, "탈퇴")
}

/** Under "기록 내보내기" (docs/export-format.md): what goes into the file and that it goes nowhere else. */
const val NOTE_EXPORT = "식물, 일정, 물주기·비료·분갈이 이력, 성장 기록과 사진을 ZIP으로 저장해요. 고른 위치에만 저장하며 전송하지 않아요."
const val MESSAGE_EXPORT_FAILED = "내보내지 못했어요. 기록은 그대로예요. 다시 시도해 주세요."

/** What the account screen says after an export. */
fun exportMessage(outcome: ExportOutcome): String = when (outcome) {
    is ExportOutcome.Saved -> "식물 ${outcome.plants}개, 사진 ${outcome.photos}장을 내보냈어요." +
        if (outcome.missingPhotos > 0) " 이 기기에 없는 사진 ${outcome.missingPhotos}장은 제외했어요." else ""
    ExportOutcome.Failed -> MESSAGE_EXPORT_FAILED
}

/** Under "기록 복원" (docs/export-format.md): what a restore adds and what it leaves. */
const val NOTE_RESTORE = "잎담 ZIP 파일에서 이 계정에 없는 기록과 사진만 복원해요. 기존 기록은 유지하고, 복원한 내용은 서버에도 저장해요."

/** What the account screen says after a restore. */
fun restoreMessage(outcome: RestoreOutcome): String = when (outcome) {
    is RestoreOutcome.Restored -> {
        val missing = if (outcome.photosWithoutFile > 0) " 파일이 없는 사진 ${outcome.photosWithoutFile}장은 복원하지 못했어요." else ""
        if (outcome.added > 0) {
            "식물 ${outcome.plants}개, 사진 ${outcome.photos}장을 복원했어요." +
                (if (outcome.kept > 0) " 기존 기록 ${outcome.kept}건은 유지했어요." else "") + missing
        } else {
            "새로 복원할 기록이 없어 기존 기록을 유지했어요.$missing"
        }
    }
    is RestoreOutcome.Refused -> when (outcome.reason) {
        RestoreRefusal.DAMAGED -> "잎담에서 내보낸 파일이 아니거나 손상된 파일이에요. 아무것도 복원하지 않았어요."
        RestoreRefusal.UNSUPPORTED_VERSION -> "이 앱이 읽을 수 없는 버전의 파일이에요. 아무것도 복원하지 않았어요. 앱을 업데이트한 뒤 다시 시도해 주세요."
        RestoreRefusal.OTHER_ACCOUNT -> "다른 계정에서 내보낸 파일이에요. 아무것도 복원하지 않았어요. 내보낸 계정으로 로그인한 뒤 다시 시도해 주세요."
        RestoreRefusal.FAILED -> "복원하지 못했어요. 기록은 그대로예요. 다시 시도해 주세요."
    }
}

/** [action]: "로그인" or "가입". */
fun authProblemMessage(problem: AuthProblem, action: String, expected: ReauthAccount? = null): String = when (problem) {
    AuthProblem.WrongCredentials -> "이메일 또는 비밀번호가 맞지 않아요. 다시 입력해 주세요. $KEPT_LOCAL"
    AuthProblem.EmailNotConfirmed -> "이메일 확인이 아직 끝나지 않았어요. 받은 메일의 확인 링크를 누른 다음 다시 로그인해 주세요."
    AuthProblem.AlreadyRegistered -> "이미 가입한 이메일이에요. 로그인해 주세요."
    AuthProblem.WeakPassword -> "비밀번호가 너무 쉬워요. 더 길고 예측하기 어렵게 정해 주세요."
    AuthProblem.TooManyRequests -> "요청이 너무 많아요. 잠시 뒤에 다시 시도해 주세요. $KEPT_LOCAL"
    // A withdrawal must say it did not happen, not tell the user to go and withdraw.
    AuthProblem.Network -> if (action == "탈퇴") {
        "인터넷에 연결하지 못해 탈퇴하지 않았어요. 연결을 확인한 뒤 다시 시도해 주세요. $KEPT_LOCAL"
    } else {
        "인터넷에 연결하지 못했어요. 연결을 확인한 뒤 ${action}해 주세요. $KEPT_LOCAL"
    }
    AuthProblem.Server -> "서버 문제로 ${action}하지 못했어요. 잠시 뒤에 다시 시도해 주세요. $KEPT_LOCAL"
    AuthProblem.OtherAccount ->
        "다른 계정이에요. ${expected?.email?.let { "${it}으로" } ?: "로그인이 만료된 계정으로"} 다시 로그인해 주세요. $KEPT_LOCAL"
    AuthProblem.GoogleCanceled -> "Google 로그인을 취소했어요. $KEPT_LOCAL"
    AuthProblem.GoogleNoAccount -> "이 기기에 쓸 수 있는 Google 계정이 없어요. 계정을 추가하거나 이메일로 로그인해 주세요."
    AuthProblem.GoogleFailed -> "Google 로그인을 하지 못했어요. 다시 시도해 주세요. $KEPT_LOCAL"
    AuthProblem.Unknown -> "${action}하지 못했어요. 다시 시도해 주세요. $KEPT_LOCAL"
}
