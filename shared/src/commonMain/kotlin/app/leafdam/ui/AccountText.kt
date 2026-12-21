package app.leafdam.ui

import app.leafdam.auth.AuthProblem
import app.leafdam.auth.ReauthAccount
import app.leafdam.data.ExportOutcome
import app.leafdam.data.RestoreOutcome
import app.leafdam.data.RestoreRefusal

const val ERROR_EMAIL = "이메일 주소를 확인해 주세요. 예: name@example.com"
const val ERROR_PASSWORD = "비밀번호는 6자 이상이어야 해요."

/** Every failure says local records are untouched (I-5): sign-in never deletes them. */
const val KEPT_LOCAL = "이 기기의 기록은 그대로 있어요."

/** After sign-out the account's records are hidden, not deleted (CF-5, docs/account-partition.md). */
const val MESSAGE_SIGNED_OUT = "로그아웃했어요. 이 계정의 기록은 이 기기에 남아 있고, 다시 로그인하면 보여요."
const val MESSAGE_ACCOUNT_OFFLINE = "서버에 연결하지 못해 로그인 상태를 확인하지 못했어요. 기록은 이 기기에 계속 저장돼요."

/** Under "그래도 로그아웃" (CF-5): where the unsent records stay and where they never go. */
const val NOTE_SIGN_OUT_ANYWAY =
    "그래도 로그아웃하면 보내지 못한 기록은 이 기기의 이 계정 칸에 남고, 이 계정으로 다시 로그인하면 보내요. 다른 계정으로는 보내지 않아요."

/** Under "로그인하지 않고 계속 쓰기": the expired account's records are hidden until it signs in again. */
const val NOTE_CONTINUE_SIGNED_OUT = "이 계정의 기록은 이 기기에 남고, 다시 로그인하면 보여요."

/** CF-5: shown before signing out while [count] changes of the account wait to be sent. */
fun unsentNotice(count: Int) = "아직 서버에 저장되지 않은 기록 ${count}건이 있어요. 동기화한 다음 로그아웃해 주세요."

/** "동기화 후 로그아웃" could not send everything; the account stays signed in. */
fun unsentLeftMessage(count: Int) = "기록 ${count}건을 아직 보내지 못해 로그아웃하지 않았어요. 인터넷 연결을 확인하고 다시 시도해 주세요."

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

fun confirmationSentMessage(email: String) = "확인 메일을 $email 주소로 보냈어요. 메일의 확인 링크를 누른 다음 로그인해 주세요."

fun reauthMessage(account: ReauthAccount) =
    "로그인이 만료됐어요. $KEPT_LOCAL ${account.email ?: "같은"} 계정으로 다시 로그인해 주세요."

/** TW-2: the server deleted the account (here or on another device); its records are gone from this device too. */
fun deletedMessage(account: ReauthAccount) =
    "계정이 삭제되었습니다. ${account.email ?: "이 계정"}의 기록과 사진은 서버와 이 기기에서 모두 지웠어요."

/** Under the deletion notice while storage would not delete a photo file of the account (ACC-08). */
const val MESSAGE_DELETED_FILES_LEFT =
    "이 기기의 사진 파일을 아직 다 지우지 못했어요. 이 계정의 기록은 보이지 않게 두었다가, 확인을 다시 누르거나 앱을 다시 열면 다시 지워요."

/** Above the re-authentication of "계정 탈퇴" (docs/withdrawal.md): what goes, at once and for good. */
const val WITHDRAW_WARNING =
    "탈퇴하면 이 계정의 식물, 물주기 기록, 성장 기록과 사진이 서버와 이 기기에서 바로 지워지고 되돌릴 수 없어요. " +
        "다른 기기에서 아직 보내지 않은 기록도 서버에 올라가지 않고 지워져요."

const val WITHDRAW_REAUTH = "본인 확인을 위해 비밀번호를 다시 입력해 주세요. 인터넷에 연결되어 있어야 해요."
const val WITHDRAW_REAUTH_GOOGLE =
    "본인 확인을 위해 비밀번호를 다시 입력하거나, Google로 로그인한 계정이면 Google 계정을 다시 선택해 주세요. 인터넷에 연결되어 있어야 해요."

