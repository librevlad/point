package com.point.desktop

import com.point.core.model.ObjectKind
import com.point.core.model.ObjectState
import org.junit.Assert.assertEquals
import org.junit.Test

class DesktopRegistryTest {

    private val registry = DesktopRegistry(
        setOf(PcOpenCapability(), PcRevealCapability(), PcCopyCapability(), PcSaveAsCapability()),
    )

    @Test
    fun `an image gets open, copy, reveal and save — in priority order`() {

        assertEquals(
            listOf("Открыть", "Копировать картинку", "Показать в папке", "Сохранить в…"),
            registry.bubblesFor(ObjectState(ObjectKind.IMAGE)).map { it.title },
        )
    }

    @Test
    fun `text additionally gets copy, ranked between open and reveal`() {
        assertEquals(
            listOf("Открыть", "Копировать", "Показать в папке", "Сохранить в…"),
            registry.bubblesFor(ObjectState(ObjectKind.TEXT)).map { it.title },
        )
    }

    @Test
    fun `PDF search hints only when a reading action is offered`() {
        val find = com.point.core.flow.FindCapability()
        val read = Declared(com.point.core.flow.capabilities.PdfCapability.ID.value, 1, emptySet())
        val state = ObjectState(ObjectKind.PDF)
        val both = DesktopRegistry(setOf(find, read))
        assertEquals(listOf(find.missing(state)), both.latentBubblesFor(state).map { it.missing })
        assertEquals(emptyList<String>(), DesktopRegistry(setOf(find)).latentBubblesFor(state).map { it.missing })
        val known = ObjectState(ObjectKind.PDF, setOf(com.point.core.model.Feature.HAS_TEXT))
        assertEquals(emptyList<String>(), both.latentBubblesFor(known).map { it.missing })
    }

    // ---- Этап 6: Intent участвует и в desktop-ранжировании (ADR-0001 §14) ----

    private class Declared(
        id: String,
        priority: Int,
        private val serves: Set<com.point.core.model.Intent>,
    ) : com.point.core.flow.Capability {
        override val id = com.point.core.model.CapabilityId(id)
        override val icon = ""
        override val meta = com.point.core.flow.CapabilityMeta(priority = priority)
        override fun label(state: ObjectState) = id.value
        override fun accepts(state: ObjectState) = true
        override fun produces(state: ObjectState) = state
        override fun intents(state: ObjectState) = serves
    }

    private val send10 = Declared("send-a", priority = 10, serves = setOf(com.point.core.model.Intent.SEND))
    private val open20 = Declared("open-b", priority = 20, serves = setOf(com.point.core.model.Intent.OPEN))
    private val open30 = Declared("open-c", priority = 30, serves = setOf(com.point.core.model.Intent.OPEN))

    private val mixed = DesktopRegistry(setOf(send10, open20, open30))

    private fun graphWith(intent: com.point.core.model.Intent?) = com.point.core.flow.GraphState(
        com.point.core.model.PointObject(
            "obj", "image/png", com.point.core.model.ScratchRef("/tmp/x.png"), ObjectState(ObjectKind.IMAGE),
        ),
        intent = intent,
    )

    @Test
    fun `a matching intent lifts its capabilities above the rest`() {
        val titles = mixed.bubblesFor(graphWith(com.point.core.model.Intent.OPEN)).map { it.capabilityId.value }

        assertEquals(listOf("open-b", "open-c", "send-a"), titles)
    }

    @Test
    fun `a non-matching capability stays in the list`() {
        val titles = mixed.bubblesFor(graphWith(com.point.core.model.Intent.OPEN)).map { it.capabilityId.value }

        assertEquals("Intent не убирает действия", true, titles.contains("send-a"))
    }

    @Test
    fun `without an intent the old desktop order holds`() {
        val plain = mixed.bubblesFor(ObjectState(ObjectKind.IMAGE)).map { it.capabilityId.value }
        val nullIntent = mixed.bubblesFor(graphWith(null)).map { it.capabilityId.value }

        assertEquals(listOf("send-a", "open-b", "open-c"), plain)
        assertEquals(plain, nullIntent)
    }

    @Test
    fun `capabilities sharing the intent keep their relative priority`() {
        val titles = mixed.bubblesFor(graphWith(com.point.core.model.Intent.OPEN)).map { it.capabilityId.value }

        assertEquals("равные по смыслу — по прежнему priority", listOf("open-b", "open-c"), titles.take(2))
    }

