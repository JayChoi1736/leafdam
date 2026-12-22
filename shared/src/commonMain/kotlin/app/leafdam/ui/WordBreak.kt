package app.leafdam.ui

/** U+2060: no line break before or after it, and nothing drawn. */
const val WORD_JOINER = '\u2060'

private fun Char.isHangul() = this in '가'..'힣'

/**
 * [text] with a [WORD_JOINER] wherever a Hangul syllable touches another character that is not a
 * space. Android may break a line between any two Hangul syllables and between Hangul and a digit
 * or letter; with the joiners it breaks at spaces, as the design does. Only for drawing: what is
 * stored, compared or read aloud stays [text].
 */
fun keepWords(text: String): String {
    val out = StringBuilder(text.length * 2)
    for (i in text.indices) {
        val here = text[i]
        out.append(here)
        val next = text.getOrNull(i + 1) ?: break
        if ((here.isHangul() || next.isHangul()) && !here.isWhitespace() && !next.isWhitespace()) out.append(WORD_JOINER)
    }
    return out.toString()
}
