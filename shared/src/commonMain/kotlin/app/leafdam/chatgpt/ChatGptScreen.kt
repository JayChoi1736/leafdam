package app.leafdam.chatgpt

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import app.leafdam.Action
import app.leafdam.ActionButton
import app.leafdam.AppText
import app.leafdam.BackButton
import app.leafdam.ButtonStyle
import app.leafdam.InlineConfirmation
import app.leafdam.Navigator
import app.leafdam.ScreenColumn
import app.leafdam.Section
import app.leafdam.TextRole
import app.leafdam.Title
import kotlinx.coroutines.launch

internal const val CHATGPT_ABOUT =
    "연결하면 식물 사진과 돌봄 기록을 ChatGPT에 보내 증상을 살펴볼 수 있어요. 내 ChatGPT 요금제의 사용량으로 답을 받고, 잎담은 따로 돈을 받지 않아요."
internal const val CHATGPT_PRIVACY =
    "로그인은 브라우저에서 해요. 잎담은 ChatGPT 비밀번호와 대화를 볼 수 없어요. 연결 정보는 이 휴대폰에만 암호화해 두고 서버로 보내지 않아요. " +
        "ChatGPT에는 '$AGENT_NAME'이라는 이름으로 보여요."
private const val DISCONNECT_QUESTION = "ChatGPT 연결을 끊을까요? 이 휴대폰의 연결 정보가 지워져요. 식물 기록과 저장한 답은 그대로예요."
private const val DISCONNECTED = "연결을 끊었어요."
private const val DISCONNECTED_HERE_ONLY =
    "이 휴대폰에서 연결 정보를 지웠어요. OpenAI에는 알리지 못했으니 ChatGPT 설정에서도 $AGENT_NAME 연결을 해제해 주세요."

/** "ChatGPT 연결": connect, see the account, manage usage, disconnect (docs/chatgpt-symptom.md). */
@Composable
internal fun ChatGptScreen(chatGpt: ChatGpt, navigator: Navigator) {
    val connection by chatGpt.connection.collectAsState()
    val steps by chatGpt.steps.collectAsState()
    var asking by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    ScreenColumn {
        Title("ChatGPT 연결")
        TestServerNotice(chatGpt)
        when (val now = connection) {
            Connection.Loading -> Unit
            Connection.SigningIn -> {
                AppText("브라우저에서 로그인을 마치면 여기로 돌아와요.", Modifier.testTag("chatgpt-signing-in"))
                ActionButton("로그인 그만두기", "chatgpt-cancel", style = ButtonStyle.Outlined) { chatGpt.cancelSignIn() }
            }
            is Connection.NotConnected -> {
                now.problem?.let { ProblemText(it) }
                now.disconnected?.let {
                    AppText(if (it == Disconnected.CONFIRMED) DISCONNECTED else DISCONNECTED_HERE_ONLY, Modifier.testTag("chatgpt-disconnected"))
                }
                AppText(CHATGPT_ABOUT)
                AppText(CHATGPT_PRIVACY, role = TextRole.Supporting)
                ActionButton("ChatGPT로 계속하기", "chatgpt-sign-in", style = ButtonStyle.Filled) { chatGpt.startSignIn() }
                if (now.registered) OtherAccountButton(chatGpt)
            }
            is Connection.PlanDeclined -> {
                val declined = now.problem ?: Failure(Problem.PLAN_DECLINED, "plan_scope_missing")
                ProblemText(declined, "chatgpt-declined")
                AppText("ChatGPT 요금제로만 쓸 수 있는 기능이라 다른 결제 방법은 없어요.", role = TextRole.Supporting)
                ActionButton("요금제 사용 다시 허용하기", "chatgpt-allow-plan", style = ButtonStyle.Filled) { chatGpt.startSignIn(askAgain = true) }
                now.email?.let { AppText("ChatGPT 계정: $it", Modifier.testTag("chatgpt-account")) }
            }
            is Connection.Connected -> {
                if (now.firstTime) {
                    AppText("이제 ChatGPT 요금제를 사용해요", Modifier.testTag("chatgpt-welcome"), TextRole.Strong)
                    AppText("증상 살펴보기는 ChatGPT 요금제의 사용량을 써요. 사용량은 ChatGPT 설정에서 볼 수 있어요.")
                    ActionButton("알겠어요", "chatgpt-welcome-ok", style = ButtonStyle.Filled) { chatGpt.welcomeSeen() }
                }
                now.problem?.let { ProblemText(it) }
                AppText("연결됨", role = TextRole.Strong)
                AppText("ChatGPT 계정: ${now.email ?: "이메일 없음"}", Modifier.testTag("chatgpt-account"))
                AppText("식물 상세 화면의 '증상 살펴보기'에서 쓸 수 있어요.", role = TextRole.Supporting)
                UsageButton()
                OtherAccountButton(chatGpt)
            }
        }
        val tokensHere = connection is Connection.Connected || (connection as? Connection.PlanDeclined)?.email != null
        if (tokensHere) {
            if (asking) {
                InlineConfirmation(
                    DISCONNECT_QUESTION,
                    "chatgpt-disconnect-question",
                    confirm = Action("연결 끊기", "chatgpt-disconnect-confirm", ButtonStyle.Destructive, !busy) {
                        busy = true
                        scope.launch {
                            chatGpt.disconnect()
                            asking = false
                            busy = false
                        }
                    },
                    dismiss = Action("그만두기", "chatgpt-disconnect-dismiss", ButtonStyle.Filled, !busy) { asking = false },
                )
            } else {
                ActionButton("연결 끊기", "chatgpt-disconnect", style = ButtonStyle.Destructive) { asking = true }
            }
        }
        if (steps.isNotEmpty()) {
            Section("문제가 있나요?", "연결 단계마다 된 것과 안 된 것을 복사해요. 이메일과 연결 정보는 들어가지 않아요.")
            CopyReportButton(chatGpt, runs = emptyList())
        }
        BackButton("돌아가기", navigator)
    }
}

