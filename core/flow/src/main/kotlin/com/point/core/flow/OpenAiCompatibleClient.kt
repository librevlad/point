package com.point.core.flow

import com.point.core.model.ObjectKind
import com.point.core.model.PointObject
import com.point.core.model.ResultObject
import com.point.core.model.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class OpenAiProvider(
    val label: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,

    val vision: Boolean = false,

    val strongVision: Boolean = false,

    /** Сервис, за которым запоминается исход обращения (#699). */
    val id: String = label,
)

fun List<OpenAiProvider>.configured(): List<OpenAiProvider> = filter { it.apiKey.isNotBlank() }

fun openAiModels(label: String, baseUrl: String, apiKey: String, models: String): List<OpenAiProvider> =
    models.split(',').map(String::trim).filter(String::isNotBlank)
        .map {
            OpenAiProvider(
                label, baseUrl, apiKey, it,
                vision = isVisionModel(it),
                strongVision = isMeasuredStrongVision(it),
            )
        }

fun isVisionModel(model: String): Boolean {
    val m = model.lowercase()
    return VISION_MODEL_HINTS.any { it in m }
}

private val VISION_MODEL_HINTS = listOf(
    "gemma-3", "gemma-4", "gemma3", "gemma4", "pixtral", "llava", "-vl", "vl-",
    "gpt-4o", "gpt-4.1", "vision", "llama-3.2", "llama-4", "internvl", "minicpm-v",
    "qwen2-vl", "qwen2.5-vl", "molmo", "phi-3.5-vision", "phi-4-multimodal",

    "mistral-small", "mistral-medium", "ministral",

    "qwen3.6",

    // Живой запрос 26.11.2026: накладную на картинке дословно прочитали qwen3.8-27b у Groq и
    // flash-lite у Gemini. Без этой приметы Gemini, который «хорошо понимает фотографии», для
    // Point был слепым и не предлагался, когда ключ нужен ради снимка.
    "qwen3.8", "gemini",
)

fun isMeasuredStrongVision(model: String): Boolean {
    val m = model.lowercase()
    return STRONG_VISION_MEASURED.any { it in m }
}

private val STRONG_VISION_MEASURED = listOf(
    "gemma-4", "gemma4", "qwen3.6", "qwen2.5-vl", "qwen2-vl",

    // Замер 10.08.2026 на почтовой наклейке владельца: прочитана целиком —
    // имя получателя, телефон, срок, отделение и полный номер накладной.
    "mistral-small-3.1",

    // Замер 10.08.2026 на той же наклейке: обе Qwen3-VL отдали полный номер
    // накладной и держали строгий формат ответа.
    "qwen3-vl",
)

