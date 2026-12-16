package com.point.core.flow

import com.point.core.model.tr

fun interface DropLink {

    suspend fun give(path: String, fileName: String, mime: String): DropOutcome
}

/**
 * Чем кончилась попытка выдать ссылку (#1284).
 *
 * Прежде здесь был `String?`, и пять разных причин — нет сети, нет аккаунта, файла нет на
 * диске, файл больше предела, сервер ответил отказом — приходили одним и тем же `null`.
 * Настоящая причина терялась на границе, и человек читал перечисление догадок: «нет связи с
 * сервером или файл слишком большой» — при живом интернете, живом аккаунте и файле в 880 раз
 * меньше предела.
 *
 * Отказ рождается там, где известна правда: тот же приём, что в #1311 у сетевого отказа.
 */
sealed interface DropOutcome {

    /** Ссылка выдана. */
    data class Given(val link: String) : DropOutcome

    /**
     * Ссылки не будет, и вот почему — ровно одна названная причина, а не список.
     *
     * Слова человеку, а не код: их читает он, и он же по ним решает, что делать дальше.
     */
    data class Refused(val why: String) : DropOutcome
}

/** Сколько весит файл — словами человека, для отказа и для обещания. */
fun megabytes(bytes: Long): String = tr("{0} МБ", (bytes + 1024 * 1024 - 1) / (1024 * 1024))

/**
 * Файл тяжелее предела — предел назван числом (#1284).
 *
 * Число называется и до отправки: человек видит его в обещании действия, а не узнаёт после
 * того, как пятьдесят пять мегабайт уже уехали на сервер.
 */
fun tooHeavyForLink(bytes: Long): String =
    tr("Файл {0} — ссылкой отдаётся до {1}", megabytes(bytes), megabytes(MAX_DROP_BYTES))

/** Сервер Point не принял файл и сказал, почему. */
fun serverRefusedDrop(reason: String, code: Int? = null): String =
    when (code) {
        503 -> pcUnreachableText(PcUnreachable.SERVER_BUSY)
        507 -> pcUnreachableText(PcUnreachable.SERVER_FULL)
        413 -> tr("Файл превышает допустимый размер — выберите файл меньшего размера.")
        else -> relayRefusalMessage(reason)
    }?.let { tr("Сервер Point не принял файл: {0}", it) }
        ?: tr("Сервер Point не принял файл")

/** A bounded structured message, never protocol JSON or an HTML error page. */
fun relayRefusalMessage(body:String):String? {
    val raw=body.trim()
    if(raw.isBlank()||raw.length>16_384)return null
    if(raw.startsWith("{")){
        return runCatching {
            val json=org.json.JSONObject(raw)
            (json.opt("message") as? String ?: json.optJSONObject("detail")?.opt("message") as? String)
                ?.trim()?.takeIf{it.isNotBlank()&&it.length<=1000}
        }.getOrNull()
    }
    return raw.takeIf{it.length<=1000&&!it.startsWith("<")}
}

/** Only the relay's explicit pre-acceptance busy response permits a POST retry. */
fun relayBusyRetrySeconds(code: Int, body: String, retryAfter: String?): Long? {
    if (code != 503 || body.length > 16_384) return null
    val error = runCatching {
        val json = org.json.JSONObject(body)
        (json.optJSONObject("detail") ?: json).optString("error")
    }.getOrNull()
    return if (error == "busy") retryAfter?.trim()?.toLongOrNull()?.takeIf { it in 0..60 } else null
}

/** Файла, за которым пришли, на устройстве больше нет. */
val NO_FILE_FOR_LINK: String get() = tr("Файла больше нет на этом устройстве")
