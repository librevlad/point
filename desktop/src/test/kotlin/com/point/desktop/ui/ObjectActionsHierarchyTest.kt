package com.point.desktop.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.point.core.flow.capabilities.sharedCapabilities
import com.point.core.model.Feature
import com.point.core.model.ObjectKind
import com.point.core.model.ObjectState
import com.point.core.model.PointObject
import com.point.core.model.ScratchRef
import com.point.desktop.DesktopRegistry
import com.point.desktop.DesktopResolver
import com.point.desktop.DesktopState
import com.point.desktop.InboxItem
import com.point.desktop.ObjectSource
import com.point.desktop.desktopCapabilities
import org.junit.Rule
import org.junit.Test

/**
 * Список действий на компьютере ведёт себя как на телефоне (ревью экранов 02.09.2026).
 *
 * Компьютер показывал ВСЕ действия группы сразу: у снимка выходила стена в два десятка
 * одинаковых строк — «помочь выбрать» превращалось в «вывалить всё, что умею». Телефон тем
 * же общим правилом (`likelyCount`, #879) показывает вероятное, а остальное — по просьбе.
 */
class ObjectActionsHierarchyTest {

    @get:Rule val compose = createComposeRule()

    private val state = DesktopState(
        registry = DesktopRegistry(desktopCapabilities { true } + sharedCapabilities()),
        resolver = DesktopResolver(emptySet()),
        clipboard = { },
    )

    private fun shot(): InboxItem {
        val obj = PointObject(
            "shot",
            "image/png",
            ScratchRef("/tmp/снимок.png"),
            ObjectState(ObjectKind.IMAGE, setOf(Feature.HAS_TEXT)),
        )
        val item = InboxItem(obj)
        state.onReceived(item, ObjectSource.LOCAL)
        return state.items.value.first { it.obj.id == obj.id }
    }

    private fun show(item: InboxItem) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            PointDesktopTheme {
                ObjectPane(state = state, item = item)
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    @Test
    fun `real HTTP storage refusal reaches the rendered Windows message`() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val words = "Server storage is full; try again later."
        server.createContext("/d") { ex ->
            ex.requestBody.use { it.readBytes() }
            requests.incrementAndGet()
            val body = """{"error":"full","message":"$words"}""".toByteArray()
            ex.sendResponseHeaders(507, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            ex.close()
        }
        server.start()
        val file = java.io.File.createTempFile("point-refusal", ".txt").apply { writeText("Synthetic QA") }
        try {
            val capability = com.point.core.flow.capabilities.DropLinkCapability()
            val realizer = com.point.core.flow.DropLinkRealizer(
                com.point.desktop.DesktopDropLink("http://127.0.0.1:${server.address.port}") { "synthetic" },
                keeper = { _, _ -> error("Refused upload must not create a link") },
            )
            val resolver = DesktopResolver(setOf(realizer))
            val pc = DesktopState(DesktopRegistry(setOf(capability), resolver::canRun), resolver, clipboard = {})
            val item = InboxItem(PointObject(
                "qa-refusal", "text/plain", ScratchRef(file.absolutePath), ObjectState(ObjectKind.TEXT),
                mapOf("name" to "qa.txt"),
            ))
            pc.onReceived(item, ObjectSource.LOCAL)
            pc.onBubble(item, pc.bubblesFor(item).first { it.capabilityId == capability.id })
            compose.waitUntil(timeoutMillis = 10_000) { pc.failureNotice.value != null }
            org.junit.Assert.assertEquals(1, requests.get())
            val expected = com.point.core.flow.serverRefusedDrop("", 507)
            org.junit.Assert.assertEquals(expected, pc.message.value)
            org.junit.Assert.assertFalse(expected.contains(words))
            compose.mainClock.autoAdvance = false
            compose.setContent { PointDesktopTheme { WindowMessage(pc) } }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithText(expected).assertIsDisplayed()
            compose.mainClock.advanceTimeBy(com.point.desktop.MESSAGE_LIVES_MS + 1000)
            compose.waitForIdle()
            compose.onNodeWithText(expected).assertIsDisplayed()
            compose.onNodeWithText(com.point.core.model.tr("Повторить")).performClick()
            compose.waitUntil(timeoutMillis = 10_000) { requests.get() == 2 && pc.failureNotice.value != null }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithText(expected).assertIsDisplayed()
            compose.onNodeWithText(com.point.core.model.tr("Закрыть")).performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            org.junit.Assert.assertNull(pc.message.value)
            org.junit.Assert.assertEquals(2, requests.get())
        } finally {
            server.stop(0)
            file.delete()
        }
    }

    @Test
    fun `группа показывает вероятное, остальное открывается по просьбе`() {
        show(shot())

        // «Показать ещё N» есть у свёрнутых групп — значит список не вывален целиком.
        compose.onAllNodesWithText("Показать ещё", substring = true)
            .fetchSemanticsNodes().isNotEmpty()
            .let { org.junit.Assert.assertTrue("группы не свёрнуты — экран вываливает всё", it) }
    }

    @Test
    fun `по просьбе открывается остальное, и его можно свернуть обратно`() {
        show(shot())

        compose.onAllNodesWithText("Показать ещё", substring = true)[0].performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        compose.onNodeWithText("Свернуть").assertExists()
    }
}
