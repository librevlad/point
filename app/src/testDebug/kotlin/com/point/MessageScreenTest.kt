package com.point

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.point.core.ui.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MessageScreenTest {

    @get:Rule val compose = createComposeRule()

    @Test fun `real HTTP busy then full reaches the Android message screen`() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val posts = java.util.concurrent.atomic.AtomicInteger()
        val words = "Server storage is full; try again later."
        server.createContext("/") { ex ->
            ex.requestBody.use { it.readBytes() }
            if (ex.requestMethod != "POST") {
                ex.sendResponseHeaders(204, -1)
            } else {
                val first = posts.incrementAndGet() == 1
                val body = if (first) """{"error":"busy","message":"Try again"}"""
                    else """{"error":"full","message":"$words"}"""
                if (first) ex.responseHeaders.add("Retry-After", "0")
                val bytes = body.toByteArray()
                ex.sendResponseHeaders(if (first) 503 else 507, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            ex.close()
        }
        server.start()
        try {
            val pc = com.point.core.flow.LinkedPc("qa-pc", "Synthetic PC")
            val rpc = com.point.core.flow.RelayRpcClient(
                "http://127.0.0.1:${server.address.port}",
                account = { com.point.core.flow.PointAccount(
                    "qa-phone", "synthetic", "qa@example.invalid", "Synthetic phone", com.point.core.flow.DeviceKind.PHONE,
                ) },
                secrets = { ByteArray(32) { 1 } },
                waitSeconds = 1,
            )
            val links = object : com.point.core.flow.PcLinks {
                override fun current() = pc
                override suspend fun save(pc: com.point.core.flow.LinkedPc) = Unit
                override suspend fun clear() = Unit
            }
            val store = object : com.point.core.flow.ObjectStore {
                override suspend fun ingest(sourceUri: String, mime: String) = error("not needed")
                override suspend fun ingestMultiple(sources: List<String>) = error("not needed")
                override suspend fun put(result: com.point.core.model.ResultObject, from: com.point.core.model.PointObject?, by: com.point.core.model.CapabilityId?) = error("not needed")
                override suspend fun children(collection: com.point.core.model.PointObject, limit: Int) = error("not needed")
                override suspend fun readText(obj: com.point.core.model.PointObject, limit: Int) = error("not needed")
                override suspend fun newScratchFile(extension: String) = error("not needed")
                override suspend fun clear() = Unit
            }
            val input = com.point.core.model.PointObject(
                "qa", "text/uri-list", com.point.core.model.ValueRef("https://example.invalid"),
                com.point.core.model.ObjectState(com.point.core.model.ObjectKind.URL),
                mapOf("name" to "synthetic"),
            )
            val result = kotlinx.coroutines.runBlocking {
                com.point.executors.PcRealizer(links, com.point.core.flow.RelayPcTransport(rpc), store).perform(input, null)
            } as com.point.core.model.ActionResult.Failure
            assertEquals(2, posts.get())
            assertEquals(words, result.reason)
            compose.setContent {
                PointHost(
                    state = FlowUiState(message = result.reason, messageOutcome = Outcome.FAILED),
                    onBubble = {}, onSubmitInput = {}, onCancelInput = {},
                )
            }
            compose.onNodeWithText(words).assertExists()
            compose.onNodeWithText(com.point.core.flow.pcUnreachableText(com.point.core.flow.PcUnreachable.SERVER_SILENT)).assertDoesNotExist()
        } finally {
            server.stop(0)
        }
    }

    @Test fun `у сообщения без объекта есть кнопка выхода, и она зовёт выход`() {
        var left = false
        compose.setContent {
            PointHost(
                state = FlowUiState(message = "Ключ AI сохранён", messageOutcome = Outcome.DONE),
                onBubble = {},
                onSubmitInput = {},
                onCancelInput = {},
                onDismissMessage = { left = true },
            )
        }
        compose.onNodeWithText("Ключ AI сохранён").assertExists()
        compose.onNodeWithText("Готово").performClick()
        assertTrue("кнопка выхода нарисована, но никуда не ведёт", left)
    }

    @Test fun `у отказа выход назван своим словом`() {
        compose.setContent {
            PointHost(
                state = FlowUiState(message = "Объект недоступен", messageOutcome = Outcome.FAILED),
                onBubble = {},
                onSubmitInput = {},
                onCancelInput = {},
            )
        }

        compose.onNodeWithText("Понятно").assertExists()
        compose.onNodeWithText("Готово").assertDoesNotExist()
    }

    @Test fun `слово на выходе зависит от исхода`() {
        assertEquals("Готово", messageExitLabel(Outcome.DONE))
        assertEquals("Готово", messageExitLabel(Outcome.NONE))
        assertEquals("Понятно", messageExitLabel(Outcome.FAILED))
    }

    @Test fun `под отказом про ключ стоит предложение, и оно ведёт к экрану ключей`() {
        var opened = false
        compose.setContent {
            PointHost(
                state = FlowUiState(
                    message = "AI недоступен — задайте свой ключ",
                    messageOutcome = Outcome.FAILED,
                ),
                onBubble = {},
                onSubmitInput = {},
                onCancelInput = {},
                onOpenKeySettings = { opened = true },
            )
        }
        compose.onNodeWithText("AI недоступен — задайте свой ключ").assertExists()

        compose.onNodeWithText("Задать свой ключ AI").performClick()

        assertTrue("предложение нарисовано, но никуда не ведёт", opened)
    }

    @Test fun `у постороннего отказа предложения про ключ нет`() {
        compose.setContent {
            PointHost(
                state = FlowUiState(message = "Объект недоступен", messageOutcome = Outcome.FAILED),
                onBubble = {},
                onSubmitInput = {},
                onCancelInput = {},
            )
        }
        compose.onNodeWithText("Задать свой ключ AI").assertDoesNotExist()
    }
}
