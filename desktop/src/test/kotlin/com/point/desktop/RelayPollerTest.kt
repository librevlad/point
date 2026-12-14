package com.point.desktop

import com.point.core.flow.DeviceKind
import com.point.core.flow.KeptLetters
import com.point.core.flow.LinkedPc
import com.point.core.flow.PointAccount
import com.point.core.flow.RelayCrypto
import com.point.core.flow.RelayRpc
import com.point.core.flow.encodePcFrame
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Живой прогон 2026-08-09: приложение на компьютере упало, пока разбирало письмо.
 * Приём был подтверждён сразу после скачивания, поэтому объект человека исчез с
 * сервера навсегда, а телефон сказал «компьютер не отвечает» (#680).
 */
class RelayPollerTest {

    @get:Rule val tmp = TemporaryFolder()

    private val key = ByteArray(32) { (it + 1).toByte() }
    private val phone = LinkedPc("phone-1", "Телефон")
    private val me = PointAccount("pc-1", "пропуск", "me@example.com", "Компьютер", DeviceKind.PC)

    private val received = mutableListOf<String>()
    private lateinit var lettersDir: File

    private class Box(letter: ByteArray, private val emptyLongPollMs: Long = 0) {
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val letterId = "00000000000000000001-aa"

        var waiting: ByteArray? = letter
        var acked = false
        var posted = 0
        val getQueries = mutableListOf<String?>()

        fun base(): String = "http://127.0.0.1:" + server.address.port

        fun start() {
            server.createContext("/") { ex -> handle(ex) }
            server.executor = null
            server.start()
        }

        fun stop() = server.stop(0)

        private fun handle(ex: HttpExchange) {
            ex.requestBody.readBytes()
            if (ex.requestMethod == "GET") getQueries += ex.requestURI.rawQuery
            val letter = waiting
            when {
                ex.requestURI.path.endsWith("/ack") -> {
                    acked = true
                    waiting = null
                    ex.sendResponseHeaders(200, -1)
                }

                ex.requestMethod == "POST" -> {
                    posted++
                    ex.sendResponseHeaders(200, -1)
                }
                letter == null -> {
                    if (ex.requestURI.rawQuery == "wait=20" && emptyLongPollMs > 0) Thread.sleep(emptyLongPollMs)
                    ex.sendResponseHeaders(204, -1)
                }
                else -> {
                    ex.responseHeaders.add("X-Blob-Id", letterId)
                    ex.sendResponseHeaders(200, letter.size.toLong())
                    ex.responseBody.use { it.write(letter) }
                }
            }
            ex.close()
        }
    }

    private fun sealedObject(): ByteArray = RelayCrypto.seal(
        key,
        encodePcFrame(
            mapOf(
                RelayRpc.KIND to RelayRpc.OBJECT,
                RelayRpc.ID to "письмо-1",
                "name" to "чек.txt",
                "mime" to "text/plain",
            ),
            "чек".toByteArray(Charsets.UTF_8),
        ),
    )

    private val told = mutableListOf<String>()

    private fun poller(box: Box, onContact: (String) -> Unit): RelayPoller = RelayPoller(
        serverUrl = box.base(),
        account = { me },
        peers = { listOf(phone) },
        secrets = { key },
        requests = RelayRequests(
            remoteActions = { emptyList() },
            outbox = Outbox(tmp.newFolder()),
            onPhoneCaps = {},
            clipboardGet = { null },
            clipboardSet = {},
            onObject = { name, _, _, _, _, _ ->
                received += name
                null
            },
        ),

        // Новый разбор поверх той же папки — это и есть следующий запуск приложения.
        letters = KeptLetters(lettersDir),
        onContact = onContact,
        onLost = { told += it },
    )

    @Test
    fun `сорвавшийся разбор не стоит человеку объекта`() {
        lettersDir = tmp.newFolder()
        val box = Box(sealedObject())
        box.start()
        try {
            val fell = runCatching { poller(box) { error("приложение упало на разборе") }.once() }

            assertTrue("разбор не сорвался — проверять нечего", fell.isFailure)
            assertEquals("объект принят вопреки падению", emptyList<String>(), received)
            assertTrue("сервер всё ещё держит письмо — придёт второй раз", box.acked)

            poller(box) { }.once()

            assertEquals("объект пропал вместе с падением", listOf("чек.txt"), received)
            assertEquals(
                "A retained letter must not wait for a new arrival",
                listOf("wait=20", null),
                box.getQueries,
            )
        } finally {
            box.stop()
        }
    }

    @Test
    fun `retained recovery bypasses an actual empty long poll`() {
        lettersDir = tmp.newFolder()
        // Full 20 s is opt-in for local timing, regular CI verifies the same HTTP route quickly.
        val simulatedWait = if (System.getenv("POINT_LATENCY_PROBE") == "1") 20_000L else 100L
        val box = Box(sealedObject(), simulatedWait)
        box.start()
        try {
            assertTrue(runCatching { poller(box) { error("synthetic interruption") }.once() }.isFailure)
            assertTrue(box.acked)
            assertTrue(KeptLetters(lettersDir).waiting().isNotEmpty())

            // The pre-fix network step: empty mailbox with wait=20, even with local work pending.
            val baselineStart = System.nanoTime()
            com.point.core.flow.Mailbox(box.base(), { me.deviceToken }).take(me.deviceId, 20) {}
            val baselineMs = (System.nanoTime() - baselineStart) / 1_000_000

            val recoveredAt = System.nanoTime()
            poller(box) {}.once()
            val fixedMs = (System.nanoTime() - recoveredAt) / 1_000_000
            println("POINT_LATENCY retained_empty_wait_ms=$baselineMs fixed_recovery_ms=$fixedMs simulated_server_wait_ms=$simulatedWait")
            assertTrue("baseline must exercise the wait", baselineMs >= simulatedWait)
            assertEquals(listOf("wait=20", "wait=20", null), box.getQueries)
            assertEquals(listOf("чек.txt"), received)
            assertTrue(KeptLetters(lettersDir).waiting().isEmpty())
        } finally {
            box.stop()
        }
    }

    /**
     * Кто отозвался, названо по имени (#1108): по этому голосу компьютер решает, проснулся
     * ли телефон, в который он стучал. Безымянное «кто-то из круга» поднимал и второй
     * компьютер — и досмотр стука замолкал, ничего про телефон не узнав.
     */
    @Test
    fun `отозвавшееся устройство названо по имени`() {
        lettersDir = tmp.newFolder()
        val box = Box(sealedObject())
        box.start()
        try {
            val spoke = mutableListOf<String>()
            poller(box) { spoke += it }.once()

            assertEquals("компьютер не знает, кто именно к нему пришёл", listOf(phone.deviceId), spoke)
        } finally {
            box.stop()
        }
    }

    @Test
    fun `разобранное письмо не разбирается второй раз`() {
        lettersDir = tmp.newFolder()
        val box = Box(sealedObject())
        box.start()
        try {
            poller(box) { }.once()
            poller(box) { }.once()

            assertEquals(listOf("чек.txt"), received)
            assertEquals("письмо осталось ждать разбора", emptyList<String>(), KeptLetters(lettersDir).waiting())
        } finally {
            box.stop()
        }
    }

    @Test
    fun `письмо, так и не принятое, называется обеим сторонам`() {

        // #1409: после последней попытки письмо молча лежало шифртекстом, а в консоль, которой
        // у установленного Point нет, уходило «дальше оно просто полежит».
        lettersDir = tmp.newFolder()
        val box = Box(sealedObject())
        box.start()
        try {
            repeat(KeptLetters(lettersDir).tries) {
                runCatching { poller(box) { error("приложение упало на разборе") }.once() }
            }
            assertEquals(emptyList<String>(), told)

            poller(box) { }.once()

            assertEquals("объект принят повтором того, что валило приложение", emptyList<String>(), received)
            assertEquals("человеку у компьютера не сказано", 1, told.size)
            assertTrue(told.single(), told.single().contains("чек.txt"))
            assertTrue("телефону не ушёл отказ", box.posted >= 1)
            assertEquals("письмо осталось лежать", emptyList<String>(), KeptLetters(lettersDir).exhausted())
        } finally {
            box.stop()
        }
    }

    @Test
    fun `слово о непринятом называет объект и время`() {
        val words = lostLetterWords("чек.txt", 0L, java.time.ZoneOffset.UTC)

        assertTrue(words, words.contains("«чек.txt»"))
        assertTrue(words, words.contains("01.01 00:00"))
        assertTrue(words, words.contains("ещё раз"))
        assertTrue(lostLetterWords(null, null).startsWith("Объект с телефона"))
    }
}
