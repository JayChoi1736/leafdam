package app.leafdam.ui

import app.leafdam.auth.AuthProblem
import app.leafdam.auth.ReauthAccount
import app.leafdam.data.ExportOutcome
import app.leafdam.data.RestoreOutcome
import app.leafdam.data.RestoreRefusal

const val ERROR_EMAIL = "이메일 주소를 확인해 주세요. name@example.com처럼 입력해요."
const val ERROR_PASSWORD = "비밀번호를 6자 이상 입력해 주세요."

const val NO_EMAIL = "이메일 없는 계정"

/** Every failure says local records are untouched (I-5): sign-in never deletes them. */
const val KEPT_LOCAL = "이 기기의 기록은 그대로예요."

/** After sign-out the account's records are hidden, not deleted (CF-5, docs/account-partition.md). */
const val TITLE_SIGNED_OUT = "로그아웃했어요"
const val MESSAGE_SIGNED_OUT = "이 계정의 기록은 이 기기에 남아요. 같은 계정으로 다시 로그인하면 볼 수 있어요."
const val MESSAGE_ACCOUNT_OFFLINE = "지금은 로그인 상태를 확인할 수 없어요. 기록은 계속 이 기기에 저장돼요."

/** Under the question before signing out (CF-5): what can be done, where the unsent records stay and where they never go. */
const val NOTE_SIGN_OUT_ANYWAY =
    "기록을 먼저 보내고 로그아웃할 수 있어요. 그래도 로그아웃하면 보내지 않은 기록은 이 기기에 남아요. " +
        "이 계정으로 다시 로그인할 때만 보내고, 다른 계정으로는 보내지 않아요."

/** Above "로그인 없이 계속 쓰기": the expired account's records are hidden until it signs in again. */
const val NOTE_CONTINUE_SIGNED_OUT = "이 계정의 기록은 이 기기에 남아요. 같은 계정으로 다시 로그인하면 볼 수 있어요."

/** CF-5: asked before signing out while [count] changes of the account wait to be sent. */
fun unsentNotice(count: Int) = "아직 보내지 않은 기록이 ${count}건 있어요"

/** "기록을 보내고 로그아웃" could not send everything; the account stays signed in. */
fun unsentLeftMessage(count: Int) = "기록 ${count}건을 보내지 못해 로그아웃하지 않았어요. 인터넷 연결을 확인하고 다시 시도해 주세요."

/** Matches the server minimum (supabase/config.toml `minimum_password_length`). */
const val MIN_PASSWORD_LENGTH = 6

private val EMAIL = Regex("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")

data class CredentialsInput(val email: String?, val emailError: String?, val passwordError: String?) {
    val valid: Boolean get() = email != null && passwordError == null
}

/** What is wrong with [email] as it is typed, or null; spaces around it do not count. */
fun emailProblem(email: String): String? = if (EMAIL.matches(email.trim())) null else ERROR_EMAIL

/** What is wrong with [password] as it is typed, or null; spaces count. */
fun passwordProblem(password: String): String? = if (password.length >= MIN_PASSWORD_LENGTH) null else ERROR_PASSWORD

/** Trims the email; the password is taken as typed. */
fun parseCredentials(email: String, password: String): CredentialsInput {
    val emailError = emailProblem(email)
    return CredentialsInput(email.trim().takeIf { emailError == null }, emailError, passwordProblem(password))
}

const val TITLE_CONFIRMATION_SENT = "확인 메일을 보냈어요"

fun confirmationSentMessage(email: String) = "${email}에서 메일을 열고 확인 링크를 누른 뒤 로그인해 주세요."

const val TITLE_REAUTH = "다시 로그인해 주세요"

fun reauthMessage(account: ReauthAccount) = "기존에 쓰던 ${account.email ?: "계정"}으로 로그인하면 돼요. $KEPT_LOCAL"

const val TITLE_DELETED = "계정을 삭제했어요"

