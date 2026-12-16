package com.point.desktop.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import com.point.core.flow.*
import com.point.core.model.*
import com.point.desktop.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PhoneReadingIsSeenOnPcTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val temp = TemporaryFolder()

    @Test fun completedDocumentKeepsFullReadingAndDisplaysLatePhoneReading() {
        val source = temp.newFile("fixture.pdf")
        org.apache.pdfbox.pdmodel.PDDocument().use { doc ->
            repeat(3) { doc.addPage(org.apache.pdfbox.pdmodel.PDPage()) }
            doc.save(source)
        }
        val primary = keepTextBesideDocument(source, "Full PC reading, fixture tail")!!
        val resolver = DesktopResolver(setOf(FindRealizer()))
        val state = DesktopState(DesktopRegistry(desktopCapabilities(), runnable = resolver::canRun),
            resolver, clipboard = {}, linked = { true })
        val item = Inbox(temp.newFolder("inbox")).addFile(source.absolutePath)
        state.setPhoneCaps(advertisedActions(listOf(ReadDocumentCapability())), persist = false)
        // A known complete scan, not a live account or a real phone.
        val complete = item.copy(obj = item.obj.copy(
            state = item.obj.state.with(Feature.HAS_TEXT),
            metadata = item.obj.metadata + mapOf(
                META_OCR_TEXT_REF to primary.absolutePath,
                META_OCR_TEXT_COVERAGE to "1-3/3",
                investigationKey(KnownCapabilities.IMAGE_TEXT) to InvestigationState.FOUND.wire,
            ),
        ))
        state.onReceived(complete)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val items by state.items.collectAsState()
            PointDesktopTheme { ObjectPane(state = state, item = items.single()) }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.onNodeWithText("Full PC reading, fixture tail").assertExists()
        assertTrue(state.phoneActionsFor(state.items.value.single()).none {
            it.id == KnownCapabilities.READ_DOCUMENT.value
        })
        val f = PcResultFields
        compose.runOnIdle {
            assertTrue(state.onExecutionResult(complete.obj.id, mapOf(
                PcExecFields.ACTION to KnownCapabilities.READ_DOCUMENT.value,
                PcExecFields.LABEL to "Прочитать документ",
                f.OUTCOME to f.DONE,
                f.UNDERSTOOD + META_READ_TEXT to "Partial phone reading fixture",
                f.UNDERSTOOD + META_OCR_TEXT_COVERAGE to "1-2/3",
                f.UNDERSTOOD + investigationKey(KnownCapabilities.IMAGE_TEXT) to
                    InvestigationState.INSUFFICIENTLY_INVESTIGATED.wire,
            ), born = null) is ActionResult.Done)
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.onNodeWithText("Full PC reading, fixture tail").assertExists()
        compose.onNodeWithText("Partial phone reading fixture").assertExists()
        compose.onNodeWithText("Другое чтение:", substring = true).assertExists()
        compose.onNodeWithText("2 из 3", substring = true).assertExists()
        assertEquals("Full PC reading, fixture tail", primary.readText())
        assertTrue(state.phoneActionsFor(state.items.value.single()).none {
            it.id == KnownCapabilities.READ_DOCUMENT.value
        })
    }
}
