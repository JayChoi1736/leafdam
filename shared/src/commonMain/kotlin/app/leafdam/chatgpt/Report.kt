package app.leafdam.chatgpt

import app.leafdam.data.MAX_GROWTH_MEMO_LENGTH

/** One question that was sent, with how it ended. */
class Run(val question: Question, val seconds: Double, val result: Result) {
    sealed interface Result {
        class Answered(val reply: Reply) : Result
        class Failed(val failure: Failure) : Result
    }

    val title: String get() = if (question.photosOnly) "사진만" else "사진과 기록"

    /** Fixed when the answer came, so saving it twice leaves one growth record. */
    internal val recordId = newRecordId("g")
    internal val photoId = newRecordId("p")
}

/**
 * The text behind "결과 복사". It is built from typed values that never hold a token, state, nonce or email, and it
 * leaves out the photos and the records that were sent. The model's own words are free text, so [redact] goes over them.
 */
fun report(device: Device, steps: List<StepResult>, runs: List<Run>): String = buildString {
    appendLine("[잎담 ChatGPT 결과]")
    appendLine("잎담 ${device.appVersion} · ${device.phone} · ${device.system}")
    appendLine()
    appendLine("연결 단계")
    Step.entries.forEach { step ->
        val result = steps.find { it.step == step }
        val said = when {
            result == null -> "아직 안 함"
            result.error == null -> "정상"
            else -> "실패 (${result.error})"
        }
        appendLine("- ${step.label}: $said")
    }
    runs.forEach { run ->
        appendLine()
        appendLine("살펴보기: ${run.title}")
        appendLine("- 모델: ${redact(run.question.model.slug)}")
        appendLine("- 사진 ${run.question.photos.size}장: " + run.question.photos.joinToString { "${it.width}×${it.height} ${kilobytes(it.jpeg.size)}KB" })
        appendLine("- 걸린 시간: ${oneDecimal(run.seconds)}초")
        when (val result = run.result) {
            is Run.Result.Failed -> {
                appendLine("- 결과: 실패, ${result.failure.problem.title} (${result.failure.code})")
                result.failure.detail?.let { appendLine("- 서버 설명: $it") }
            }
            is Run.Result.Answered -> {
                val usage = result.reply.usage?.let { "입력 ${it.input}, 출력 ${it.output}, 합계 ${it.total}" } ?: "받지 못함"
                appendLine("- 토큰 수: $usage")
                appendLine("- 답 형식 지정(JSON schema): ${if (result.reply.schemaAccepted) "받아들임" else "거절됨"}")
                appendLine(redact(result.reply.answer.asText()))
            }
        }
    }
}.trimEnd()

private fun oneDecimal(value: Double): String = (value * 10).toLong().let { "${it / 10}.${it % 10}" }

fun Answer.asText(): String = buildString {
    fun section(title: String, lines: List<String>, indent: String = "") {
        if (lines.isEmpty()) return
        appendLine("$indent$title")
        lines.forEach { appendLine("$indent- $it") }
    }
    when (val answer = this@asText) {
        is Answer.Unstructured -> appendLine(answer.text)
        is Answer.Checked -> {
            appendLine("판단: ${answer.verdict.label}")
            if (answer.summary.isNotEmpty()) appendLine(answer.summary)
            answer.causes.forEachIndexed { index, cause ->
                appendLine("가능한 원인 ${index + 1}: ${cause.name} (확신 정도: ${cause.confidence.label})")
                section("사진에서", cause.fromPhotos, "  ")
                section("기록에서", cause.fromRecords, "  ")
            }
            section("더 확인할 것", answer.checkNext)
            section("지금 할 일", answer.doNow)
            section("모자란 정보나 사진", answer.missing)
        }
    }
    section("앱이 덧붙인 말", notes.map { it.text })
}.trimEnd()

/** The first words of a growth record saved from an answer. [factsOf] knows such records by them. */
const val SAVED_ANSWER_MARK = "[AI 참고, 진단 아님]"

/** The memo of a saved answer: the whole answer, or its main points when a growth record cannot hold it. */
fun memoOf(answer: Answer, model: Model, photoCount: Int): String {
    val head = buildString {
        appendLine("$SAVED_ANSWER_MARK 증상 살펴보기 · ${model.name}")
        if (photoCount > 1) appendLine("사진 ${photoCount}장 중 첫 장만 함께 저장했어요.")
    }
    val whole = head + answer.asText()
    if (whole.length <= MAX_GROWTH_MEMO_LENGTH) return whole
    val short = when (answer) {
        is Answer.Unstructured -> answer.text
        is Answer.Checked -> buildString {
            appendLine("판단: ${answer.verdict.label}")
            appendLine(answer.summary)
            answer.causes.forEachIndexed { index, cause -> appendLine("가능한 원인 ${index + 1}: ${cause.name} (확신 정도: ${cause.confidence.label})") }
            answer.doNow.forEach { appendLine("지금 할 일: $it") }
        }
    }
    val end = "\n(기록에 다 담지 못해 줄였어요.)"
    return (head + short).trimEnd().take(MAX_GROWTH_MEMO_LENGTH - end.length - 1) + "…" + end
}