/** TW-2: the server deleted the account (here or on another device); its records are gone from this device too. */
fun deletedMessage(account: ReauthAccount) = "${account.email ?: "이 계정"}의 기록과 사진을 서버와 이 기기에서 지웠어요."

/** In place of [deletedMessage] while storage would not delete a photo file of the account (ACC-08). */
const val MESSAGE_DELETED_FILES_LEFT =
    "계정은 삭제했지만 이 기기의 사진을 모두 지우지는 못했어요. 이 계정의 기록은 보이지 않아요. " +
        "확인을 다시 누르거나 앱을 다시 열면 남은 사진을 다시 지워요."

fun withdrawQuestion(email: String?) = "${email?.let { "$it " }.orEmpty()}계정을 탈퇴할까요?"

/** Asked before the re-authentication of "계정 탈퇴" (docs/withdrawal.md): what goes, at once and for good. */
const val WITHDRAW_WARNING =
    "탈퇴하면 이 계정의 식물, 물주기·비료·분갈이 일정과 기록, 성장 기록과 사진이 서버와 이 기기에서 바로 지워져요. " +
        "다른 기기에서 아직 보내지 않은 기록도 서버에 올라가지 않고 지워져요. 되돌릴 수 없어요."

const val WITHDRAW_REAUTH = "인터넷에 연결한 뒤 비밀번호를 다시 입력해 주세요."
const val WITHDRAW_REAUTH_GOOGLE =
    "인터넷에 연결한 뒤 비밀번호를 다시 입력해 주세요. Google로 로그인했다면 같은 Google 계정을 골라 주세요."

/** Why "계정 탈퇴" did not go through; nothing was deleted, here or on the server. */
fun withdrawProblemMessage(problem: AuthProblem, email: String?): String = when (problem) {
    AuthProblem.WrongCredentials -> "비밀번호가 맞지 않아 탈퇴하지 않았어요. 다시 입력해 주세요. $KEPT_LOCAL"
    AuthProblem.OtherAccount -> "다른 계정이라 탈퇴하지 않았어요. 지금 로그인한 ${email ?: "계정"}을 골라 주세요."
    AuthProblem.Network -> "인터넷에 연결하지 못해 탈퇴하지 않았어요. 연결을 확인한 뒤 다시 시도해 주세요. $KEPT_LOCAL"
    else -> authProblemMessage(problem, "탈퇴")
}

/** Under "백업 파일 저장" (docs/export-format.md): what goes into the file and that it goes nowhere else. */
const val NOTE_EXPORT =
    "식물, 물주기·비료·분갈이 일정과 기록, 성장 기록과 사진을 파일 하나로 저장해요. 고른 위치에만 저장하고 다른 곳으로 보내지 않아요."

/** Asked before a file is picked for a restore (docs/export-format.md): what it adds and what it leaves. */
const val NOTE_RESTORE = "잎담 백업 파일에서 이 계정에 없는 기록과 사진만 더해요. 이미 있는 기록은 바꾸지 않아요. 더한 내용은 이 계정의 서버에도 저장해요."

/** How a backup or a restore ended. [done] is false when it could not be carried out. */
data class BackupResult(val title: String, val text: String, val done: Boolean)

fun exportResult(outcome: ExportOutcome): BackupResult = when (outcome) {
    is ExportOutcome.Saved -> BackupResult(
        "백업 파일을 저장했어요",
        "식물 ${outcome.plants}개와 사진 ${outcome.photos}장이 들어 있어요." +
            if (outcome.missingPhotos > 0) " 이 기기에 없는 사진 ${outcome.missingPhotos}장은 담지 못했어요." else "",
        done = true,
    )
    ExportOutcome.Failed -> BackupResult("백업 파일을 저장하지 못했어요", "기록은 그대로예요. 다시 시도해 주세요.", done = false)
}

private const val NOTHING_RESTORED = "아무것도 복원하지 않았어요."

