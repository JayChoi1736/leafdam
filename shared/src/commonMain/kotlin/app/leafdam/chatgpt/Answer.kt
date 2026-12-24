package app.leafdam.chatgpt

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class Verdict(val code: String, val label: String) {
    HEALTHY("healthy", "건강해 보여요"),
    PROBLEM("problem_suspected", "문제가 의심돼요"),
    UNKNOWN("cannot_tell", "모르겠어요"),
}

enum class Confidence(val code: String, val label: String) {
    HIGH("high", "높음"),
    MEDIUM("medium", "보통"),
    LOW("low", "낮음"),
}

data class Cause(val name: String, val confidence: Confidence, val fromPhotos: List<String>, val fromRecords: List<String>)

/** A model's answer after [readAnswer]: the agreed structure only, with [notes] on what this app hid in it. */
data class Answer(
    val verdict: Verdict,
    val summary: String,
    val causes: List<Cause>,
    val checkNext: List<String>,
    val doNow: List<String>,
    val missing: List<String>,
    val notes: List<Note>,
)

enum class Note(val text: String) {
    PESTICIDE_HIDDEN("약 이름이나 용량이 들어 있어 그 부분을 숨겼어요. 약은 식물 병원이나 농업기술센터에 물어보세요."),
    NOT_CAREFUL_HIDDEN("가능성으로 말하지 않은 문장은 숨겼어요. 사진과 기록만으로는 알 수 없는 것이 많으니 나머지도 참고로만 읽어 주세요."),
}

private const val HIDDEN_PESTICIDE = "(약 이름이나 용량이라 숨김)"
private const val HIDDEN_SENTENCE = "(가능성으로 말하지 않아 숨김)"
private const val MAX_CAUSES = 3

/**
 * Reads the model's text without trusting it. Null when the agreed structure is not there: no known verdict, no
 * summary, or a field of another type. Words around the JSON object are dropped, and nothing of [raw] is kept, so the
 * screen, the copied report and a saved record can only show what passed here.
 */
