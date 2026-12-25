package app.leafdam.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class WordBreakTest {
    private val j = WORD_JOINER

    @Test
    fun aKoreanWordStaysTogetherAndSpacesStayBreakable() {
        assertEquals("물${j}주${j}기 일${j}정", keepWords("물주기 일정"))
        assertEquals("기${j}록${j}은 이 기${j}기${j}에", keepWords("기록은 이 기기에"))
    }

    @Test
    fun digitsLettersAndPunctuationStayWithTheHangulTheyTouch() {
        assertEquals("08:05${j}에", keepWords("08:05에"))
        assertEquals("ZIP${j}으${j}로", keepWords("ZIP으로"))
        assertEquals("3${j}일${j}마${j}다", keepWords("3일마다"))
        assertEquals("(${j}오${j}늘${j})", keepWords("(오늘)"))
        assertEquals("비${j}료${j}·${j}분${j}갈${j}이", keepWords("비료·분갈이"))
    }

    @Test
    fun aDayIsOneWordWithItsWeekday() {
        assertEquals("1${j}월\u00A015${j}일 · 3${j}일\u00A0뒤", keepWords("1월 15일 · 3일 뒤"))
        assertEquals("다${j}음${j}은 1${j}월\u00A02${j}일\u00A0(${j}토${j})", keepWords("다음은 1월 2일 (토)"))
        assertEquals("2${j}일\u00A0지${j}남", keepWords("2일 지남"))
        assertEquals("2${j}일\u00A0전", keepWords("2일 전"))
        assertEquals("3${j}일 동${j}안", keepWords("3일 동안"))
    }

    @Test
    fun textWithoutHangulAndLineBreaksAreLeftAlone() {
        assertEquals("", keepWords(""))
        assertEquals("가", keepWords("가"))
        assertEquals("name@example.com 2027-01-12", keepWords("name@example.com 2027-01-12"))
        assertEquals("첫${j}째\n둘${j}째", keepWords("첫째\n둘째"))
    }
}
