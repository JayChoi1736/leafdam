package app.leafdam.chatgpt

/**
 * Decides which sentences of a model may be shown. Only wording known to be careful passes: a possibility, something
 * unknown, a look, a record entry, a request. Every other sentence is refused, also one nobody thought of, because a
 * list of forbidden words always misses the next way to state a cause.
 */
// ponytail: patterns, not language understanding. They hide some harmless sentences, and a cause taken for granted inside
// a careful sentence can still pass. INSTRUCTIONS asks for the endings that pass. Look at real answers before others use it.
internal fun isCareful(sentence: String): Boolean {
    val text = sentence.trim().trimEnd('.', '!', '?', '~', '…', ' ')
    if (RECORD_ENTRY.matches(text)) return true
    if (soundsCertain(text) || statesAFact(text) || TREATS.containsMatchIn(text)) return false
    if (UNKNOWN.containsMatchIn(text)) return true
    if (POSSIBLE.containsMatchIn(text)) return !ONLY_THE_RESULT_IS_OPEN.containsMatchIn(text.replace(OPEN_CLAUSE, " "))
    if (REASON.containsMatchIn(text.replace(OPEN_CLAUSE, " "))) return false
    return RECORDED.containsMatchIn(text) || NOT_SEEN.containsMatchIn(text) ||
        REQUEST.containsMatchIn(text) && !takesForGranted(text) ||
        LOOK.containsMatchIn(text) && !DIAGNOSIS.containsMatchIn(text.replace(SEEN_THING, "")) ||
        THING.containsMatchIn(text) && !DIAGNOSIS.containsMatchIn(text)
}

/** A cause's name stands behind "가능한 원인", so a bare name is a possibility already. A sentence there is not. */
internal fun isCauseName(name: String): Boolean {
    val text = name.trim()
    return isCareful(text) ||
        text.length <= 30 && !soundsCertain(text) && !statesAFact(text) && !NOT_A_NAME.containsMatchIn(text)
}

private const val SAYS = "(어요|습니다|다|음)$"
private const val ISNT = "(아요|습니다|다|음)$"
private const val IS = "(이에요|예요|입니다|이다)$"
private const val DISORDER =
    "(과습|건조|부족|과다|결핍|썩음|부패|병(?!원)|감염|해충|벌레|유충|응애|진드기|진딧물|총채|깍지|뿌리파리|달팽이|곰팡이|세균|바이러스|염류|냉해|동해|화상|몸살|스트레스|피해(?! 주)|손상)"
private val DIAGNOSIS = Regex("$DISORDER|썩|무르|무른|무름|물러|상하|상해|상한|원인|이유|너무|지나치|과하|과도|증상|문제|상태[이라]")

private const val SURE = "(100 ?(%|퍼센트|프로) ?)?(확실|분명|명백|명확|확신|확정|단정)"
private const val NOT = "(않|없|어렵|어려|모르|못|아니|아닌|힘들)"
private val CERTAIN = Regex(
    "확실|분명|명백|명확(하|한|히)|확신|확정|확진|단정|틀림|의심(할|의) ?(여지|바)|무조건|당연|사실|100 ?(%|퍼센트|프로)|백 ?(퍼센트|프로)",
)

/** "확실하지 않아요", "확실히 알 수 없어요", "100% 확신할 수는 없어요": careful words that contain a certain one. */
private val NOT_SURE = Regex(
    "$SURE(하지|치)(는|도)? ?(않|못)|$SURE(할 수|하기|짓기)(는|가|도|에는|엔)? ?$NOT|" +
        "$SURE(하다고|하게|히|한|적으로|적인)? ?(알|말|판단|진단|원인|보기|구분|확인|답)[^.!?,\\n]{0,10}$NOT",
)

/** "경계가 분명한 반점" tells what a leaf looks like, not what is wrong with it. */
private val CLEAR_LOOK = Regex("(경계|테두리|윤곽|가장자리|무늬|잎맥)[이가은는도]? ?(더 |꽤 )?(분명|명확|확실)(하|한|해)")

/** "과습임을 알 수 있어요" uses the words of a possibility for something known. "사진이 있으면 볼 수 있어요" does not. */
private val KNOWN = Regex("(알|볼|확인할|판단할|진단할|말할|장담할) 수(도|가)? 있")
private val IF_THERE_IS = Regex("(있으면|있다면|주시면|주면) ")

private fun soundsCertain(text: String) =
    CERTAIN.containsMatchIn(text.replace(NOT_SURE, "").replace(CLEAR_LOOK, "")) ||
        KNOWN.containsMatchIn(text) && !(IF_THERE_IS.containsMatchIn(text) && !DIAGNOSIS.containsMatchIn(text))

/** Clauses that stay facts whatever the sentence ends with: "뿌리가 썩었고 ...", "과습이라 ...", "썩고 있어 ...". */
private fun statesAFact(text: String): Boolean {
    val claims = text.replace(COULD_NOT, "")
    return claims.indices.any { at -> isPast(claims[at]) && AFTER_OPEN_PAST.none { claims.startsWith(it, at + 1) } } ||
        ENDS_INSIDE.containsMatchIn(text) || JOINED.containsMatchIn(text.replace(OPEN_CLAUSE, " "))
}

