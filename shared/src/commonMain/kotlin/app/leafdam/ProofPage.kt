package app.leafdam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import app.leafdam.auth.AuthProblem
import app.leafdam.auth.ReauthAccount
import app.leafdam.auth.SignInWay
import app.leafdam.auth.proofOf
import app.leafdam.design.ActionButton
import app.leafdam.design.AppCard
import app.leafdam.design.ButtonStyle
import app.leafdam.design.LabeledField
import app.leafdam.design.Lead
import app.leafdam.design.MainActionBar
import app.leafdam.design.Notice
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.Spacing
import app.leafdam.design.screenReaderOn
import app.leafdam.design.scrolledTo
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_info
import app.leafdam.ui.NO_EMAIL
import app.leafdam.ui.ProofWords
import app.leafdam.ui.noProofHelp
import app.leafdam.ui.passwordProblem

/**
 * Asks [account] who it is, in the one way it signs in with (docs/auth-client.md): its Google
 * account, or its password in the page's only field. With both, or while that is not known, it
 * starts with Google and has a button to the other way. It opens without the keyboard, and with no
 * way at all it says so. Changing the way empties what was typed and answered.
 *
 * [prove] gets the password, or null for Google, and answers what went wrong. It runs in [requests]
 * under [tagOf] its way. A password is judged here first, so a short one asks nobody; the answer to
 * a wrong one stands at its field. [forGood]: what follows cannot be undone, so the keyboard's key only
 * closes the keyboard, and no password stays in the field for a second try.
 * [locked] while something else holds the page.
 *
 * [dock] draws the main button for the way, or for none; `submit` starts [prove].
 */
@Composable
internal fun ProofPage(
    words: ProofWords,
    tag: String,
    account: ReauthAccount,
    google: Boolean,
    requests: Requests,
    tagOf: (SignInWay) -> String,
    prove: suspend (password: String?) -> AuthProblem?,
    onBack: () -> Unit,
    dock: @Composable (way: SignInWay?, main: Modifier, submit: () -> Unit) -> Unit,
    forGood: Boolean = false,
    locked: Boolean = false,
    warning: String? = null,
    above: @Composable () -> Unit = {},
    below: @Composable (way: SignInWay?) -> Unit = {},
) {
    val proof = proofOf(account.methods, account.email, google)
    var chosen by rememberSaveable(account.userId) { mutableStateOf<SignInWay?>(null) }
    val way = chosen.takeIf { it in proof.ways } ?: proof.ways.firstOrNull()
    var password by remember(account.userId, way) { mutableStateOf("") } // never saved into instance state
    var passwordError by rememberSaveable(account.userId, way) { mutableStateOf<String?>(null) }
    var refusal by remember(account.userId, way) { mutableStateOf<Answer?>(null) }
    var answer by rememberSaveable(account.userId, way, stateSaver = Answer.Saver) { mutableStateOf<Answer?>(null) }
    val waits = locked || requests.busy
    val field = remember { FocusRequester() }
    val main = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val spoken = screenReaderOn()
    var switched by remember { mutableStateOf(false) }
    LaunchedEffect(way) {
        if (!switched) return@LaunchedEffect
        switched = false
        // A screen reader follows the focus. By touch the button must not take it: it would show a ring nobody asked for.
        if (way == SignInWay.Password) field.requestFocus() else if (spoken) main.requestFocus()
    }
    LaunchedEffect(requests.interrupted) {
        if (way == null || requests.interrupted != tagOf(way)) return@LaunchedEffect
        requests.forgetInterrupted()
        if (locked) return@LaunchedEffect // it went on without this page
        val text = words.interrupted(way)
        if (way == SignInWay.Password) passwordError = text else answer = Answer(text)
    }

    fun submit() {
        if (way == null || waits) return
        val typed = password.takeIf { way == SignInWay.Password }
        passwordError = typed?.let(::passwordProblem)
        if (passwordError != null) {
            field.requestFocus()
            return
        }
        focusManager.clearFocus()
        answer = null
        refusal = null
        if (forGood) password = ""
        requests.run(tagOf(way)) {
            val problem = prove(typed) ?: return@run
            val said = Answer(words.problem(problem), failed = problem != AuthProblem.GoogleCanceled)
            if (typed != null && problem == AuthProblem.WrongCredentials) {
                passwordError = said.text
                refusal = said
            } else {
                answer = said
            }
        }
    }

    val mainButton = Modifier.fillMaxWidth().then(if (spoken) Modifier.focusRequester(main).focusProperties { canFocus = true } else Modifier)
    ScreenScaffold(
        words.bar,
        onBack,
        bottomBar = { MainActionBar { Column(it, Arrangement.spacedBy(Spacing.xs)) { dock(way, mainButton, ::submit) } } },
    ) {
        Lead(words.title, words.steps(way, proof.known), supportingTag = tag, email = account.email ?: NO_EMAIL, wholeEmail = true)
        above()
        if (warning != null) Notice(warning, Res.drawable.leafdam_ic_info, textTag = "$tag-warning", problem = true)
        if (way == null) Notice(noProofHelp(proof.known), Res.drawable.leafdam_ic_info, textTag = "no-proof")
        answer?.let { AnswerNotice(it, "account-message") }
        if (way == SignInWay.Password) {
            AppCard(Modifier.scrolledTo(refusal, toLowerEdge = true)) {
                LabeledField(
                    "비밀번호", password, "account-password", passwordError, onImeAction = if (forGood) null else ::submit,
                    password = true, autofill = ContentType.Password, enabled = !waits, focus = field,
                ) { typed ->
                    passwordError = passwordError.takeIf { passwordProblem(typed) != null }
                    password = typed
                }
            }
        }
        if (proof.ways.size > 1) {
            val other = proof.ways.first { it != way }
            ActionButton(
                if (other == SignInWay.Password) "비밀번호로 확인 방식 바꾸기" else "Google 계정으로 확인 방식 바꾸기",
                "change-way",
                Modifier.fillMaxWidth(),
                ButtonStyle.Outlined,
                enabled = !waits,
            ) {
                focusManager.clearFocus()
                chosen = other
                switched = true
            }
        }
        below(way)
    }
}