fun readAnswer(raw: String): Answer? {
    val found = answerObject(raw) ?: return null
    val verdict = found.text("verdict")?.trim()?.let { word -> Verdict.entries.find { it.code.equals(word, ignoreCase = true) } } ?: return null
    val summary = found.text("summary")?.takeIf { it.isNotBlank() } ?: return null
    val checkNext = found.lines("check_next") ?: return null
    val doNow = found.lines("do_now") ?: return null
    val missing = found.lines("missing") ?: return null
    val causes = found.objects("causes")?.mapNotNull { cause ->
        Cause(
            name = cause.text("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null,
            // An unreadable confidence must not look stronger than it is.
            confidence = Confidence.entries.find { it.code.equals(cause.text("confidence")?.trim(), ignoreCase = true) } ?: Confidence.LOW,
            fromPhotos = cause.lines("evidence_from_photos") ?: return null,
            fromRecords = cause.lines("evidence_from_records") ?: return null,
        )
    }?.take(MAX_CAUSES) ?: return null

    val notes = mutableSetOf<Note>()
    /** [context] is what stands near [text]: "살충제를 쓰세요" and "1리터에 2ml" can be two lines or two fields. */
    fun clean(text: String, context: String): String {
        if (namesPesticide(text, context)) {
            notes += Note.PESTICIDE_HIDDEN
            return HIDDEN_PESTICIDE
        }
        val sentences = text.trim().replace(LIST_MARK, "").split(SENTENCE_END).filter { it.isNotBlank() }
        if (sentences.all(::isCareful)) return text.trim()
        notes += Note.NOT_CAREFUL_HIDDEN
        return sentences.map { if (isCareful(it)) it.trim() else HIDDEN_SENTENCE }.distinct().joinToString(" ")
    }

    val advice = (listOf(summary) + causes.map { it.name } + checkNext + doNow + missing).joinToString("\n")
    fun List<String>.cleaned(context: String = advice) = map { clean(it, context) }.distinct()
    return Answer(
        verdict = verdict,
        summary = clean(summary, advice),
        causes = causes.map {
            it.copy(
                name = if (isCauseName(it.name) && !namesPesticide(it.name, advice)) it.name.trim() else clean(it.name, advice),
                fromPhotos = it.fromPhotos.cleaned(it.fromPhotos.joinToString("\n")),
                fromRecords = it.fromRecords.cleaned(it.fromRecords.joinToString("\n")),
            )
        },
        checkNext = checkNext.cleaned(),
        doNow = doNow.cleaned(),
        missing = missing.cleaned(),
        notes = notes.sorted(),
    )
}

/** A list of words, or one word alone; empty when it is left out, null when it is something else. */
private fun JsonObject.lines(name: String): List<String>? = when (val value = get(name)) {
    null, JsonNull -> emptyList()
    is JsonPrimitive -> listOf(value.content)
    is JsonArray -> value.filter { it !is JsonNull }.map { (it as? JsonPrimitive)?.content ?: return null }
    is JsonObject -> null
}?.filter { it.isNotBlank() }

private fun JsonObject.objects(name: String): List<JsonObject>? = when (val value = get(name)) {
    null, JsonNull -> emptyList()
    is JsonArray -> value.map { it as? JsonObject ?: return null }
    else -> null
}

/** The answer object itself, or the first JSON object inside surrounding words or a code fence. */
private fun answerObject(raw: String): JsonObject? {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    if (start < 0 || end < start) return null
    val found = parseObject(raw.substring(start, end + 1)) ?: return null
    return if ("verdict" in found) found else found.child("plant_check")
}

private val SENTENCE_END = Regex("(?<=[.!?。…])(?![.!?…\\d)])\\s*|\\n+")
private val LIST_MARK = Regex("^(\\d+[.)]|[-·•*])\\s+", RegexOption.MULTILINE)

/**
 * The instructions forbid pesticide products and doses; this catches the ones that come anyway. A dose counts only next
 * to a word for a chemical, so "물 200ml" stays.
 */
// ponytail: a short word list, not a product database. Use a maintained list before other people see answers.
private fun namesPesticide(text: String, context: String): Boolean {
    if (PRODUCT.containsMatchIn(text)) return true
    val amounts = if (CHEMICAL.containsMatchIn(text)) text else text.replace(HARMLESS_AMOUNT, "")
    return DOSE.containsMatchIn(amounts) && CHEMICAL.containsMatchIn(context)
}

private val PRODUCT = Regex(
    "코니도|스미치온|비오킬|비오킹|다코닐|만코제브|매머드|모스피란|팡주리|노블레스 ?유제|벤레이트|오티바|지존 ?유제|" +
        "이미다클로프리드|아세타미프리드|디노테퓨란|아바멕틴|에마멕틴|스피노사드|피리다벤|비펜트린|델타메트린|" +
        "테부코나졸|아족시스트로빈|클로로탈로닐|베노밀|카벤다짐|티오파네이트|" +
        "imidacloprid|acetamiprid|abamectin|spinosad|bifenthrin|permethrin|chlorothalonil|mancozeb",
    RegexOption.IGNORE_CASE,
)
/** "물 200ml를 주세요", but not "물 1리터에 ...", which can be a dilution. */
private val HARMLESS_AMOUNT = Regex("물[을은도]? ?(약 ?)?\\d+(\\.\\d+)? ?(ml|mL|ML|㎖|cc|리터|L|ℓ)(?! ?에)|습도[는를가]? ?(약 ?)?\\d+ ?(%|퍼센트)")
private val CHEMICAL = Regex("농약|살충|살균|살비|약제|유제|수화제|입상|훈증|님 ?오일|과산화수소|방제")
private val DOSE = Regex("[오백천만]+ ?배|\\d+(\\.\\d+)? ?(배|ml|mL|ML|㎖|cc|g|그램|방울|리터|L|ℓ|ppm|%|퍼센트|큰술|작은술|스푼)")
