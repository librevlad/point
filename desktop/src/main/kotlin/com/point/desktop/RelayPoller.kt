package com.point.desktop

import com.point.core.flow.KeptLetters
import com.point.core.flow.LinkedPc
import com.point.core.flow.Mailbox
import com.point.core.flow.PcSecrets
import com.point.core.flow.PointAccount
import com.point.core.flow.RelayCrypto
import com.point.core.flow.RelayRpc
import com.point.core.flow.decodePcFrame
import com.point.core.flow.encodePcFrame

import com.point.core.model.tr
class RelayPoller(
    private val serverUrl: String,

    private val account: () -> PointAccount?,

    private val peers: () -> List<LinkedPc>,
    private val secrets: PcSecrets,
    private val requests: RelayRequests,

    private val letters: KeptLetters,

    private val onUnknownSender: () -> Unit = {},

    /**
     * Кто-то из круга отозвался — и названо, кто именно (#1108): в круге бывает второй
     * компьютер, и его голос за телефон не выдаётся.
     */
    private val onContact: (String) -> Unit = {},
    private val log: (String) -> Unit = {},

    /**
     * Слово человеку о письме, которое так и не удалось принять (#1409). Консоль установленного
     * Point никуда не пишется, и строка в ней человеку не слышна.
     */
    private val onLost: (String) -> Unit = {},

    private val pollMillis: Long = 2_000,
) {
    @Volatile private var running = false

    /**
     * Чей сейчас ход (#1400). Вопрос к ящику висит до [WAIT_SECONDS] секунд, и прерыванием его
     * не снять: остановленный и тут же запущенный заново опрос иначе оставил бы два потока,
     * оба забирающих одну почту.
     */
    @Volatile private var generation = 0
    private var thread: Thread? = null

    fun start() {
        if (serverUrl.isBlank() || running) return
        running = true
        val mine = ++generation
        thread = Thread({ loop(mine) }, "point-mailbox").apply { isDaemon = true }.also { it.start() }
    }

    fun stop() {
        running = false
        generation++
        thread?.interrupt()
    }

    private fun loop(mine: Int) {
        var lastFailure: String? = null
        while (running && mine == generation) {
            val started = System.currentTimeMillis()
            val handled = runCatching { once() }
                .onFailure { e ->

                    val failure = "${e.javaClass.simpleName}: ${e.message}"
                    if (failure != lastFailure) log("почта не разобрана ($failure), повтор через ${pollMillis / 1000} с")
                    lastFailure = failure
                }
                .onSuccess {
                    if (lastFailure != null) log("почта снова разбирается")
                    lastFailure = null
                }
                .getOrDefault(false)

            // Сервер, который умеет ждать, сам держал вопрос: спрашивать снова можно сразу.
            // Ответил мгновенно — старый сервер или сбой сети — и тогда пауза прежняя.
            val pause = pollMillis - (System.currentTimeMillis() - started)
            if (!handled && pause > 0) runCatching { Thread.sleep(if (running) pause else 0) }
        }
    }

    internal fun once(): Boolean {
        val me = account() ?: return false
        val mailbox = Mailbox(serverUrl.trimEnd('/'), { me.deviceToken })

        // Сначала на диск, потом подтверждение. Пока письмо не сохранено, сервер его не
        // отпускает; сохранённое подтверждается сразу — второй раз его не привезут (#680).
        val answer = mailbox.take(me.deviceId, WAIT_SECONDS) { letter ->
            letters.keep(letter.id, letter.blob ?: ByteArray(0))
        }

        // Разбор — отдельный шаг. Он читает письмо с диска, поэтому падение на нём
        // (в живом прогоне 2026-08-09 — падение приложения целиком) стоит времени,
        // а не объекта: непонятое письмо дождётся следующего запуска.
        val sorted = sortOut(mailbox, answer.serverNowMs)
        return answer.blob != null || sorted
    }

    /**
     * [serverNowMs] — часы сервера в тот миг, когда ящик отвечал (#1321). Свои часы здесь не
     * спрашиваются вовсе: возраст письма считается той же меркой, какой поставлено время в
     * его имени. Часы ящика достаются и письмам, пролежавшим с прошлого запуска, — они лежат
     * на диске, а разбирают их тем же заходом.
     */
    private fun sortOut(mailbox: Mailbox, serverNowMs: Long?): Boolean {
        var any = false
        letters.exhausted().forEach { id ->
            giveUp(mailbox, id)
            any = true
        }
        letters.waiting().forEach { id ->
            val blob = letters.blob(id)
            if (blob == null) {
                letters.done(id)
                return@forEach
            }
            if (letters.tried(id) >= letters.tries) {
                log("письмо не удаётся разобрать — эта попытка последняя, сорвётся и она — будет сказано человеку")
            }
            handle(mailbox, blob, com.point.core.flow.letterAgeMs(id, serverNowMs))
            letters.done(id)
            any = true
        }
        return any
    }

    /**
     * [askedAgoMs] — сколько письмо пролежало, прежде чем до него дошли руки (#1321). По
     * этому сроку видно, ждёт ли ещё ответа тот, кто просил: выключенный компьютер забирает
     * просьбу часами позже, чем телефон перестал слушать.
     *
     * `null` — возраста не знаем: ящик не ответил вовсе (тогда разбираются письма, оставшиеся
     * на диске с прошлого запуска) либо ответил без своего времени. Нуль вместо незнания
     * означал бы «попросивший ещё слушает» — то самое дорогое заблуждение: исход ушёл бы
     * срочным кадром, а он на мёртвой сети не уходит, и после разбора письма от исхода не
     * осталось бы ничего. Незнание едет дальше незнанием, и исход ложится в очередь, которая
     * лежит на диске ПК и телефона дождётся.
     */
    private fun handle(mailbox: Mailbox, blob: ByteArray, askedAgoMs: Long?) {
        val opened = tryOpen(blob) ?: run {
            runCatching { onUnknownSender() }
            tryOpen(blob)
        }
        if (opened == null) {

            // Молчаливый пропуск прятал причину три часа (2026-08-09): круг может
            // быть пуст, ключ может не сходиться, формат может не читаться — говорим.
            val told = peers().joinToString("; ") { peer ->
                val key = secrets.sharedWith(peer)
                val why = if (key == null) {
                    "нет общего ключа"
                } else {
                    runCatching { decodePcFrame(RelayCrypto.open(key, blob)) }
                        .exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "?"
                }
                "${peer.name}: $why"
            }.ifEmpty { "круг пуст" }
            log("письмо (${blob.size} байт) не открылось — пропущено [$told]")
            return
        }
        val (peer, key, frame) = opened
        onContact(peer.deviceId)

        val kind = frame.meta[RelayRpc.KIND] ?: return
        val requestId = frame.meta[RelayRpc.ID].orEmpty()
        val reply = requests.answer(kind, frame.meta, frame.bytes, askedAgoMs) ?: return
        send(mailbox, peer, key, requestId, reply)
    }

    /**
     * Письмо, которое разбирали [KeptLetters.tries] раз и ни разу не довели до конца (#1409).
     *
     * Прежде оно оставалось лежать шифртекстом, а в консоль уходило «дальше оно просто
     * полежит»: ни телефон, ни человек у компьютера об этом не узнавали. Теперь обе стороны
     * слышат, что объект не принят и что делать — отправить ещё раз; телефону уходит отказ,
     * а не молчание. Сам разбор при этом не повторяется: он и валил приложение. Письмо
     * только открывается — узнать, кому и о чём отвечать, — и убирается.
     */
    private fun giveUp(mailbox: Mailbox, id: String) {
        runCatching {
            val opened = letters.blob(id)?.let { blob -> runCatching { tryOpen(blob) }.getOrNull() }
            val name = opened?.third?.meta?.get("name")?.takeIf { it.isNotBlank() }
            if (opened != null && opened.third.meta[RelayRpc.KIND] == RelayRpc.OBJECT) {
                val (peer, key, frame) = opened
                val refusal = RelayRequests.Reply(
                    body = com.point.core.flow.encodePcReceiveReply(com.point.core.flow.PcActionOutcome.Failed(GAVE_UP_PHONE))
                        .toByteArray(Charsets.UTF_8),
                )
                runCatching { send(mailbox, peer, key, frame.meta[RelayRpc.ID].orEmpty(), refusal) }
            }
            log("письмо $id не разобрано за ${letters.tries} попытки — письмо убрано")

            // Человеку — только об объекте: просьба о буфере или о списке умений своя
            // работа Point, и слово «объект не принят» о ней было бы неправдой. Не открылось
            // вовсе — что внутри, не знаем, и молчать об этом нельзя.
            val aboutObject = opened == null || opened.third.meta[RelayRpc.KIND] == RelayRpc.OBJECT
            if (aboutObject) runCatching { onLost(lostLetterWords(name, com.point.core.flow.letterPostedAtMs(id))) }
        }
        letters.done(id)
    }

    private fun tryOpen(blob: ByteArray): Triple<LinkedPc, ByteArray, com.point.core.flow.PcFrame>? =
        peers().firstNotNullOfOrNull { peer ->
            secrets.sharedWith(peer)?.let { key ->
                runCatching { decodePcFrame(RelayCrypto.open(key, blob)) }.getOrNull()
                    ?.let { Triple(peer, key, it) }
            }
        }

    private fun send(mailbox: Mailbox, peer: LinkedPc, key: ByteArray, requestId: String, reply: RelayRequests.Reply) {
        val sealed = RelayCrypto.seal(
            key,
            encodePcFrame(reply.meta + mapOf(RelayRpc.KIND to RelayRpc.REPLY, RelayRpc.ID to requestId), reply.body),
        )
        var result = mailbox.postResult(peer.deviceId, sealed)
        result.retryAfterSeconds?.let { seconds ->
            log("сервер Point занят — повтор ответа через $seconds с")
            Thread.sleep(seconds * 1000)
            result = mailbox.postResult(peer.deviceId, sealed)
        }
        if (result.code != 200) {
            val why = result.message ?: com.point.core.flow.pcUnreachableText(when (result.code) {
                503 -> com.point.core.flow.PcUnreachable.SERVER_BUSY
                507 -> com.point.core.flow.PcUnreachable.SERVER_FULL
                413 -> com.point.core.flow.PcUnreachable.TOO_BIG
                Mailbox.NETWORK -> com.point.core.flow.PcUnreachable.SERVER_SILENT
                else -> com.point.core.flow.PcUnreachable.SERVER_REFUSED
            })
            log("ответ телефону не доставлен: $why")
            runCatching { onLost(tr("Ответ телефону не доставлен: {0}", why)) }
        }
    }

    private companion object {
        /** Сколько сервер держит вопрос без письма: короче его предела и предела прокси. */
        const val WAIT_SECONDS = 20
    }
}

/** Телефону — что не вышло и что делать (#1409). */
internal val GAVE_UP_PHONE: String get() = tr("компьютер не смог принять объект — отправьте его ещё раз")

/**
 * Человеку у компьютера — о письме, которое так и не удалось принять (#1409): что за объект,
 * когда пришёл и что делать. Без имени и времени — всё равно словами, а не молчанием.
 */
internal fun lostLetterWords(
    name: String?,
    postedAtMs: Long?,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
): String {
    val what = name?.let { "«$it»" } ?: tr("Объект")
    val time = postedAtMs?.let {
        java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm").format(java.time.Instant.ofEpochMilli(it).atZone(zone))
    }
    val sent = time?.let { tr(" от {0}", it) }.orEmpty()
    return tr("{0} с телефона{1} не принят — отправьте его с телефона ещё раз", what, sent)
}