    /**
     * Негодному объекту читать себя не предлагается и на компьютере (#994): пустой файл,
     * помеченный при приёме, оставляет только двери, берущие его как есть.
     */
    @Test
    fun `негодному на компьютере чтение не предлагается, открыть и сохранить остаются`() {
        val read = Declared("read", priority = 1, serves = setOf(com.point.core.model.Intent.UNDERSTAND))
        val registry = DesktopRegistry(setOf(PcOpenCapability(), PcSaveAsCapability(), read))

        val ids = registry.bubblesFor(empty()).map { it.capabilityId.value }

        assertEquals(listOf("pc-open", "pc-save-as"), ids)
        assertEquals(
            "годному чтение по-прежнему первое",
            "read",
            registry.bubblesFor(ObjectState(ObjectKind.TEXT)).first().capabilityId.value,
        )
    }

    /**
     * Пустой файл, помеченный при приёме (`Inbox`): и метка, и её слова — то, что компьютер
     * действительно кладёт на объект.
     */
    private fun empty() = com.point.core.flow.GraphState(
        com.point.core.model.PointObject(
            id = "empty",
            mime = "text/plain",
            uri = com.point.core.model.ValueRef(""),
            state = ObjectState(ObjectKind.TEXT, setOf(com.point.core.model.Feature.UNUSABLE)),
            metadata = mapOf(
                com.point.core.flow.META_UNUSABLE_REASON to com.point.core.flow.EMPTY_FILE_REASON,
            ),
        ),
    )

    // ---- Фаза A редизайна: двери-обманки исчезают, отказ исполнителя честен ----

    private class OfficeOnlyRealizer : com.point.core.flow.Realizer {
        override val capabilityId = com.point.core.model.CapabilityId("pdf")
        override fun accepts(state: ObjectState) = state.kind == ObjectKind.OFFICE
        override fun unavailableReason() = "В PDF на компьютере превращаются только документы"
        override suspend fun perform(
            input: com.point.core.model.PointObject,
            amendment: String?,
        ): com.point.core.model.ActionResult = com.point.core.model.ActionResult.Done("ок")
    }

    @Test
    fun `дверь без исполнителя под этот объект не показывается`() {
        // Живой аналог: «В PDF» на картинке всегда падало — capability шире реализатора.
        val wide = Declared("pdf", priority = 5, serves = emptySet())
        val resolver = DesktopResolver(setOf(OfficeOnlyRealizer()))
        val honest = DesktopRegistry(setOf(wide), runnable = resolver::canRun)

        assertEquals(
            emptyList<String>(),
            honest.bubblesFor(ObjectState(ObjectKind.IMAGE)).map { it.capabilityId.value },
        )
        assertEquals(
            listOf("pdf"),
            honest.bubblesFor(ObjectState(ObjectKind.OFFICE)).map { it.capabilityId.value },
        )
    }

    @Test
    fun `нет исполнителя — честная причина, а не первый попавшийся`() {
        val resolver = DesktopResolver(setOf(OfficeOnlyRealizer()))

        val thrown = runCatching {
            resolver.realizerFor(com.point.core.model.CapabilityId("pdf"), ObjectState(ObjectKind.IMAGE))
        }.exceptionOrNull()

        assertEquals(
            "В PDF на компьютере превращаются только документы",
            (thrown as NoWayHere).why,
        )
    }

    @Test
    fun `отвеченный вопрос уступает следующему шагу`() {

        // #1411: после расшифровки «Расшифровать» оставалось первым своим приоритетом.
        val transcribe = Declared("transcribe", priority = 10, serves = setOf(com.point.core.model.Intent.UNDERSTAND))
        val understand = Declared("understand", priority = 31, serves = setOf(com.point.core.model.Intent.UNDERSTAND))
        val both = DesktopRegistry(setOf(transcribe, understand))
        val heard = com.point.core.flow.GraphState(
            com.point.core.model.PointObject(
                "rec", "audio/ogg", com.point.core.model.ScratchRef("/tmp/x.ogg"), ObjectState(ObjectKind.AUDIO),
                metadata = mapOf(
                    com.point.core.flow.investigationKey(transcribe.id) to com.point.core.flow.InvestigationState.FOUND.wire,
                ),
            ),
        )

        assertEquals(listOf("transcribe", "understand"), both.bubblesFor(ObjectState(ObjectKind.AUDIO)).map { it.title })
        assertEquals(listOf("understand", "transcribe"), both.bubblesFor(heard).map { it.title })
    }
}
