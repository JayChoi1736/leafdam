package app.leafdam.ui

/** U+2060: no line break before or after it, and nothing drawn. */
const val WORD_JOINER = '\u2060'

private fun Char.isHangul() = this in '가'..'힣'

private const val NO_BREAK_SPACE = '\u00A0'
private val RELATIVE_DAY = Regex("(\\d일) (뒤|전|지남)")
private val DATE = Regex("(\\d월) (\\d+일)( \\([월화수목금토일]\\))?")

/**
 * [original] with a [WORD_JOINER] wherever a Hangul syllable touches another character that is not a
 * space. Android may break a line between any two Hangul syllables and between Hangul and a digit
 * or letter; with the joiners it breaks at spaces, as the design does. "3일 뒤" and "1월 12일 (화)"
 * are one word here, so no line starts with a lone "뒤" or "(화)". Only for drawing: what is stored,
 * compared or read aloud stays [original].
 */
fun keepWords(original: String): String {
    val text = original.replace(RELATIVE_DAY, "$1$NO_BREAK_SPACE$2").replace(DATE) { it.value.replace(' ', NO_BREAK_SPACE) }
    val out = StringBuilder(text.length * 2)
    for (i in text.indices) {
        val here = text[i]
        out.append(here)
        val next = text.getOrNull(i + 1) ?: break
        if ((here.isHangul() || next.isHangul()) && !here.isWhitespace() && !next.isWhitespace()) out.append(WORD_JOINER)
    }
    return out.toString()
}