fun restoreResult(outcome: RestoreOutcome): BackupResult = when (outcome) {
    is RestoreOutcome.Restored -> {
        val missing = if (outcome.photosWithoutFile > 0) " 백업 파일에 빠진 사진 ${outcome.photosWithoutFile}장은 복원하지 못했어요." else ""
        if (outcome.added > 0) {
            val kept = if (outcome.kept > 0) " 이미 있는 기록 ${outcome.kept}건은 그대로 뒀어요." else ""
            BackupResult("기록을 복원했어요", "식물 ${outcome.plants}개와 사진 ${outcome.photos}장을 더했어요.$kept$missing", done = true)
        } else {
            BackupResult("새로 더할 기록이 없어요", "기존 기록은 그대로예요.$missing", done = true)
        }
    }
    is RestoreOutcome.Refused -> when (outcome.reason) {
        RestoreRefusal.DAMAGED ->
            BackupResult("백업 파일을 읽을 수 없어요", "잎담 백업 파일이 아니거나 읽을 수 없는 파일이에요. $NOTHING_RESTORED", done = false)
        RestoreRefusal.UNSUPPORTED_VERSION ->
            BackupResult("이 버전에서는 열 수 없어요", "이 버전의 잎담에서는 파일을 읽을 수 없어요. $NOTHING_RESTORED 앱을 업데이트한 뒤 다시 시도해 주세요.", done = false)
        RestoreRefusal.OTHER_ACCOUNT ->
            BackupResult("다른 계정의 백업 파일이에요", "$NOTHING_RESTORED 백업을 만든 계정으로 로그인한 뒤 다시 시도해 주세요.", done = false)
        RestoreRefusal.FAILED -> BackupResult("복원하지 못했어요", "기록은 그대로예요. 다시 시도해 주세요.", done = false)
    }
}

/** [action]: "로그인", "가입", "Google 로그인" or "탈퇴". */
fun authProblemMessage(problem: AuthProblem, action: String, expected: ReauthAccount? = null): String = when (problem) {
    AuthProblem.WrongCredentials -> "이메일이나 비밀번호가 맞지 않아요. 다시 입력해 주세요. $KEPT_LOCAL"
    AuthProblem.EmailNotConfirmed -> "아직 이메일을 확인하지 않았어요. 받은 메일의 확인 링크를 누른 뒤 다시 로그인해 주세요."
    AuthProblem.AlreadyRegistered -> "이미 가입한 이메일이에요. 로그인해 주세요."
    AuthProblem.WeakPassword -> "더 길고 맞히기 어려운 비밀번호로 바꿔 주세요."
    AuthProblem.TooManyRequests -> "시도가 너무 많았어요. 잠시 뒤에 다시 해 주세요. $KEPT_LOCAL"
    AuthProblem.Network -> "인터넷에 연결하지 못했어요. 연결을 확인한 뒤 다시 ${action}해 주세요. $KEPT_LOCAL"
    AuthProblem.Server -> "지금은 ${action}할 수 없어요. 잠시 뒤에 다시 시도해 주세요. $KEPT_LOCAL"
    AuthProblem.OtherAccount -> "다른 계정이에요. 전에 쓰던 ${expected?.email ?: "계정"}으로 다시 로그인해 주세요. $KEPT_LOCAL"
    AuthProblem.GoogleCanceled -> "Google 로그인을 취소했어요. $KEPT_LOCAL"
    AuthProblem.GoogleNoAccount -> "이 기기에서 쓸 Google 계정이 없어요. 계정을 추가하거나 이메일로 로그인해 주세요."
    AuthProblem.GoogleFailed -> "Google로 로그인하지 못했어요. 다시 시도해 주세요. $KEPT_LOCAL"
    AuthProblem.Unknown -> "${action}하지 못했어요. 다시 시도해 주세요. $KEPT_LOCAL"
}
