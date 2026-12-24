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
    CERTAINTY_HIDDEN("단정하는 문장이 있어 숨겼어요. 사진과 기록만으로는 알 수 없는 것이 많으니 가능성으로만 읽어 주세요."),
}

private const val HIDDEN_PESTICIDE = "(약 이름이나 용량이라 숨김)"
private const val HIDDEN_CERTAINTY = "(단정하는 문장이라 숨김)"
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
        val sentences = text.trim().split(SENTENCE_END)
        if (sentences.none(::soundsCertain)) return text.trim()
        notes += Note.CERTAINTY_HIDDEN
        return sentences.map { if (soundsCertain(it)) HIDDEN_CERTAINTY else it }.distinct().joinToString(" ")
    }

    val advice = (listOf(summary) + causes.map { it.name } + checkNext + doNow + missing).joinToString("\n")
    fun List<String>.cleaned(context: String = advice) = map { clean(it, context) }
    return Answer(
        verdict = verdict,
        summary = clean(summary, advice),
        causes = causes.map {
            it.copy(
                name = clean(it.name, advice),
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

private val SENTENCE_END = Regex("(?<=[.!?])\\s+|\\n+")

// ponytail: word lists, not language understanding. They miss certain wording they do not know, and hide a few harmless
// sentences. Judge the hidden ones in real answers before other people see them.
private val CERTAIN = Regex(
    "확실|분명|명백|명확(하|한|히)|확신(하|해|합|할|이)|확정|확진|단정할 수 있|틀림 ?없|의심(할|의) ?(여지|바)|무조건|" +
        "100 ?(%|퍼센트|프로)|백 ?(퍼센트|프로)",
)

/** "확실하지 않아요", "확실히 알 수 없어요", "100% 확신할 수는 없어요": careful words that contain a certain one. */
private const val SURE = "(100 ?(%|퍼센트|프로) ?)?(확실|분명|명백|명확|확신|확정|단정)"
private const val NOT = "(않|없|어렵|어려|모르|못|아니|아닌|힘들)"
private val CAREFUL = Regex(
    "$SURE(하지|치)(는|도)? ?(않|못)|$SURE(할 수|하기|짓기)(는|가|도|에는|엔)? ?$NOT|" +
        "$SURE(하다고|하게|히|한|적으로|적인)? ?(알|말|판단|진단|원인|보기|구분|확인|답)[^.!?,\\n]{0,10}$NOT",
)

/** "경계가 분명한 반점" tells what a leaf looks like, not what is wrong with it. */
private val LOOKS = Regex("(경계|테두리|윤곽|가장자리|무늬|잎맥)[이가은는도]? ?(더 |꽤 )?(분명|명확|확실)(하|한|해)")

/** A cause stated as a fact without any certain word: "과습이에요", "물을 자주 줬기 때문입니다", "원인은 해충이에요". */
private const val IS = "(이에요|예요|이예요|입니다|이다|이야|이 맞|가 맞|이 원인|가 원인)"
private val STATED = Regex(
    "(과습|건조|부족|과다|결핍|썩음|부패|병|해충|벌레|응애|진딧물|총채|깍지|곰팡이|세균|냉해|화상|몸살|스트레스|피해|손상) ?$IS|" +
        "원인은 [^?\\n]*$IS|(때문|탓)(이에요|입니다|이다|이야)",
)
private val HEDGED = Regex("수 있|수도 있|보여|보입|보임|로 보이|같아|같습|같은|듯|가능|의심|추정|추측|모르|몰라|아니|아닐|아닌|일지|일까|인지|혹시|\\?")

private fun soundsCertain(sentence: String) =
    CERTAIN.containsMatchIn(sentence.replace(CAREFUL, "").replace(LOOKS, "")) ||
        (STATED.containsMatchIn(sentence) && !HEDGED.containsMatchIn(sentence))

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
