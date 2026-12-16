package com.point.core.flow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentSearchBoundaryRegressionTest {
    @Test fun emptyAndMissingPagesDoNotJoinWords() {
        val text = "Итого\n\n\n\nк оплате 1 450,00"
        val third = text.indexOf("к оплате")
        val starts = listOf(PageStart(1, 0), PageStart(2, 7), PageStart(3, third))
        assertTrue(findInDocumentText(text, "итого к оплате", starts).isEmpty())
        assertTrue(findInDocumentText(text, "итогок", starts).isEmpty())
        assertTrue(findInDocumentText(text, "итого к оплате", listOf(starts.first(), starts.last())).isEmpty())
        assertEquals(listOf(third), findInDocumentText(text, "к оплате 1.450,00", starts))
    }

    @Test fun familiarSpellingsPreserveOffsets() {
        assertEquals(listOf(0), findInText("Счёт", "счет"))
        assertEquals(listOf(0), findInText("пʼять", "пять"))
        assertEquals(listOf(0), findInText("пʼять", "п'ять"))
        assertEquals(listOf(0), findInText("1 450,00", "1.450,00"))
    }

    @Test fun meaningfulDistinctionsRemain() {
        assertTrue(findInText("01.12.2020", "01122020").isEmpty())
        assertTrue(findInText("14.2", "142").isEmpty())
        assertTrue(findInText("і", "и").isEmpty())
        assertTrue(findInText("Итого", " — ... ").isEmpty())
    }
}
