package com.point.core.flow

import com.point.core.model.CapabilityId
import com.point.core.model.ObjectKind
import com.point.core.model.ObjectState
import com.point.core.model.PointObject
import com.point.core.model.ResultObject
import com.point.core.model.ScratchRef
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * AI без своего ключа: пробные действия через сервер Point (#477, владелец 27.11.2026:
 * «Да, так и делаем»). Проверяется то, что обещано человеку: проба есть только в аккаунте и
 * пока действия не кончились, идёт к серверу Point, честно кончается и в вопросе о согласии
 * называет обещание, а не выбранный Point сервис.
 */
class PointAiTrialTest {

    private val account = PointAccount("phone", "пропуск-телефона", "человек@example.com", "Пиксель", DeviceKind.PHONE)

    private val textObj = PointObject("id", "text/plain", ScratchRef("/x"), ObjectState(ObjectKind.TEXT))

    private val answer = "ответ модели"

    private val okBody = """{"choices":[{"message":{"content":"$answer"}}]}"""

    private class Call(val url: String, val headers: Map<String, String>, val body: String)

    private fun http(code: Int, body: String, calls: MutableList<Call> = mutableListOf()) = object : HttpJson {
        override suspend fun post(url: String, headers: Map<String, String>, body2: String): HttpResult {
            calls += Call(url, headers, body2)
            return HttpResult(code, body)
        }
    }

    private val store = object : ObjectStore {
        override suspend fun ingest(sourceUri: String, mime: String) = error("unused")
        override suspend fun ingestMultiple(sources: List<String>) = error("unused")
        override suspend fun put(result: ResultObject, from: PointObject?, by: CapabilityId?) = error("unused")
        override suspend fun children(collection: PointObject, limit: Int) = error("unused")
        override suspend fun readText(obj: PointObject, limit: Int) = error("unused")
        override suspend fun newScratchFile(extension: String) =
            ScratchRef(File.createTempFile("point-", ".$extension").apply { deleteOnExit() }.absolutePath)
        override suspend fun clear() = Unit
    }

    private fun quota(left: Int, available: Boolean = true) =
        MemoryPointAiQuota().apply { remember(PointAiTrial(available = available, left = left, trial = 30)) }

    private fun client(
        http: HttpJson,
        quota: PointAiQuota,
        signedIn: PointAccount? = account,
    ) = PointAiLlmClient({ signedIn }, "https://point.test", http, store, quota)

    @Test
    fun `проба идёт к серверу Point с пропуском устройства`() = runTest {
        val calls = mutableListOf<Call>()

        val result = client(http(200, okBody, calls), quota(30)).run(textObj, "переведи")

        assertEquals("https://point.test/ai/v1/chat/completions", calls.single().url)
        assertEquals("Bearer " + account.deviceToken, calls.single().headers["Authorization"])
        assertEquals("point-trial", JSONObject(calls.single().body).getString("model"))
        assertEquals(answer, File(result.uri.value).readText())
    }

    @Test
    fun `пробы нет без аккаунта, без ключей у сервера и когда действия кончились`() {
        val http = http(200, okBody)

        assertTrue(client(http, quota(5)).configured)
        assertFalse("без входа", client(http, quota(5), signedIn = null).configured)
        assertFalse("у сервера нет ключей", client(http, quota(5, available = false)).configured)
        assertFalse("кончилась", client(http, quota(0)).configured)
        assertFalse("ещё не спрашивали", client(http, MemoryPointAiQuota()).configured)
    }

    @Test
    fun `каждый ответ уменьшает остаток`() = runTest {
        val q = quota(2)

        client(http(200, okBody), q).run(textObj, "переведи")

        assertEquals(1, q.current()?.left)
    }

    @Test
    fun `кончилась — человеку сказано, что делать, и проба больше не предлагается`() = runTest {
        val q = quota(3)
        val body = """{"error":{"type":"trial_over","message":"Пробные AI-действия кончились — задайте свой ключ."}}"""
        val trial = client(http(402, body), q)

        val thrown = runCatching { trial.run(textObj, "переведи") }.exceptionOrNull()

        assertEquals(POINT_AI_TRIAL_OVER, thrown?.message)
        assertEquals(0, q.current()?.left)
        assertFalse(trial.configured)
    }

