package com.point.desktop

import com.point.core.flow.META_ALT_SUFFIX
import com.point.core.flow.META_OCR_TEXT_REF
import com.point.core.flow.altValue
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PhoneReadingStorageTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `separate phone readings do not overwrite existing files`() {
        val source = temp.newFile("fixture.pdf")
        val primary = keepTextBesideDocument(source, "complete")!!
        val label = "Phone reading (100 of 150 pages)"
        val collision = File(source.parentFile, source.name + " — " + label + ".txt")
        collision.writeText("existing unrelated file")
        val first = keepPhoneReadingBesideDocument(source, "partial one", label)!!
        val second = keepPhoneReadingBesideDocument(source, "partial two", label)!!
        assertEquals("complete", primary.readText())
        assertEquals("existing unrelated file", collision.readText())
        assertNotEquals(first, second)
        assertEquals("partial one", first.readText())
        assertEquals("partial two", second.readText())
        val foreign = File(temp.newFolder("outside"), first.name).apply { writeText("foreign") }
        val unrelated = temp.newFile("unrelated.txt")
        val metadata = mapOf(
            META_OCR_TEXT_REF to primary.absolutePath,
            META_OCR_TEXT_REF + META_ALT_SUFFIX to altValue(
                listOf(first.absolutePath, second.absolutePath, foreign.absolutePath,
                    unrelated.absolutePath, primary.absolutePath, first.absolutePath),
            ),
        )
        assertEquals(listOf(first, second), localAlternativeReadings(source, metadata))
    }

    @Test fun `missing destination does not pretend to have saved a reading`() {
        val missing = File(temp.root, "nonexistent/fixture.pdf")
        assertNull(keepPhoneReadingBesideDocument(missing, "partial", "Phone reading"))
    }
}