class OpenAiCompatibleClient(
    private val http: HttpJson,
    private val store: ObjectStore,
    private val provider: OpenAiProvider,

    private val frames: FrameForModel = FrameForModel.NONE,
) : LlmClient {

    private val baseUrl: String = provider.baseUrl.ifBlank { DEFAULT_BASE_URL }.trimEnd('/')

    override val strongVision: Boolean = provider.strongVision

    override val serviceId: String = provider.id

    /**
     * Кадр готовить нечем — значит, снимок этому клиенту не по силам, как бы хорошо ни
     * видела сама модель (#1239): запрос без картинки тратит попытку впустую.
     */
    private val blind: Boolean = frames === FrameForModel.NONE

    override fun canHandle(obj: PointObject): Boolean = when {
        isImage(obj) -> provider.vision && !blind
        obj.mime == "application/pdf" -> false

        isAudio(obj) -> false
        else -> true
    }

    override suspend fun run(obj: PointObject, prompt: String): ResultObject =
        withContext(Dispatchers.IO) {
            require(provider.apiKey.isNotBlank()) { tr("{0}: ключ не задан", provider.label) }
            val res = http.post(
                "$baseUrl/chat/completions",
                mapOf("Authorization" to "Bearer ${provider.apiKey}"),
                requestBody(obj, promptFor(obj, prompt)),
            )
            if (res.code !in 200..299) {
                throw com.point.core.flow.AiServiceRefusal(provider.id, res.code, refusal(res.code, res.body), errorType = errorType(res.body))
            }
            val answer = answerOnly(parseAnswer(res.body))

            // Слово о невидимой картинке ищется в самом ответе, а не в рассуждении перед ним
            // (#1320): думающая модель писала «NO_IMAGE» после хода мысли, и признание не
            // узнавалось — Point брал её сочинение за чтение снимка.
            if (isImage(obj) && answer.startsWith(NO_IMAGE_MARKER)) {
                error(tr("{0}: модель не увидела изображение", provider.label))
            }
            val ref = store.newScratchFile("md")

            File(ref.value).writeText(answer)
            ResultObject(
                type = ObjectKind.TEXT,
                mime = "text/markdown",
                uri = ref,
                metadata = mapOf("source" to provider.label, "model" to provider.model),
            )
        }

    private fun requestBody(obj: PointObject, prompt: String): String {
        val message = JSONObject().put("role", "user")
        val image = maybeImage(obj)
        if (image != null) {
            message.put(
                "content",
                JSONArray()
                    .put(JSONObject().put("type", "text").put("text", prompt))
                    .put(image),
            )
        } else {
            message.put("content", prompt)
        }
        return JSONObject()
            .put("model", provider.model)
            .put("messages", JSONArray().put(message))
            .toString()
    }

    private fun maybeImage(obj: PointObject): JSONObject? {
        if (!obj.mime.startsWith("image/")) return null
        val attachment = frames.of(obj.uri.value, obj.mime) ?: return null
        return JSONObject()
            .put("type", "image_url")
            .put("image_url", JSONObject().put("url", "data:${attachment.mime};base64,${attachment.base64}"))
    }

    private fun parseAnswer(json: String): String {
        val choices = JSONObject(json).optJSONArray("choices")
            ?: error(tr("{0}: ответ без choices", provider.label))
        if (choices.length() == 0) error(tr("{0}: пустой ответ", provider.label))
        val content = choices.getJSONObject(0).getJSONObject("message").optString("content")
        return content.ifBlank { error(tr("{0}: пустой текст", provider.label)) }
    }

    private fun refusal(code: Int, body: String = ""): String = when (code) {
        401, 403 -> tr("{0}: {1} — {2} в настройках", provider.label, com.point.core.flow.KEY_NOT_ACCEPTED, AI_KEY_HINT)
        402 -> tr("{0}: сервис просит оплату — у этого ключа нет бесплатного доступа", provider.label)

        404 -> tr("{0}: сервис не знает модели {1}", provider.label, provider.model)
        429 -> if (provider.id == POINT_AI_SERVICE_ID && errorType(body) == "day_over")
            tr("Пробные AI-действия на сегодня разобраны. Попробуйте завтра.")
        else if (provider.id == POINT_AI_SERVICE_ID)
            tr("Пробные AI-действия сейчас недоступны.")
        else tr("{0}: {1} — попробуйте завтра", provider.label, FREE_LIMIT_SPENT)
        in 500..599 -> tr("{0}: сервис сейчас не отвечает", provider.label)

        // Безликое «сервис отказал» уже стоило раскопок (живой прогон владельца 01.09.2026):
        // сервис называет причину сам — его слова и выходят человеку.
        else -> "${provider.label}: ${serviceWords(body) ?: "сервис отказал"}"
    }

    private fun errorType(body: String): String? = runCatching {
        JSONObject(body).getJSONObject("error").optString("type").takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Причина словами сервиса: OpenAI-совместимые кладут её в error.message. */
    private fun serviceWords(body: String): String? = runCatching {
        JSONObject(body).getJSONObject("error").getString("message")
            .takeIf { it.isNotBlank() }?.take(160)
    }.getOrNull()

    private fun isImage(obj: PointObject): Boolean = obj.mime.startsWith("image/")

    private fun promptFor(obj: PointObject, prompt: String): String =
        if (isImage(obj)) "$prompt\n\n$NO_IMAGE_DIRECTIVE" else prompt

    private companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val NO_IMAGE_MARKER = "NO_IMAGE"
        const val NO_IMAGE_DIRECTIVE =
            "Если изображение не приложено к запросу или ты его не видишь, ответь ровно одним словом без пояснений: NO_IMAGE"
    }
}
