package app.leafdam.chatgpt

import app.leafdam.data.MAX_GROWTH_MEMO_LENGTH

/** One question that was sent, with how it ended. */
class Run(val question: Question, val seconds: Double, val result: Result) {
    sealed interface Result {
        class Answered(val reply: Reply) : Result
        class Failed(val failure: Failure) : Result
    }

    /** Fixed when the answer came, so saving it twice leaves one growth record. */
    internal val recordId = newRecordId("g")
    internal val photoId = newRecordId("p")
}

/**
 * The text behind "결과 복사". It leaves out the photos and the records that were sent, and is built from values that
 * never hold a token, state, nonce or the account's email. The question and the answer are copied as they are: the
 * model is never told any of those either.
 */
fun report(device: Device, steps: List<StepResult>, run: Run?): String = buildList {
    add("[잎담 ChatGPT 결과]")
    add("잎담 ${device.appVersion} · ${device.phone} · ${device.system}")
    add("")
    add("연결 단계")
    Step.entries.forEach { step ->
        val result = steps.find { it.step == step }
        val said = when {
            result == null -> "아직 안 함"
            result.error == null -> "정상"
            else -> "실패 (${result.error})"
        }
        add("- ${step.label}: $said")
    }
    if (run == null) return@buildList
    val question = run.question
    add("")
    add("증상 살펴보기")
    add("- 모델: ${plainCode(question.model.slug)}")
    add("- 사진 ${question.photos.size}장: " + question.photos.joinToString { "${it.width}×${it.height} ${kilobytes(it.jpeg.size)}KB" })
    add("- 걸린 시간: ${oneDecimal(run.seconds)}초")
    when (val result = run.result) {
        is Run.Result.Failed -> {
            add("- 결과: 실패, ${result.failure.problem.title} (${result.failure.code})")
            result.failure.detail?.let { add("- 서버 설명: $it") }
            add(asked(question))
        }
        is Run.Result.Answered -> {
            add("- 토큰 수: " + (result.reply.usage?.let { "입력 ${it.input}, 출력 ${it.output}, 합계 ${it.total}" } ?: "받지 못함"))
            add(asked(question) + ANSWER_HEAD + result.reply.text)
        }
    }
}.joinToString("\n")

private fun oneDecimal(value: Double): String = (value * 10).toLong().let { "${it / 10}.${it % 10}" }

private fun asked(question: Question) = "질문: ${question.text}"
private const val ANSWER_HEAD = "\n답:\n"

/** The first words of a growth record saved from an answer. [factsOf] knows such records by them, also when the user adds a line above. */
const val SAVED_ANSWER_MARK = "[AI 참고, 진단 아님]"
private const val SHORTENED = "\n(기록에 다 담지 못해 줄였어요.)"
private const val TOO_LONG = "(답이 너무 길어 기록에 담지 못했어요.)"

/**
 * The memo of a saved [answer] to [question]: both as they are. When a growth record cannot hold the answer, its end is
 * left out, and all of it when not even its first line or sentence fits.
 */
fun memoOf(question: Question, answer: String): String {
    val head = buildString {
        appendLine("$SAVED_ANSWER_MARK 증상 살펴보기 · ${question.model.name.take(MAX_MODEL_NAME)}")
        if (question.photos.size > 1) appendLine("사진 ${question.photos.size}장 중 첫 장만 함께 저장했어요.")
        append(asked(question)).append(ANSWER_HEAD)
    }
    val room = MAX_GROWTH_MEMO_LENGTH - head.length
    return head + when {
        answer.length <= room -> answer
        else -> startOf(answer, room - SHORTENED.length)?.plus(SHORTENED) ?: TOO_LONG
    }
}

private const val MAX_MODEL_NAME = 100

/**
 * The end of a line, or of a sentence. A mark that may stand inside a sentence is not taken for its end: after a number
 * or a single letter that starts a line ("1. ", "가. "), after an abbreviation as in plant names, before a closing quote,
 * and dots in a row.
 */
private val PAUSE = Regex(
    """(?=\n)|(?<![\d.…])(?<!^\s{0,9}\S)(?<!\b(?:var|subvar|subsp|ssp|spp|sp|cv|f|ca|cf|vs|e\.g|i\.e|etc|No|Dr))(?:\.|[!?]+)(?=\s)""",
    RegexOption.MULTILINE,
)

/** The start of [text] up to the last [PAUSE] within [room] characters, or null when there is none. */
private fun startOf(text: String, room: Int): String? {
    val firstWord = text.indexOfFirst { !it.isWhitespace() }
    val end = PAUSE.findAll(text).map { it.range.last + 1 }.takeWhile { it <= room }.lastOrNull { it > firstWord }
    return end?.let(text::take)
}