/** Every Korean past form has the final consonant ㅆ (었, 했, 졌, ...). 있 and 겠 have it, too, and are no past. */
private fun isPast(letter: Char) = letter in '가'..'힣' && (letter - '가') % 28 == 20 && letter != '있' && letter != '겠'

/** "썩었을 수 있어요", "썩었는지 보세요", "썩었다면 ..." leave it open, and "처졌다고 적혀 있어요" quotes the user's memo. */
private val AFTER_OPEN_PAST = listOf("을", "는지", "다면", "던 것일 수", "다고 적혀", "다고 메모", "다고 기록", "다고 되어", "다고 돼", "다는 기록", "다는 메모")
private val COULD_NOT = Regex("(하지|보지|찾지|알아보지) 못했(어요|습니다|다)$|수(는|가)? 없었(어요|습니다|다)$")

/** A sentence that ended without a full stop before another one. */
private val ENDS_INSIDE = Regex("(니다|[어아여해예에세네워와돼]요|[이한된는]다|[이하]죠)[ ,:;)/·-]")

private val OPEN_CLAUSE = Regex(
    "(수(도|는)?|가능성(이|은|도)?) (있|없|크|높|낮)(지만|고|으며|는데|으니|어서|어)|" +
        "(봄|여름|가을|겨울)(이니|이라|이라서) |않(지만|고|으며|은데|아서|아)|모르(지만|겠지만|고)|같(지만|고|은데|아서|아)|보이(지만|고|며|는데)",
)
private val JOINED = Regex(
    "($DISORDER|상태|문제|증상|때문|탓)(이고|이며|라|이니|이지만|이어서|여서)[ ,]|[가-힣](이라|이라서|라서|인데)[ ,]|" +
        "($DISORDER|썩|무르|무른|상하|원인|이유|너무|지나치|과하|과도)[^,]*(지만|는데|은데|니|니까|므로|있고|있으며)[ ,]|" +
        "(고|데) 있(고|으며|어|어서|으니|지만|는데)[ ,]",
)

/** Words that only follow harm which has been settled: "병에 걸린 잎", "추위로 얼어 버린 잎". */
private const val HARMED = "걸린|덴|버린|약해진|병든|감염된|시작된|태운|만든|생긴|썩은|무른|모자란|꽉 찬|죽은|죽게"
private const val FIXES = "(해결|치료|고치|고칠|없애|없앨|제거|잡으|막|멈추)"

/** Treating a disorder, or what it did, takes it for granted, also when the treatment is only a possibility. */
private val TREATS = Regex("(${DISORDER}|썩은 [가-힣]+)(을|를)? ?$FIXES|${DISORDER}(에|으로|로)[^,]* ?(걸린|버린|약해진)|[가-힣](위|병)(에|로) [^,]*(걸린|버린)")

/** "썩은 뿌리를 자르세요" takes it for granted, "썩은 뿌리가 있으면 자르세요" does not. */
private fun takesForGranted(text: String) = GRANTED.containsMatchIn(text) && !ASKED.containsMatchIn(text)
private val GRANTED = Regex("$DISORDER|썩|$HARMED")
private val ASKED = Regex("(있|없|아니|아닌|보이|의심되|의심된|심하|생기|나타나|[았었했]을?)(으)?(면|다면|는지|은지|지)|[한인]지|${DISORDER}(인|일)(가요|까요)$")

/**
 * "응애가 붙어 있어 옮을 수 있어요" and "총채벌레 피해는 번질 수 있어요" guess what comes next and take the cause for
 * settled. So a guess has one clause, and a disorder in it may not be what the sentence is about.
 */
private val ONLY_THE_RESULT_IS_OPEN = Regex(
    "(?<!비|여)[아어여해져려워와커러라쳐겨켜춰혀줘돼]서?,? (?!보|봐|볼|있|주|준|줄|줬|버|두|둔|놓|내|낸|지|진|질)|서, |(^| )(즉|곧) |" +
        "$DISORDER( 피해| 증상)?(은|는) (?!아닐|아닌)|$DISORDER( 피해)?(이|가) (?!있을|있는|[가-힣]+ 것일|원인일|원인인|생겼을|생긴 것|의심|아닐|아닌)",
)

/** A reason given as a fact. Fine in "과습 때문일 수 있어요", which covers it; not before "보여요" or "하세요". */
private val REASON = Regex(
    "때문|탓|로 인해|로 인한|덕분|영향으로|바람에|(니|니까|므로|라서|길래)[ ,]|[가-힣](이|가) ((?!면 )[^,])*[가-힣](?<!에)서[ ,]|" +
        "${DISORDER}(으로|로) |(썩어|물러|상해|부족해|많아|적어|과해|심해|나빠)서?[ ,]",
)