/** Why "계정 탈퇴" did not go through; nothing was deleted, here or on the server. */
fun withdrawProblemMessage(problem: AuthProblem, email: String?): String = when (problem) {
    AuthProblem.OtherAccount -> "다른 계정이에요. 탈퇴하지 않았어요. ${email ?: "지금 로그인한"} 계정으로 확인해 주세요."
    else -> authProblemMessage(problem, "탈퇴")
}

/** Under "기록 내보내기" (docs/export-format.md): what goes into the file and that it goes nowhere else. */
const val NOTE_EXPORT = "식물, 일정, 물주기·비료·분갈이 이력, 성장 기록과 사진을 ZIP 파일 하나로 저장해요. 고른 위치에만 저장하고 어디로도 보내지 않아요."
const val MESSAGE_EXPORT_FAILED = "내보내지 못했어요. 기록은 그대로예요. 다시 시도해 주세요."

/** What the account screen says after an export. */
fun exportMessage(outcome: ExportOutcome): String = when (outcome) {
    is ExportOutcome.Saved -> "기록을 내보냈어요. 식물 ${outcome.plants}개, 사진 ${outcome.photos}장." +
        if (outcome.missingPhotos > 0) " 이 기기에 파일이 없는 사진 ${outcome.missingPhotos}장은 빠졌어요." else ""
    ExportOutcome.Failed -> MESSAGE_EXPORT_FAILED
}

/** Under "기록 복원하기" (docs/export-format.md): what a restore adds and what it leaves. */
const val NOTE_RESTORE = "잎담에서 내보낸 ZIP 파일을 골라 이 계정의 기록과 사진을 되살려요. 이미 있는 기록은 바꾸지 않고 없는 기록만 더해요. 더한 기록은 이 계정의 서버에도 올라가요."

/** What the account screen says after a restore. */
fun restoreMessage(outcome: RestoreOutcome): String = when (outcome) {
    is RestoreOutcome.Restored -> {
        val missing = if (outcome.photosWithoutFile > 0) " 파일이 없는 사진 ${outcome.photosWithoutFile}장은 복원하지 못했어요." else ""
        if (outcome.added > 0) {
            "기록을 복원했어요. 식물 ${outcome.plants}개, 사진 ${outcome.photos}장." +
                (if (outcome.kept > 0) " 이미 있는 기록 ${outcome.kept}개는 그대로 두었어요." else "") + missing
        } else {
            "새로 복원할 기록이 없어요. 바꾼 것이 없어요.$missing"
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
    AuthProblem.WrongCredentials -> "이메일 또는 비밀번호가 맞지 않아요. $KEPT_LOCAL 다시 입력해 주세요."
    AuthProblem.EmailNotConfirmed -> "이메일 확인이 아직 끝나지 않았어요. 받은 메일의 확인 링크를 누른 다음 다시 로그인해 주세요."
    AuthProblem.AlreadyRegistered -> "이미 가입한 이메일이에요. 로그인해 주세요."
    AuthProblem.WeakPassword -> "비밀번호가 너무 쉬워요. 더 길고 예측하기 어렵게 정해 주세요."
    AuthProblem.TooManyRequests -> "요청이 너무 많아요. $KEPT_LOCAL 잠시 뒤에 다시 시도해 주세요."
    AuthProblem.Network -> "인터넷에 연결되지 않아 ${action}하지 못했어요. $KEPT_LOCAL 연결을 확인하고 다시 시도해 주세요."
    AuthProblem.Server -> "서버 문제로 ${action}하지 못했어요. $KEPT_LOCAL 잠시 뒤에 다시 시도해 주세요."
    AuthProblem.OtherAccount ->
        "다른 계정이에요. $KEPT_LOCAL ${expected?.email ?: "로그인이 만료된"} 계정으로 다시 로그인해 주세요."
    AuthProblem.GoogleCanceled -> "Google 로그인을 취소했어요. $KEPT_LOCAL"
    AuthProblem.GoogleNoAccount -> "이 기기에 쓸 수 있는 Google 계정이 없어요. 계정을 추가하거나 이메일로 로그인해 주세요."
    AuthProblem.GoogleFailed -> "Google 로그인을 하지 못했어요. $KEPT_LOCAL 다시 시도해 주세요."
    AuthProblem.Unknown -> "${action}하지 못했어요. $KEPT_LOCAL 다시 시도해 주세요."
}