    @Test
    fun `daily cap preserves personal balance and fresh quota restores access`() = runTest {
        val q = quota(7)
        val trial = client(http(429, """{"error":{"type":"day_over","message":"fixture"}}"""), q)
        val error = runCatching { trial.run(textObj, "test") }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("AI"))
        assertEquals(7, q.current()?.left)
        assertEquals(false, q.current()?.dayAvailable)
        assertFalse(trial.configured)
        q.remember(q.current()!!.copy(dayAvailable = true))
        assertTrue(trial.configured)
    }

    @Test
    fun `unrelated 429 does not claim daily cap`() = runTest {
        val q = quota(7)
        val trial = client(http(429, """{"error":{"type":"rate_limit","message":"fixture"}}"""), q)
        runCatching { trial.run(textObj, "test") }
        assertEquals(7, q.current()?.left)
        assertTrue(trial.configured)
    }

    @Test
    fun `обещание пробы — не учится на присланном, и режим приватности его слушается`() {
        val privacy = promiseOfService(POINT_AI_SERVICE_ID)

        assertEquals(ReaderPromise.NO_TRAINING, privacy.promise)
        assertTrue(allowedAt(PrivacyLevel.NO_TRAINING, privacy))
        assertFalse("всё на устройстве — проба не идёт", allowedAt(PrivacyLevel.DEVICE_ONLY, privacy))
    }

    @Test
    fun `вопрос о согласии называет путь через Point и обещание, а не сервис`() {
        val text = cloudDestination(CapabilityId("ai"), aiService = POINT_AI_SERVICE_ID)

        assertTrue(text, text.contains("Point"))
        assertTrue(text, text.contains("другие допустимые сервисы"))
        assertTrue(text, text.contains("запомнится"))
        assertTrue(text, text.length <= 120)
        listOf("Groq", "Cloudflare").forEach { assertFalse("назван сервис, выбранный Point: $it", text.contains(it)) }
    }

    /**
     * Охота 27.11.2026: проба брала PDF и голосовое, которые голос OpenAI не передаёт. Модель
     * получала одну инструкцию, отвечала догадкой, а человек терял пробное действие — и до
     * исполнителя, который PDF читает, дело не доходило. Владелец: «Так, лагодь».
     */
    @Test
    fun `проба не берётся за то, чего не может передать`() {
        val trial = client(http(200, okBody), quota(30))
        val pdf = PointObject("pdf", "application/pdf", ScratchRef("/x.pdf"), ObjectState(ObjectKind.PDF))
        val voice = PointObject("voice", "audio/ogg", ScratchRef("/x.ogg"), ObjectState(ObjectKind.AUDIO))

        assertFalse("PDF: модель получила бы только инструкцию", trial.canHandle(pdf))
        assertFalse("голосовое: модель получила бы только инструкцию", trial.canHandle(voice))
        assertTrue("текст проба передаёт", trial.canHandle(textObj))
    }

    @Test
    fun `проба не тратится впустую на PDF — цепочка отдаёт его тому, кто читает`() = runTest {
        val trialCalls = mutableListOf<Call>()
        val trial = client(http(200, okBody, trialCalls), quota(30))
        val reader = object : LlmClient {
            override val configured = true
            override val serviceId = "reads-pdf"
            override fun canHandle(obj: PointObject) = true
            override suspend fun run(obj: PointObject, prompt: String) = error("ответил читающий PDF")
        }
        val noFacts = object : AiFacts {
            override fun all() = emptyMap<String, AiFact>()
            override fun remember(providerId: String, outcome: AiOutcome) = Unit
        }
        val chain = FallbackLlmClient(listOf(trial, reader), facts = noFacts, network = { true })
        val pdf = PointObject("pdf", "application/pdf", ScratchRef("/x.pdf"), ObjectState(ObjectKind.PDF))

        runCatching { chain.run(pdf, "изложи") }

        assertTrue("PDF ушёл в пробу: ${trialCalls.map { it.url }}", trialCalls.isEmpty())
    }
    @Test
    fun `late quota reply cannot undo day over refusal`() = runTest {
        val q = quota(7)
        val old = q.current()!!
        val stamp = q.beginRefresh()
        val trial = client(http(429, """{"error":{"type":"day_over","message":"fixture"}}"""), q)
        runCatching { trial.run(textObj, "test") }
        q.finishRefresh(stamp, old)
        assertEquals(false, q.current()?.dayAvailable)
        assertEquals(7, q.current()?.left)
        q.finishRefresh(q.beginRefresh(), old)
        assertTrue(trial.configured)
    }

    @Test
    fun `out of order refresh cannot overwrite newer quota`() {
        val q = quota(7)
        val old = q.current()!!
        val first = q.beginRefresh()
        val second = q.beginRefresh()
        q.finishRefresh(second, old.copy(left = 6, dayAvailable = false))
        q.finishRefresh(first, old)
        assertEquals(6, q.current()?.left)
        assertEquals(false, q.current()?.dayAvailable)
    }
}