private const val LOOKS = "(보여요|보입니다|보인다|보이네요|보임)$"
private const val RATHER = "(더 |꽤 |조금 |많이 |거의 |아직 |가장 |안 |잘 |너무 |함께 )?"
private val POSSIBLE = Regex(
    "[가-힣] 수(도)? 있$SAYS|지도 (몰라요|모릅니다|모른다)$|(것|거|것만) 같$ISNT|듯(해요|합니다|하다|싶어요|싶습니다| 해요| 합니다)?$|[가-힣](로|처럼) $LOOKS|[아어여해려져와러커라] $LOOKS|" +
        "가능성(이|도|은)? ?$RATHER(있$SAYS|커요$|큽니다$|크다$|높아요$|높습니다$|높다$|낮아요$|낮습니다$|낮다$|작아요$|보여요$|보입니다$|$)|" +
        "(의심|추정|짐작)(돼요|됩니다|된다|됨|스러워요|스럽습니다)?$",
)
private const val JUDGE = "(알|알기|말|판단|구분|단정|확인|확신|장담|진단|파악|특정|가늠|좁히|고르|보)"
private val UNKNOWN = Regex(
    "모르겠$SAYS|(?<!지도 )(몰라요|모릅니다)$|$JUDGE(할|하기)?( 수)?(는|가|도|에는|엔)? ?(없었?|어렵)$SAYS|볼 수(는|가)? 없었?$SAYS|" +
        "$JUDGE(하기|기)(는|가|도|에는|엔)? ?(아직 )?(어려워요|어려워 보여요|힘들어요|힘듭니다)$|(하지|보지|찾지|알아보지) 못했$SAYS|(확실|분명|명확)하지(는|도)? ?않$ISNT|" +
        "(사진|정보|기록|근거|자료)(이|가|은|는|도)? ?$RATHER(부족해요|부족합니다|모자라요|모자랍니다|필요해요|필요합니다|없$SAYS|흐려요|흐립니다|어두워요)$",
)
private val RECORDED = Regex(
    "(기록|메모)(이|은|가|는|도)? ?$RATHER(있|없)$SAYS|(적혀|기록돼|기록되어|남아|나와|다고 되어|다고 돼) 있($SAYS|지 않$ISNT)|기록(은|이) .*(번|회|차례|\\d일|\\d)$IS",
)
private val NOT_SEEN = Regex("(은|는|이|가|도) (잘 |거의 |따로 )?(안 $LOOKS|보이지 않$ISNT)")
private val REQUEST = Regex(
    "(세요|십시오|까요|나요|가요)$|[면게도] ?(더 )?(좋아요|좋습니다|좋겠어요|돼요|됩니다|괜찮아요|무난해요|쉬워요|충분해요)$|" +
        "(것이|게|편이) (더 )?(좋아요|좋습니다|좋겠어요|안전해요)$|도움이 (돼요|됩니다|될 거예요)$|궁금해요$|(볼|알|확인할) 수 있어요$|[^크줄공경]기$",
)
private val LOOK = Regex(
    "[가-힣](게|이|가|은|는|도|만| ?개| ?장| ?곳) $RATHER$LOOKS|색$IS|(처져|말려|모여|시들어|떨어져|휘어|굽어|고여|서|말라) 있$SAYS|보이는 (것|부분|점|곳)(이|도) ?[가-힣 ]{0,8}있$SAYS",
)
private val SEEN_THING = Regex("(벌레|해충|곰팡이|응애|진딧물|상처|손상)[가-힣]{0,3}(이|가|도) $RATHER$LOOKS")

/** A short name of something to look at or to send: "노란 잎", "잎 뒷면 사진". */
private val THING = Regex(
    "^[^,:;]{1,40}(?<=잎|잎끝|반점|얼룩|줄기|가장자리|새순|구멍|무늬|사진|정보|기록|여부|종류|날짜|횟수|간격|위치|방향|시간|온도|습도|크기|모습|주기|뒷면|화분|환경|물의 양|빛의 양)$",
)

private const val DAY = "(\\d{4}-\\d{2}-\\d{2}|(\\d{4}년 )?\\d{1,2}월 \\d{1,2}일|\\d{1,3}일 전|오늘|어제)"
private const val WHEN = "($DAY(에는|에도|에|과|와|부터|까지|,)?|최근|마지막으로|모두|총|약|동안|사이에?|\\d+(일|주|달|개월|번|회|차례)(에|마다|간)?|간격으로|한|두|세|네|번)"

/** What the records hold, in a closed form that has no room for a cause: "2027-01-05에 물을 줬어요". */
private val RECORD_ENTRY = Regex(
    "(기록에는 )?($WHEN )*(물을?|비료를?|분갈이를?) ?($WHEN )*(줬|주었|했|건너뛰었)(어요|습니다|다|음)|" +
        "(마지막|최근|마지막으로) ?(물|비료|분갈이)(를|을)? ?(주기|준 날|한 날)?(은|는) $DAY(이에요|예요|입니다|이다|였어요|이었어요)",
)

private val NOT_A_NAME = Regex("[.!?:;\\n]|원인|이유|((?<!과)다|[요죠네까임]|있음|없음|맞음)$")
