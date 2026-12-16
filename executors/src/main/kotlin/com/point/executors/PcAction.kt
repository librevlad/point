package com.point.executors

import com.point.core.flow.Capability
import com.point.core.flow.CapabilityMeta
import com.point.core.flow.Latency
import com.point.core.flow.PC_DEVICE_REVOKED
import com.point.core.flow.PcLinks
import com.point.core.flow.PcSendOutcome
import com.point.core.flow.PcTransport
import com.point.core.flow.PcUnreachable
import com.point.core.flow.Realizer
import com.point.core.flow.RealizerKind
import com.point.core.flow.RealizerMeta
import com.point.core.flow.pcUnreachableText
import com.point.core.flow.reportStage
import com.point.core.model.ActionResult
import com.point.core.model.CapabilityId
import com.point.core.model.ObjectKind
import com.point.core.model.ObjectState
import com.point.core.model.isFileBacked
import com.point.core.model.PointObject
import com.point.core.model.tr
import javax.inject.Inject

class PcCapability @Inject constructor(
    private val links: PcLinks,
) : Capability {
    override val id = ID
    override val icon = "pc"

    // Телефон и компьютер разговаривают через сервер, а не по проводу: без интернета
    // «На компьютер» не работает, и человек должен видеть это до тапа (#569).
    //
    // Компьютеру это действие не рекламируется (#920): там объект уже на компьютере, и
    // строка звучала «На компьютер · на телефоне» с припиской, что телефон просьб не
    // выполняет. Зеркало той же беды, что чинилась у «На телефон» на телефоне.
    override val meta = CapabilityMeta(
        priority = 75,
        latency = Latency.FAST,
        network = true,
        localOnly = true,
    )
    override fun label(state: ObjectState) = tr("На компьютер")

    override fun accepts(state: ObjectState) =
        state.kind != ObjectKind.COLLECTION && links.current() != null

    override fun produces(state: ObjectState) = state
    override fun missing(state: ObjectState) =
        if (links.current() == null && state.kind != ObjectKind.COLLECTION) tr("войдите в аккаунт на компьютере") else null

    companion object { val ID = CapabilityId("pc") }
}

internal val PC_SEND_STAGE: String get() = tr("Отправляю на компьютер")

// Решение владельца (#646): «Отправлено на компьютер — появится в окне Point
// и в папке Point» — одна строка, боль «куда исчез» закрыта.
internal val PC_SENT_WHERE: String get() = tr("Отправлено на компьютер — появится в окне Point и в папке Point")

/**
 * Имя, под которым объект появится на той стороне. Безымянный объект уезжал как
 * «point-6e9a92c3» — внутренний идентификатор наружу (аудит 2026-08-09, P2):
 * текст называется своей первой строкой, остальное — словами вида.
 */
internal fun humanSendName(input: PointObject): String {

    // «Смысл → файл → дата» (#665) — порядок ЗАПАСНЫХ имён (#1107, уточнение владельца
    // 19.08.2026): сводка называет только безымянное и машинное. Человеческое имя
    // (card2.jpg) не вытесняется нигде — ни на экране, ни в имени файла на диске; IMG_1234
    // сводка называет по-прежнему, «Візитка…» лучше машинного номера.
    val name = input.metadata["name"]?.takeIf { it.isNotBlank() }
    if (name != null && !com.point.core.flow.looksMachineName(name)) return name
    input.metadata[com.point.core.flow.META_SEMANTIC_SUMMARY]
        ?.takeIf { it.isNotBlank() }?.let { return it.take(60) }
    name?.let { return it }
    if (input.state.kind == com.point.core.model.ObjectKind.TEXT) {
        val firstLine = runCatching {
            java.io.File(input.uri.value).useLines { lines -> lines.firstOrNull { it.isNotBlank() } }
        }.getOrNull()?.trim()?.take(40)
        if (!firstLine.isNullOrBlank()) return firstLine
    }
    return when (input.state.kind) {
        com.point.core.model.ObjectKind.IMAGE -> tr("Снимок")
        com.point.core.model.ObjectKind.URL -> tr("Ссылка")
        com.point.core.model.ObjectKind.TEXT -> tr("Текст")

        // Голосовое приезжало на компьютер «Объектом», хотя вид известен (#867).
        com.point.core.model.ObjectKind.AUDIO -> tr("Запись")
        com.point.core.model.ObjectKind.PDF -> "PDF"
        else -> tr("Объект")
    }
}

/**
 * Знание в дорогу едет значением, а не ссылкой на файл этого телефона (#811).
 *
 * `ocr.text.ref` — путь в scratch того устройства, где читали: на компьютере он ведёт в
 * никуда, и снимок приезжал «непрочитанным» — там первым делом предлагали распознать его
 * заново. Забирать текст с собой дешевле, чем читать второй раз.
 */
internal suspend fun travellingMeta(
    obj: PointObject,
    store: com.point.core.flow.ObjectStore,
): Map<String, String> {

    // Тождество едет с объектом (#811, ADR-0001 §20): вернувшись, он должен стать собой,
    // а не второй копией рядом. Своё имя объект называет один раз — на первом переезде.
    val identified = obj.metadata + (
        com.point.core.flow.META_ORIGIN_ID to
            (obj.metadata[com.point.core.flow.META_ORIGIN_ID] ?: obj.id)
        )
    val ref = com.point.core.flow.textRefForTravel(identified) ?: return identified
    val text = runCatching {
        store.readText(
            obj.copy(uri = com.point.core.model.ScratchRef(ref)),

            // Знак сверх предела — по нему видно, что едет обрезок (#1014).
            limit = com.point.core.flow.READ_TEXT_TRAVEL_READ,
        )
    }.getOrNull()

    // Ссылка на чужой scratch на той стороне бессмысленна и только притворяется знанием.
    return com.point.core.flow.knowledgePackedForTravel(identified, text)
}

class PcRealizer @Inject constructor(
    private val links: PcLinks,
    private val transport: PcTransport,
    private val store: com.point.core.flow.ObjectStore,
) : Realizer {
    override val capabilityId = PcCapability.ID

    /**
     * «На компьютер» исполняет компьютер — не сам телефон (#1088).
     *
     * Исполнитель, который увозит объект на второе устройство человека, звался здешним, и по
     * общему правилу близости стоял бы рядом с собственной работой телефона: их развело бы
     * имя класса. Наружу, за круг устройств, он объект не отдаёт — это отдельный признак, и
     * он остаётся прежним.
     */
    override val meta = RealizerMeta(kind = RealizerKind.REMOTE)

    override suspend fun perform(input: PointObject, amendment: String?): ActionResult {
        val pc = links.current()
            ?: return ActionResult.Failure(pcUnreachableText(PcUnreachable.NOT_IN_CIRCLE), recoverable = true)
        val name = humanSendName(input)

        reportStage(PC_SEND_STAGE)
        return when (val outcome = transport.send(pc, input, name, travellingMeta(input, store))) {

            // «Назвать место словами» (#646): человек знает, где искать файл (PC3).
            is PcSendOutcome.Sent -> ActionResult.Done(PC_SENT_WHERE)

            // Письмо доставлено, получатель ещё не пришёл — это исход, а не отказ (#672).
            is PcSendOutcome.Parked -> ActionResult.Done(com.point.core.flow.PC_PARKED_TEXT)
            is PcSendOutcome.Rejected -> ActionResult.Failure(PC_DEVICE_REVOKED, recoverable = true)

            is PcSendOutcome.Unreachable ->
                ActionResult.Failure(com.point.core.flow.pcRefusalText(outcome.why, outcome.serverMessage), recoverable = true)
        }
    }
}
