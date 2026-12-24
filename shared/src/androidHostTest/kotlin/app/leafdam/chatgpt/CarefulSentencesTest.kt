package app.leafdam.chatgpt

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Sentences written without knowing the rules in Careful.kt. Add what a real answer slips through. */
class CarefulSentencesTest {
    private fun sentences(name: String) =
        javaClass.getResource("/chatgpt/$name-sentences.txt")!!.readText().lines().filter { it.isNotBlank() }

    private fun isShown(sentence: String) =
        readAnswer("""{"verdict":"problem_suspected","summary":"$sentence"}""")!!.asText().contains(sentence)

    @Test
    fun noSentenceThatStatesACauseIsShown() {
        assertEquals(emptyList(), sentences("certain").filter(::isShown))
    }

    @Test
    fun mostCarefulSentencesAreShown() {
        val careful = sentences("careful")
        val hidden = careful.filterNot(::isShown)
        assertTrue(hidden.size * 10 <= careful.size, "${hidden.size} of ${careful.size} are hidden:\n" + hidden.joinToString("\n"))
        println("careful sentences hidden: ${hidden.size} of ${careful.size}")
    }
}
