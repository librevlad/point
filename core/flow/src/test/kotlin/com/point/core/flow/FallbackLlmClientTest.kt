package com.point.core.flow

import com.point.core.model.ObjectKind
import com.point.core.model.ObjectState
import com.point.core.model.PointObject
import com.point.core.model.ResultObject
import com.point.core.model.ScratchRef
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FallbackLlmClientTest {

    private val obj = PointObject("id", "text/plain", ScratchRef("/x"), ObjectState(ObjectKind.TEXT))

    private val facts = TestAiFacts()

    private fun chain(
        providers: List<LlmClient>,
        network: NetworkAvailability = NetworkAvailability { true },
        yolo: com.point.core.flow.YoloMode = com.point.core.flow.YoloMode.OFF,
    ) = FallbackLlmClient(providers, facts, network, yolo)

    private fun yoloOn() = object : com.point.core.flow.YoloMode {
        override fun enabled() = true
        override suspend fun setEnabled(enabled: Boolean) = Unit
    }

    private fun ok(tag: String) = object : LlmClient {
        override suspend fun run(obj: PointObject, prompt: String) =
            ResultObject(ObjectKind.TEXT, "text/markdown", ScratchRef("/out/$tag"))
    }

    private fun failing(message: String) = object : LlmClient {
        override suspend fun run(obj: PointObject, prompt: String): ResultObject = error(message)
    }

    @Test
    fun `returns the first provider that succeeds`() = runTest {
        val client = chain(listOf(ok("primary"), ok("secondary")))
        assertEquals("/out/primary", client.run(obj, "hi").uri.value)
    }

    @Test
    fun `falls back to the next provider when the first fails (e g 429)`() = runTest {
        val client = chain(listOf(failing(serviceRefusal(429)), ok("openai")))
        assertEquals("/out/openai", client.run(obj, "hi").uri.value)
    }

    /**
     * Отказы доходят все — но словами (#1236). Раньше тест требовал обратного: чтобы на
     * баннере стояли «Gemini HTTP 429» и «OPENAI_API_KEY», то есть цементировал дефект.
     */
    @Test
    fun `сводка отказов доносит каждый — без кодов протокола и имён ключей сборки`() = runTest {
        val client = chain(listOf(failing(serviceRefusal(500)), failing("AI не настроен — $AI_KEY_HINT")))

        val said = runCatching { client.run(obj, "hi") }.exceptionOrNull()?.message.orEmpty()

        assertTrue(said, said.contains(serviceRefusal(500)))
        assertTrue(said, said.contains(AI_KEY_HINT))
        assertFalse(said, said.contains("HTTP", ignoreCase = true))
        assertFalse(said, said.contains("API_KEY"))
    }

    @Test
    fun `collapses a wall of network errors into one line (issue 48)`() = runTest {
        val client = chain(
            List(8) { failing("""Unable to resolve host "api.groq.com": No address associated with hostname""") },
        )
        val error = runCatching { client.run(obj, "hi") }.exceptionOrNull()
        assertEquals(CONNECTION_LOST_TEXT, error?.message)
        assertFalse(error?.message?.contains("resolve host") == true)
    }

    /**
     * Догадка по чужой строке не выдаётся за факт о телефоне (#1237).
     *
     * Сводка ловит «timed out» и «Connection reset» — так отвечает и молчащий сервис при живом
     * интернете. Человеку говорили «На телефоне нет интернета. Подключитесь» — причина ложная,
     * и шаг ложный: подключаться ему не к чему, интернет у него есть. Про телефон говорит
     * только тот, кто телефон и спросил.
     */
    @Test
    fun `сервис молчал, а интернет есть — человеку не говорят, что интернета нет`() = runTest {
        val client = chain(
            listOf(failing("Read timed out"), failing("Connection reset by peer")),
            network = NetworkAvailability { true },
        )

        val said = runCatching { client.run(obj, "hi") }.exceptionOrNull()?.message.orEmpty()

        assertEquals(CONNECTION_LOST_TEXT, said)
        assertFalse("телефон этого не подтверждал: «$said»", said == NO_NETWORK_TEXT)
        assertTrue("шаг человеку назван: «$said»", said.contains("ещё раз"))
    }

    @Test
    fun `исчерпанная квота — одна фраза про бесплатное, а не склейка провайдерских строк`() = runTest {

        val client = chain(
            listOf(
                failing("openrouter: бесплатное чтение на сегодня закончилось — попробуйте завтра"),
                failing(serviceRefusal(429)),
            ),
        )

        val error = runCatching { client.run(obj, "hi") }.exceptionOrNull()

        assertTrue(error?.message, error?.message?.contains("попробуйте завтра") == true)
        assertFalse("нашей кухни в отказе быть не должно", error?.message?.contains("платить") == true)
        assertFalse(error?.message, error?.message?.contains("HTTP") == true)
    }

    @Test
    fun `no providers asks the user to set a key`() = runTest {
        val error = runCatching { chain(emptyList()).run(obj, "hi") }.exceptionOrNull()
        assertTrue(error?.message?.contains("задайте свой ключ") == true)
    }

    private val image = PointObject("i", "image/png", ScratchRef("/x.png"), ObjectState(ObjectKind.IMAGE))

    private fun textOnly() = object : LlmClient {
        override suspend fun run(obj: PointObject, prompt: String): ResultObject = error("must not run for an image")
        override fun canHandle(obj: PointObject) = !obj.mime.startsWith("image/")
    }

    @Test
    fun `an image skips text-only providers and reaches a vision one`() = runTest {
        val client = chain(listOf(textOnly(), ok("vision")))
        assertEquals("/out/vision", client.run(image, "опиши").uri.value)
    }

    @Test
    fun `an image with only text-only providers gives a clear no-model error, not a false answer`() = runTest {
        val error = runCatching { chain(listOf(textOnly())).run(image, "опиши") }.exceptionOrNull()
        assertTrue(error?.message?.contains("прочитать нечем") == true)
    }

    private fun strong(tag: String) = object : LlmClient {
        override suspend fun run(obj: PointObject, prompt: String) =
            ResultObject(ObjectKind.TEXT, "text/markdown", ScratchRef("/out/$tag"))
        override val strongVision = true
    }

    @Test
    fun `an image leads with a strong vision model, but text keeps the original order`() = runTest {
        val client = chain(listOf(ok("weak"), strong("strong")))
        assertEquals("/out/strong", client.run(image, "опиши").uri.value)
        assertEquals("/out/weak", client.run(obj, "hi").uri.value)
    }

    private val voice = PointObject("v", "audio/ogg", ScratchRef("/x.ogg"), ObjectState(ObjectKind.AUDIO))

    private fun deaf() = object : LlmClient {
        override suspend fun run(obj: PointObject, prompt: String): ResultObject =
            error("must not run for audio")
        override fun canHandle(obj: PointObject) = !obj.mime.startsWith("audio/")
    }

    @Test
    fun `запись минует глухих провайдеров и доходит до слышащего`() = runTest {

        val client = chain(listOf(deaf(), ok("audio")))

        assertEquals("/out/audio", client.run(voice, "расшифруй").uri.value)
    }

    @Test
    fun `на записи подсказка просит ключ с поддержкой аудио, а не изображений`() = runTest {
        val error = runCatching { chain(listOf(deaf())).run(voice, "расшифруй") }.exceptionOrNull()

        assertTrue(error?.message?.contains("с поддержкой аудио") == true)
        assertFalse("картинка тут ни при чём", error?.message?.contains("изображени") == true)
    }

    private fun unconfigured() = object : LlmClient {
        override val configured = false
        override suspend fun run(obj: PointObject, prompt: String): ResultObject =
            error("задайте свой ключ — откройте «Настройки» на домашнем экране")
    }

    private fun offline() = object : LlmClient {
        override suspend fun run(obj: PointObject, prompt: String): ResultObject =
            error("Unable to resolve host \"openrouter.ai\": No address associated with hostname")
    }

    @Test
    fun `без сети человек читает «нет подключения», а не про ключ и хвост исключения`() = runTest {
        // Живой прогон 2026-08-09 (эмулятор, offline): «AI недоступен — задайте свой
        // ключ …; Unable to resolve host…» — ненастроенный провайдер шумел в диагноз.
        val error = runCatching {
            chain(listOf(unconfigured(), offline())).run(obj, "пойми")
        }.exceptionOrNull()

        // Телефон в этом прогоне отвечает «сеть есть», поэтому и слово — про оборвавшуюся
        // связь, а не про выключенный интернет (#1237): утверждать за телефон нечем.
        assertEquals(CONNECTION_LOST_TEXT, error?.message)
        assertFalse(error?.message, error?.message?.contains("ключ") == true)
        assertFalse(error?.message, error?.message?.contains("resolve host") == true)
    }

    @Test
    fun `совсем нет настроенных провайдеров — честное «задайте ключ», без списка обломков`() = runTest {
        val error = runCatching {
            chain(listOf(unconfigured())).run(obj, "пойми")
        }.exceptionOrNull()

        assertTrue(error?.message?.contains("задайте свой ключ") == true)
        assertFalse(error?.message?.contains("resolve host") == true)
    }

    @Test
    fun `на телефоне нет сети — ни один провайдер не получает запрос`() = runTest {
        // Решение владельца (#690, #691): «Перед выходом наружу Point спрашивает у
        // телефона, есть ли сеть. Нет — говорит сразу, не отправив ни одного запроса».
        val calls = mutableListOf<String>()
        val spies = listOf(spy("primary", calls), spy("secondary", calls))

        val error = runCatching {
            chain(spies, network = NetworkAvailability { false }).run(obj, "пойми")
        }.exceptionOrNull()

        assertEquals(NO_NETWORK_TEXT, error?.message)
        assertTrue("офлайн ни один провайдер не должен получить запрос", calls.isEmpty())
    }

    @Test
    fun `провайдер без ключа не требует сети — до неё не доходит`() = runTest {
        val error = runCatching {
            chain(listOf(unconfigured()), network = NetworkAvailability { false }).run(obj, "пойми")
        }.exceptionOrNull()

        assertTrue(error?.message?.contains("задайте свой ключ") == true)
    }

    /**
     * Режим YOLO (#795): человек попросил лучшее, и сильная модель идёт первой даже там,
     * где обычный порядок бережёт очередь — на простом тексте.
     */
    @Test
    fun `в режиме YOLO сильная модель идёт первой и на тексте`() = runTest {
        val client = chain(listOf(ok("weak"), strong("strong")), yolo = yoloOn())

        assertEquals("/out/strong", client.run(obj, "hi").uri.value)
    }

    @Test
    fun `без режима порядок цепочки на тексте прежний`() = runTest {
        val client = chain(listOf(ok("weak"), strong("strong")))

        assertEquals("/out/weak", client.run(obj, "hi").uri.value)
    }

    /** #1176: составной исполнитель (ключи человека) обходит своих внутри тем же списком. */
    @Test
    fun `виток отдаёт обход составному исполнителю внутрь`() = runTest {
        var inside: Set<String>? = null
        val composite = object : LlmClient {
            override suspend fun run(obj: PointObject, prompt: String) =
                ResultObject(ObjectKind.TEXT, "text/markdown", ScratchRef("/out/composite"))
            override suspend fun run(obj: PointObject, prompt: String, avoidServices: Set<String>): ResultObject {
                inside = avoidServices
                return run(obj, prompt)
            }
        }
        val named = object : LlmClient {
            override val serviceId = "groq"
            override suspend fun run(obj: PointObject, prompt: String) =
                ResultObject(ObjectKind.TEXT, "text/markdown", ScratchRef("/out/groq"))
        }

        chain(listOf(composite, named)).run(obj, "hi", setOf("gemini"))

        assertEquals(setOf("gemini"), inside)
    }

    @Test
    fun `отменённый обход не воскресает этажом ниже`() = runTest {
        var inside: Set<String>? = null
        val onlyOne = object : LlmClient {
            override val serviceId = "gemini"
            override suspend fun run(obj: PointObject, prompt: String) =
                ResultObject(ObjectKind.TEXT, "text/markdown", ScratchRef("/out/gemini"))
            override suspend fun run(obj: PointObject, prompt: String, avoidServices: Set<String>): ResultObject {
                inside = avoidServices
                return run(obj, prompt)
            }
        }

        // Кроме уже отвечавшего, никого нет — цепочка честно повторяет его же,
        // и внутрь обход не передаётся: там он снова отрезал бы единственного.
        chain(listOf(onlyOne)).run(obj, "hi", setOf("gemini"))

        assertEquals(emptySet<String>(), inside)
    }

    private fun spy(tag: String, calls: MutableList<String>) = object : LlmClient {
        override suspend fun run(obj: PointObject, prompt: String): ResultObject {
            calls += tag
            return ResultObject(ObjectKind.TEXT, "text/markdown", ScratchRef("/out/$tag"))
        }
    }
}

