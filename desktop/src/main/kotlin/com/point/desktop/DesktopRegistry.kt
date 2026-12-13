package com.point.desktop

import com.point.core.flow.Capability
import com.point.core.flow.CapabilityRegistry
import com.point.core.flow.Realizer
import com.point.core.flow.Resolver
import com.point.core.flow.unusableReason
import com.point.core.model.Bubble
import com.point.core.model.CapabilityId
import com.point.core.model.LatentBubble
import com.point.core.model.ObjectState

import com.point.core.model.tr
class DesktopRegistry(
    private val capabilities: Set<Capability>,

    /** Дверь показывается, только если за ней есть исполнитель под этот объект (аудит, блок 1.6). */
    private val runnable: (CapabilityId, ObjectState) -> Boolean = { _, _ -> true },
) : CapabilityRegistry {

    override fun bubblesFor(state: ObjectState): List<Bubble> =
        bubblesFor(com.point.core.flow.GraphState(placeholder(state)))

    /**
     * Тот же порядок, что и на телефоне, — и буквально тот же код (#840): правило живёт в
     * `:core:flow`, который виден обоим. Прежде клаузула была повторена здесь с оговоркой
     * «desktop не видит :executors»; копия правила нормы конституции — приглашение к
     * расхождению.
     */
    override fun bubblesFor(graph: com.point.core.flow.GraphState): List<Bubble> {
        val state = graph.state
        val intent = graph.intent
        val applicable = capabilities

            .filterNot { it.meta.investigation }
            // Граф, а не голое состояние: действию над показанным местом нужен Focus (#1379).
            .filter { it.accepts(graph) }
            .filter { runnable(it.id, state) }

        // Негодному объекту читать себя не предлагается — то же правило, что на телефоне
        // (#994): компьютер сам помечает при приёме пустой файл и PDF, который не открывается
        // как PDF (`Inbox.kt`).
        val unfit = graph.unusableReason()
        return com.point.core.flow.offeredWhenUnfit(state, graph.facts, applicable)
            // Отвеченный вопрос уступает следующему шагу — то же правило, что на телефоне
            // (#1411): расшифрованная запись не зовёт «Расшифровать» первым.
            .sortedWith(
                compareBy<Capability> { if (com.point.core.flow.alreadyAnswered(it, graph)) 1 else 0 }
                    .then(com.point.core.flow.byIntentThenPriority(state, intent)),
            )
            .map {
                Bubble(
                    it.icon,

                    // Имя видит знание (#1010): отработавший виток зовётся дальше.
                    it.label(graph),
                    it.id,
                    it.produces(state) ?: state,

                    // Намерение — то же правило, что на телефоне (#879): без него все
                    // действия попадали в одну группу.
                    intent = com.point.core.flow.primaryIntentOf(it, state),
                    yields = it.yields(state),

                    // Оставшаяся дверь называет причину негодности до нажатия — то же поле,
                    // что заполняет телефон (#684/#582). Экран компьютера его читал, а реестр
                    // не заполнял никогда: «В Word» у обломка PDF молчало, пока не отказывало
                    // по нажатию словами про скан.
                    unusableReason = unfit,

                    // Какое найденное значение действие продолжает — то же правило, что на
                    // телефоне: действие встаёт к значению, а не в группу вида функции.
                    because = com.point.core.flow.becauseOf(it, graph),
                )
            }
    }

    private fun placeholder(state: ObjectState) = com.point.core.model.PointObject(
        id = "desktop-probe",
        mime = "application/octet-stream",
        uri = com.point.core.model.ValueRef(""),
        state = state,
    )

    override fun all(): Collection<Capability> = capabilities

    override fun latentBubblesFor(state: ObjectState): List<LatentBubble> =
        latentBubblesFor(com.point.core.flow.GraphState(placeholder(state)))

    override fun latentBubblesFor(graph: com.point.core.flow.GraphState): List<LatentBubble> {
        val state = graph.state
        val find = capabilities.firstOrNull { it.id == com.point.core.flow.FindCapability.ID } ?: return emptyList()
        if (graph.unusableReason() != null || find.accepts(graph)) return emptyList()
        val missing = find.missing(state) ?: return emptyList()
        val prerequisite = if (state.has(com.point.core.model.Feature.IS_IMAGE_PDF))
            com.point.core.flow.ReadDocumentCapability.ID else com.point.core.flow.capabilities.PdfCapability.ID
        if (bubblesFor(graph).none { it.capabilityId == prerequisite }) return emptyList()
        return listOf(LatentBubble(find.icon, find.label(state), missing))
    }

    override fun byId(id: CapabilityId): Capability = capabilities.first { it.id == id }
}

/** Исполнителя нет — это честный отказ с причиной, а не молчаливый «первый попавшийся». */
class NoWayHere(val why: String) : IllegalStateException(why)

class DesktopResolver(
    realizers: Set<Realizer>,
    private val policy: com.point.core.flow.ExecutionPolicy = com.point.core.flow.DefaultExecutionPolicy(),

    /** Сетевая ли способность — знание живёт у неё, а не у исполнителя (#855). */
    private val capabilityIsNetwork: (CapabilityId) -> Boolean = { false },
) : Resolver {
    private val byCapability = realizers.groupBy { it.capabilityId }

    override fun realizerFor(capabilityId: CapabilityId): Realizer =
        realizerFor(capabilityId, ObjectState(com.point.core.model.ObjectKind.UNKNOWN))

    // Тот же вопрос и то же правило, что на телефоне (#1088): наружу уходит объявивший это
    // исполнитель, а не всякий, кто не здешний.
    override fun leavesDevice(capabilityId: CapabilityId): Boolean =
        byCapability[capabilityId]?.any { it.meta.leavesCircle } ?: false

    fun canRun(capabilityId: CapabilityId, state: ObjectState): Boolean =
        byCapability[capabilityId].orEmpty().any { it.isAvailable() && it.accepts(state) }

    override fun realizerFor(capabilityId: CapabilityId, state: ObjectState): Realizer {
        val all = byCapability[capabilityId].orEmpty()

        // Негодный объект не уезжает наружу — то же правило, что и на телефоне (#855).
        // Компьютер сам помечает пустой файл при приёме, а наружу его до сих пор отпускал.
        val candidates = com.point.core.flow.staysHomeWhenUnfit(state, all) { realizer ->
            com.point.core.flow.sendsOutward(realizer, capabilityIsNetwork)
        }
        if (all.isNotEmpty() && candidates.isEmpty()) {
            throw NoWayHere(com.point.core.flow.UNFIT_DEFAULT_REASON)
        }

        // Аудит, блок 1.6: fallback на «первого попавшегося» превращал двери в обманки
        // («В PDF» на картинке всегда падало). Нет исполнителя — честная причина.
        val chosen = policy.choose(state, candidates)
        return when {
            chosen.isEmpty() -> throw NoWayHere(
                candidates.firstNotNullOfOrNull { it.unavailableReason() }
                    ?: tr("На компьютере это действие для такого объекта не выполняется"),
            )

            chosen.size == 1 -> chosen.first()

            // Очередь исполнителей — то же правило, что на телефоне, и тот же код (#1377):
            // предел одного сервиса не кончает работу, пока за ним есть кому посмотреть.
            // Прежде компьютер брал первого и на его отказе останавливался — потому дневной
            // предел ocr.space выходил человеку как «попробуйте завтра», хотя рядом жила
            // связка сервисов («дневная квота вранье, у нас куча сервисов»).
            else -> com.point.core.flow.FallbackRealizer(capabilityId, chosen)
        }
    }
}
