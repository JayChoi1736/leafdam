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

sealed interface Answer {
    /** What this app changed or doubts in the model's words. */
    val notes: List<Note>

    data class Checked(
        val verdict: Verdict,
        val summary: String,
        val causes: List<Cause>,
        val checkNext: List<String>,
        val doNow: List<String>,
        val missing: List<String>,
        override val notes: List<Note>,
    ) : Answer

    /** The model answered, but not in the agreed structure. Shown as plain text with a warning. */
    data class Unstructured(val text: String, override val notes: List<Note>) : Answer
}

enum class Note(val text: String) {
    PESTICIDE_HIDDEN("약 이름이나 용량이 들어 있어 그 부분을 숨겼어요. 약은 식물 병원이나 농업기술센터에 물어보세요."),
    TOO_CERTAIN("단정하는 표현이 섞여 있어요. 사진만으로는 확실히 알 수 없으니 가능성으로만 읽어 주세요."),
    NOT_STRUCTURED("정해진 형식으로 오지 않은 답이라 받은 글을 그대로 보여줘요."),
}

private const val HIDDEN = "(약 이름이나 용량이라 숨김)"
private const val MAX_CAUSES = 3

/** Reads the model's text without trusting it: extra words, code fences and wrong fields are survived. */
fun readAnswer(raw: String): Answer {
    val notes = mutableSetOf<Note>()
    /** [context] is what stands next to [text]: "살충제를 쓰세요" and "1리터에 2ml" can be two lines of one list. */
    fun clean(text: String, context: String = text): String {
        if (soundsCertain(text)) notes += Note.TOO_CERTAIN
        if (!namesPesticide(text, context)) return text.trim()
        notes += Note.PESTICIDE_HIDDEN
        return HIDDEN
    }

    fun JsonObject.lines(name: String): List<String> = when (val value = get(name)) {
        is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content }
        is JsonPrimitive -> listOfNotNull(value.takeIf { it !is JsonNull }?.content)
        else -> emptyList()
    }.filter { it.isNotBlank() }.let { lines -> lines.map { clean(it, context = lines.joinToString("\n")) } }

    val answer = answerObject(raw)
    val verdict = answer?.text("verdict")?.trim()?.let { word -> Verdict.entries.find { it.code.equals(word, ignoreCase = true) } }
    if (answer == null || verdict == null) {
        val lines = raw.trim().lines().joinToString("\n") { if (it.isBlank()) "" else clean(it, context = raw) }
        return Answer.Unstructured(lines, notes.sorted() + Note.NOT_STRUCTURED)
    }
    val causes = (answer["causes"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { cause ->
        val name = cause.text("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        Cause(
            name = clean(name),
            // An unreadable confidence must not look stronger than it is.
            confidence = Confidence.entries.find { it.code.equals(cause.text("confidence")?.trim(), ignoreCase = true) } ?: Confidence.LOW,
            fromPhotos = cause.lines("evidence_from_photos"),
            fromRecords = cause.lines("evidence_from_records"),
        )
    }.take(MAX_CAUSES)
    return Answer.Checked(
        verdict = verdict,
        summary = clean(answer.text("summary").orEmpty()),
        causes = causes,
        checkNext = answer.lines("check_next"),
        doNow = answer.lines("do_now"),
        missing = answer.lines("missing"),
        notes = notes.sorted(),
    )
}

/** The answer object itself, or the first JSON object inside surrounding words or a code fence. */
private fun answerObject(raw: String): JsonObject? {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    if (start < 0 || end < start) return null
    val found = parseObject(raw.substring(start, end + 1)) ?: return null
    return if ("verdict" in found) found else found.child("plant_check")
}

private val CERTAIN = Regex("(확실|분명)(하|한|함|할|합|해|히)|틀림없|100 ?%|백 ?퍼센트|무조건")

/** "확실하지 않아요", "확실히 알 수 없어요": careful words that contain a certain one. */
private val CAREFUL = Regex("(확실|분명)(하|한|할|히)[^.!?\n]{0,12}(않|없|어렵|어려|모르|못)")

private fun soundsCertain(text: String) = CERTAIN.containsMatchIn(text.replace(CAREFUL, ""))

/**
 * The instructions forbid pesticide products and doses; this catches the ones that come anyway. A dose counts only next
 * to a word for a chemical, so "물 200ml" stays.
 */
// ponytail: a short word list, not a product database. Use a maintained list before other people see answers.
private fun namesPesticide(text: String, context: String): Boolean =
    PRODUCT.containsMatchIn(text) || (DOSE.containsMatchIn(text) && CHEMICAL.containsMatchIn(context))

private val PRODUCT = Regex(
    "코니도|스미치온|비오킬|비오킹|다코닐|만코제브|매머드|모스피란|팡주리|노블레스 ?유제|벤레이트|오티바|지존 ?유제|" +
        "이미다클로프리드|아세타미프리드|디노테퓨란|아바멕틴|에마멕틴|스피노사드|피리다벤|비펜트린|델타메트린|" +
        "테부코나졸|아족시스트로빈|클로로탈로닐|베노밀|카벤다짐|티오파네이트|" +
        "imidacloprid|acetamiprid|abamectin|spinosad|bifenthrin|permethrin|chlorothalonil|mancozeb",
    RegexOption.IGNORE_CASE,
)
private val CHEMICAL = Regex("농약|살충|살균|살비|약제|유제|수화제|입상|훈증|님 ?오일|과산화수소|방제")
private val DOSE = Regex("\\d+(\\.\\d+)? ?(배|ml|mL|ML|㎖|cc|g|그램|방울|리터|L|ℓ|ppm|%|퍼센트|큰술|작은술|스푼)")