@Composable
private fun OtherAccountButton(chatGpt: ChatGpt) =
    ActionButton("다른 ChatGPT 계정으로 연결하기", "chatgpt-other-account") { chatGpt.startSignIn(otherAccount = true) }

@Composable
internal fun ProblemText(failure: Failure, tag: String = "chatgpt-problem") {
    AppText(failure.problem.title, Modifier.testTag(tag), TextRole.Strong)
    AppText(failure.problem.text)
    AppText("오류 코드: ${failure.code}", Modifier.testTag("$tag-code"), TextRole.Supporting)
}

/** Only a debug build that was made for the fake server shows this, so nobody takes its answers for ChatGPT's. */
@Composable
internal fun TestServerNotice(chatGpt: ChatGpt) {
    chatGpt.testServer?.let { AppText("시험용 가짜 서버에 연결돼 있어요: $it", Modifier.testTag("chatgpt-test-server"), TextRole.Error) }
}

@Composable
internal fun UsageButton(style: ButtonStyle = ButtonStyle.Outlined) {
    val links = LocalUriHandler.current
    var failed by remember { mutableStateOf(false) }
    ActionButton("요금제 사용량 관리", "chatgpt-usage", style = style) {
        failed = try {
            links.openUri(USAGE_PAGE)
            false
        } catch (e: IllegalArgumentException) {
            true // no app opens web pages
        }
    }
    if (failed) AppText("브라우저에서 $USAGE_PAGE 를 열어 주세요.", role = TextRole.Supporting)
}

@Composable
internal fun CopyReportButton(chatGpt: ChatGpt, runs: List<Run>) {
    var copied by remember(runs) { mutableStateOf(false) }
    ActionButton("결과 복사", "chatgpt-copy-report", style = ButtonStyle.Outlined) {
        chatGpt.copy(report(chatGpt.device, chatGpt.steps.value, runs))
        copied = true
    }
    if (copied) AppText("복사했어요. 이메일, 연결 정보, 사진은 들어가지 않아요.", Modifier.testTag("chatgpt-copied"), TextRole.Supporting)
}
