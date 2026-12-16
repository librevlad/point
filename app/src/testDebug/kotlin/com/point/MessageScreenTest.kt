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
        val server = java.net.ServerSocket(0, 0, java.net.InetAddress.getByName("127.0.0.1"))
        val posts = java.util.concurrent.atomic.AtomicInteger()
        val words = "Server storage is full; try again later."
        val payload = java.io.File.createTempFile("point-refusal-qa", ".txt").apply { writeText("Synthetic QA") }
        val worker = Thread {
            while (!server.isClosed) {
                runCatching {
                    server.accept().use { socket ->
                        val input = socket.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) {
                            val b = input.read()
                            if (b < 0) return@use
                            head.append(b.toChar())
                        }
                        val lines = head.toString().split("\r\n")
                        var remaining = lines.drop(1).firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                        while (remaining > 0) {
                            val n = input.read(ByteArray(minOf(remaining, 4096)))
                            if (n < 0) return@use
                            remaining -= n
                        }
                        val post = lines.first().startsWith("POST ")
                        val first = post && posts.incrementAndGet() == 1
                        val code = if (!post) 204 else if (first) 503 else 507
                        val body = if (!post) "" else if (first) """{"error":"busy","message":"Try again"}"""
                            else """{"error":"full","message":"$words"}"""
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val response = "HTTP/1.1 $code Test\r\nContent-Length: ${bytes.size}\r\n" +
                            (if (first) "Retry-After: 0\r\n" else "") + "Connection: close\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(response.toByteArray(Charsets.ISO_8859_1))
                            write(bytes)
                            flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val pc = com.point.core.flow.LinkedPc("qa-pc", "Synthetic PC")
            val rpc = com.point.core.flow.RelayRpcClient(
                "http://127.0.0.1:${server.localPort}",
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
                "qa", "text/plain", com.point.core.model.ScratchRef(payload.absolutePath),
                com.point.core.model.ObjectState(com.point.core.model.ObjectKind.TEXT),
                mapOf("name" to "synthetic"),
            )
            val result = kotlinx.coroutines.runBlocking {
                com.point.executors.PcRealizer(links, com.point.core.flow.RelayPcTransport(rpc), store).perform(input, null)
            } as com.point.core.model.ActionResult.Failure
            assertEquals("HTTP POST count, result: ${result.reason}", 2, posts.get())
            val expected = com.point.core.flow.pcUnreachableText(com.point.core.flow.PcUnreachable.SERVER_FULL)
            assertEquals(expected, result.reason)
            assertTrue(result.reason != words)
            compose.setContent {
                PointHost(
                    state = FlowUiState(message = result.reason, messageOutcome = Outcome.FAILED),
                    onBubble = {}, onSubmitInput = {}, onCancelInput = {},
                )
            }
            compose.onNodeWithText(expected).assertExists()
            compose.onNodeWithText(words).assertDoesNotExist()
            compose.onNodeWithText(com.point.core.flow.pcUnreachableText(com.point.core.flow.PcUnreachable.SERVER_SILENT)).assertDoesNotExist()
        } finally {
            server.close()
            worker.join(1000)
            payload.delete()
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
