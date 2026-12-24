package app.leafdam.chatgpt

/** Every way a sign-in or a request can end badly, with the words the screen shows for it. */
enum class Problem(val title: String, val text: String) {
    // Sign-in
    PLAN_DECLINED(
        "요금제 사용이 허용되지 않았어요",
        "ChatGPT 화면에서 요금제 사용을 허용하지 않아서 증상을 살펴볼 수 없어요. 마음이 바뀌면 다시 허용할 수 있어요.",
    ),
    SIGN_IN_CANCELLED("로그인을 멈췄어요", "다시 하려면 ChatGPT로 계속하기를 눌러 주세요."),
    SIGN_IN_TIMEOUT(
        "로그인 시간이 지났어요",
        "10분 안에 로그인이 끝나지 않아 안전을 위해 닫았어요. 처음부터 다시 로그인해 주세요.",
    ),
    SIGN_IN_LOST(
        "로그인을 처음부터 다시 해 주세요",
        "브라우저에서 로그인하는 동안 앱이 종료되어 결과를 받지 못했어요. 아까 열린 브라우저 화면은 닫아도 돼요.",
    ),
    SIGN_IN_UNSAFE(
        "로그인 결과를 믿을 수 없어 버렸어요",
        "받은 값이 요청한 값과 맞지 않아요. 저장한 것은 없어요. 처음부터 다시 로그인해 주세요.",
    ),
    SIGN_IN_REFUSED("ChatGPT가 로그인을 거절했어요", "결과 복사를 눌러 오류 코드를 알려 주세요."),
    OTHER_ACCOUNT(
        "지난번과 다른 ChatGPT 계정이에요",
        "같은 계정으로 다시 로그인하거나, 다른 ChatGPT 계정으로 연결하기를 눌러 주세요.",
    ),
    NO_BROWSER("브라우저를 열 수 없어요", "Chrome 같은 브라우저를 설치하거나 켠 뒤 다시 눌러 주세요."),
    NOT_STORED("ChatGPT 연결을 저장하지 못했어요", "휴대폰의 저장 공간을 확인하고 다시 해 주세요."),

    // Requests
    NO_PLAN_PERMISSION(
        "요금제 사용 권한이 없어요",
        "잎담이 ChatGPT 요금제를 쓰도록 허용되지 않았어요. ChatGPT 연결 화면에서 다시 허용해 주세요.",
    ),
    PLAN_NOT_ELIGIBLE(
        "이 계정의 요금제로는 쓸 수 없어요",
        "ChatGPT가 이 계정이나 워크스페이스의 요금제 사용을 허용하지 않아요. 다시 로그인해도 바뀌지 않아요.",
    ),
    USAGE_LIMIT(
        "ChatGPT 사용 한도에 닿았어요",
        "요금제 전체 한도나 잎담에 정한 한도일 수 있어요. 요금제 사용량 관리에서 확인해 주세요.",
    ),
    NO_NETWORK("인터넷에 연결되지 않았어요", "연결을 확인하고 다시 눌러 주세요. ChatGPT 연결은 그대로예요."),
    NO_IMAGE_INPUT("이 모델은 사진을 볼 수 없어요", "다른 모델을 골라 다시 보내 주세요."),
    INTERRUPTED(
        "답이 중간에 끊겼어요",
        "끝까지 받지 못한 답은 보여주지 않아요. 앱을 켜 둔 채로 다시 보내 주세요. 사용량은 줄었을 수 있어요.",
    ),
    UNREADABLE_ANSWER(
        "정해진 형식의 답이 오지 않았어요",
        "읽을 수 없는 답이라 보여주지 않아요. 다시 보내거나 다른 모델을 골라 주세요. 사용량은 줄었을 수 있어요.",
    ),
    REVOKED("ChatGPT 연결이 끊겼어요", "ChatGPT에서 연결을 해제했거나 로그인이 만료됐어요. 다시 연결해 주세요."),
    NO_MODEL("쓸 수 있는 모델이 없어요", "이 계정에서 쓸 수 있는 모델을 받지 못했어요."),
    BUSY("ChatGPT가 잠시 응답하지 않아요", "ChatGPT 연결은 그대로예요. 몇 분 뒤 다시 보내 주세요."),
    BLOCKED(
        "ChatGPT가 이 요청을 막았어요",
        "지역이나 정책 때문일 수 있어요. 결과 복사를 눌러 오류 코드를 알려 주세요.",
    ),
    REJECTED(
        "ChatGPT가 요청 형식을 받지 않았어요",
        "다른 모델을 골라 보거나, 결과 복사를 눌러 오류 코드를 알려 주세요.",
    ),
}

private val UNSAFE = Regex("[^A-Za-z0-9_.\\-]")

/** Keeps a server's error code to a short plain word, so that no free text (or a secret in it) travels on. */
internal fun plainCode(raw: String): String = raw.replace(UNSAFE, "_").take(120).ifEmpty { "unknown" }

/**
 * The only exception that leaves the sign-in and request code. Its message is the plain code. [detail] is what the
 * server said in words, with addresses and long values hidden; only the copied report shows it, because a refusal
 * before a request starts has no code (errors-and-recovery page) and the words are then the only clue.
 */
class Failure(val problem: Problem, code: String, detail: String? = null) : Exception("${problem.name}: ${plainCode(code)}") {
    val code: String = plainCode(code)
    val detail: String? = detail?.let { redact(it).replace(Regex("\\s+"), " ").trim().take(200) }?.ifEmpty { null }
}

private val EMAIL = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")

/** Long runs with a capital or a digit: tokens, codes, state and nonce, but not `subscription_sharing_...` error names. */
private val LONG_SECRET = Regex("(?=[a-z_\\-.=+/]*[A-Z0-9])[A-Za-z0-9_\\-.=+/]{32,}")

internal fun redact(text: String) = text.replace(EMAIL, "(이메일 가림)").replace(LONG_SECRET, "(긴 값 가림)")