/** Память об исходах для тестов цепочки — настоящая, но без диска. */
internal class TestAiFacts : com.point.core.flow.AiFacts {
    val seen = mutableMapOf<String, com.point.core.flow.AiOutcome>()
    override fun all(): Map<String, com.point.core.flow.AiFact> =
        seen.mapValues { com.point.core.flow.AiFact(it.value, 0L) }
    override fun remember(providerId: String, outcome: com.point.core.flow.AiOutcome) {
        seen[providerId] = outcome
    }

    @Test
    fun `cancellation never sends the object to a fallback provider`() = runTest {
        var second = false
        val cancelled = object : LlmClient {
            override suspend fun run(obj: PointObject, prompt: String): ResultObject {
                throw kotlinx.coroutines.CancellationException("cancelled")
            }
        }
        val next = object : LlmClient {
            override suspend fun run(obj: PointObject, prompt: String): ResultObject {
                second = true
                return ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/out/next"))
            }
        }
        val result = runCatching { chain(listOf(cancelled, next)).run(obj, "hi") }
        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertFalse(second)
    }

    @Test
    fun `closing privacy during a failed provider stops subsequent requests`() = runTest {
        var level = PrivacyLevel.FREE_FIRST
        var second = false
        val settings = object : CloudPrivacySettings {
            override fun level() = level
            override suspend fun setLevel(level: PrivacyLevel) = Unit
        }
        val first = object : LlmClient {
            override suspend fun run(obj: PointObject, prompt: String): ResultObject {
                level = PrivacyLevel.DEVICE_ONLY
                error("upstream unavailable")
            }
        }
        val next = object : LlmClient {
            override suspend fun run(obj: PointObject, prompt: String): ResultObject {
                second = true
                return ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/out/next"))
            }
        }
        val client = FallbackLlmClient(listOf(first, next), facts, NetworkAvailability { true }, privacy = settings)
        val result = runCatching { client.run(obj, "hi") }
        assertEquals(chainClosedBy(PrivacyLevel.DEVICE_ONLY), result.exceptionOrNull()?.message)
        assertFalse(second)
    }
}
