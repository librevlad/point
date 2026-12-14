package com.point

import com.point.core.flow.AI_PROVIDERS
import com.point.core.flow.AppLauncher
import com.point.core.flow.AppTarget
import com.point.core.flow.Capability
import com.point.core.flow.CapabilityMeta
import com.point.core.flow.CapabilityRegistry
import com.point.core.flow.CollectionContent
import com.point.core.flow.Latency
import com.point.core.flow.CapabilityUsage
import com.point.core.flow.Enrichment
import com.point.core.flow.EnrichmentUpdate
import com.point.core.flow.HistoryStore
import com.point.core.flow.ObjectStore
import com.point.core.flow.PrivacyConsent
import com.point.core.flow.Realizer
import com.point.core.flow.Resolver
import com.point.core.flow.UserAiConfig
import com.point.core.flow.UserKeyStore
import com.point.core.flow.capabilities.DropLinkCapability
import com.point.core.flow.capabilities.NEEDS_ACCOUNT_FOR_LINK
import com.point.core.model.ActionResult
import com.point.core.model.Bubble
import com.point.core.model.CapabilityId
import com.point.core.model.Feature
import com.point.core.model.HistoryEntry
import com.point.core.model.Intent
import com.point.core.model.ObjectKind
import com.point.core.model.ObjectState
import com.point.core.model.PointObject
import com.point.core.model.Preview
import com.point.core.model.ResultObject
import com.point.core.model.ScratchRef
import com.point.core.model.ValueRef
import com.point.core.ui.Outcome
import com.point.executors.OpenInCapability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FlowViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    private val store = FakeStore()
    private val resolver = FakeResolver()
    private val enrichment = FakeEnrichment()
    private val history = FakeHistory()
    private val usage = FakeUsage()
    private val chosenApps = FakeChosenApps()
    private val userKeys = FakeUserKeys()
    private val consent = FakePrivacyConsent()
    private val appLauncher = FakeAppLauncher()
    private val sensory = FakeSensoryFeedback()
    private val sensorySettings = FakeSensorySettings()

    private val cloudPrivacy = object : com.point.core.flow.CloudPrivacySettings {
        var level = com.point.core.flow.PrivacyLevel.DEFAULT
        override fun level() = level
        override suspend fun setLevel(level: com.point.core.flow.PrivacyLevel) { this.level = level }
    }
    private val snapshot = FakeFlowSnapshotStore()

    /** Реестр последнего собранного разбора — нужен там, где считают обращения к нему. */
    private var registry: FakeRegistry? = null

    /** Память об объектах одним местом (#1026): в тестах считает, что и сколько забыто. */
    private val memory = object : com.point.core.flow.PointMemory {
        var forgotten = 0
        var kept = com.point.core.flow.HistoryFootprint(2, 2048L)
        override suspend fun footprint() = kept
        override suspend fun forgetAll(): com.point.core.flow.HistoryFootprint {
            forgotten++
            val was = kept
            kept = com.point.core.flow.HistoryFootprint(0, 0L)
            history.clearAll()
            snapshot.clear()
            store.clear()
            return was
        }
    }
    private val crashLog = FakeCrashLog()

    private val noFrames = object : SelectionFrames {

        /** Последний путь, по которому спрашивали картинку (#812). */
        var askedPath: String? = null
        override fun frame(path: String, maxPx: Int): com.point.data.SelectionFrame? {
            askedPath = path
            return null
        }
    }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun vm(
        caps: Map<CapabilityId, Set<Intent>> = mapOf(CapabilityId("a") to setOf(Intent.PREPARE)),
        cloud: Set<CapabilityId> = emptySet(),
        slow: Set<CapabilityId> = emptySet(),
        linkMonitor: com.point.core.flow.LinkMonitor = com.point.core.flow.RememberingLinkMonitor(),

        account: com.point.core.flow.AccountStore = FakeAccountStore(TEST_ACCOUNT),
        circleStore: com.point.core.flow.CircleStore = com.point.core.flow.InMemoryCircleStore(),
        accountClient: com.point.core.flow.AccountClient = FakeCircleClient(),

        pendingLogins: com.point.core.flow.PendingLoginStore = com.point.core.flow.InMemoryPendingLogins(),
        browser: com.point.core.flow.BrowserOpener = com.point.core.flow.BrowserOpener { },
        sharedTexts: com.point.core.flow.SharedTexts = FakeSharedTexts(),

        keyNeeding: Set<CapabilityId> = emptySet(),

        /** Настоящие действия Point рядом с выдуманными: экран спрашивает их о них самих (#1131). */
        own: List<Capability> = emptyList(),

        pdf: com.point.core.flow.PdfRasterizer = FakePdfRasterizer(),
    ) = FlowViewModel(store, FakeRegistry(caps, cloud, slow, keyNeeding, own) { userKeys.keys().mine.isNotEmpty() }.also { registry = it }, resolver, ChatTalk(chatResponder, store, com.point.core.flow.GraphKnowledge(store, chatPdfText)), enrichment, history, usage, chosenApps, SettingsParts(userKeys, aiFacts, builtInKeys, keyCheck, sensorySettings), consent, appLauncher, pdf, sensory, cloudPrivacy, com.point.core.flow.YoloMode.OFF, snapshot, crashLog, dispatcher, AppIconResolver { null }, PcParts(pcLinks, pcTransport, pcCaps, linkMonitor, PulledFileFactory { name -> java.io.File(java.io.File(System.getProperty("java.io.tmpdir")), "pulled-" + name).absolutePath }), noFrames, com.point.core.flow.PhoneRegion { "UA" }, AccountParts(account, accountClient, circleStore, pendingLogins, deviceKeys, com.point.core.flow.MemoryPointAiQuota()), browser, sharedTexts, memory)

    private val keyCheck = FakeAiKeyCheck()

    private val aiFacts = FakeAiFacts()

    private val builtInKeys = FakeBuiltInKeys()

    private class FakeAiKeyCheck : com.point.core.flow.AiKeyCheck {
        var probe = com.point.core.flow.KeyProbe(status = 200, reply = "Готово")
        var asked: UserAiConfig? = null

        var explode = false
        override suspend fun check(config: UserAiConfig): com.point.core.flow.KeyProbe {
            asked = config
            if (explode) error("что-то сломалось внутри проверки")
            return probe
        }
    }

    private val chatResponder = FakeChatResponder()

    /** Разговору здесь читать нечего: проверяется сам разговор, а не содержимое объекта. */
    private val chatPdfText = object : com.point.core.flow.PdfTextExtractor {
        override suspend fun extractText(obj: PointObject, atMost: Int?) = ""
    }
    private val pcCaps = FakePcCaps()
    private val pcLinks = FakePcLinks()
    private val deviceKeys = object : com.point.core.flow.DeviceKeyStore {
        override fun keys() = TEST_KEYS
    }
    private val pcTransport = FakePcTransport()

    private class FakePcCaps : com.point.core.flow.PcCapsStore {
        var saved: List<com.point.core.flow.PcRemoteAction>? = null
        var cleared = false
        override fun all(): List<com.point.core.flow.PcRemoteAction> = saved.orEmpty()
        override suspend fun save(caps: List<com.point.core.flow.PcRemoteAction>) { saved = caps }
        override suspend fun clear() { cleared = true; saved = null }
    }

    private fun bubble(id: String = "a", title: String = "Действие") =
        Bubble("x", title, CapabilityId(id), ObjectState(ObjectKind.TEXT))

    /** Сделанное последним действием — оно стоит у исходника (P4). */
    private fun FlowViewModel.lastMade(): PointObject {
        val frame = ui.value.frame!!
        return com.point.core.flow.madeOf(frame.obj.id, frame.found, frame.relations).last()
    }

    /** Войти в сделанное: касание по записи «Получилось» у исходника. */
    private fun FlowViewModel.enterMade() = onFound(lastMade())

    /**
     * #570: у документа без единой страницы предпросмотр не выходит — и человек читал общее
     * «файл не открылся — он повреждён или это не изображение». Пустой документ обязан
     * сказать про себя правду, и это знание остаётся с объектом (#684/#685).
     */
    @Test fun `документ без страниц сам говорит, что страниц в нём нет`() = runTest(dispatcher) {
        store.kind = ObjectKind.PDF
        val vm = vm(
            pdf = object : com.point.core.flow.PdfRasterizer {
                override suspend fun rasterize(obj: PointObject) = com.point.core.flow.RasterizedPages(ScratchRef("/pages"), total = 0)
                override suspend fun rasterizeFirstPage(obj: PointObject): ScratchRef? =
                    error(com.point.core.flow.READER_NO_PAGES)
            },
        )

        vm.onShared("doc.pdf", "application/pdf"); advanceUntilIdle()

        val obj = vm.ui.value.frame?.obj
        assertNotNull("объект остаётся на экране", obj)
        assertTrue("годность — часть состояния объекта", obj!!.state.has(Feature.UNUSABLE))
        assertEquals(
            "В документе нет ни одной страницы",
            obj.metadata[com.point.core.flow.META_UNUSABLE_REASON],
        )
    }

    /**
     * #1419 (живьём на эмуляторе 03.09.2026): «Открыть» документ без стороннего приложения
     * запускало сам Point как открывалку его же файла, а приём начинался с очистки рабочей папки
     * — источник стирался до чтения, и человек читал «Не удалось открыть объект» про целый файл.
     * Своё перед приёмом не стирается; чужое — как и раньше.
     */
    @Test fun `свой же файл не стирается до того, как прочитан`() = runTest(dispatcher) {
        val vm = vm()
        store.own = setOf("content://com.point.fileprovider/scratch/own")

        vm.onShared("content://com.point.fileprovider/scratch/own", "application/pdf"); advanceUntilIdle()
        assertEquals("очистка перед приёмом стёрла бы источник", 0, store.clearedTimes)

        vm.onShared("content://other.app/doc", "application/pdf"); advanceUntilIdle()
        assertEquals("чужой источник — папка очищается, как и раньше", 1, store.clearedTimes)
    }

    /**
     * #1033 (живьём на эмуляторе 19.08.2026): PDF с целым заголовком и мусорным телом. Первая
     * страница не отрисовалась, и подзаголовок объяснял поломку словами про картинку — «или
     * это не изображение» — прямо под подписью «PDF». Головной путь карточки идёт здесь: чем
     * бы ридер ни отказался, отказ на экране называет вид принесённого объекта.
     *
     * Документ, который не собрался из байтов, ридер называет сам — тем же словом словаря,
     * каким чтение снимка называет неразобранные байты (#1258, #1271). Так его и приносит
     * сюда `PdfRendererRasterizer`, поймав `IOException` от `PdfRenderer`.
     */
    @Test fun `битый PDF на экране объяснён словами про PDF, а не про изображение`() = runTest(dispatcher) {
        store.kind = ObjectKind.PDF
        val vm = vm(
            pdf = object : com.point.core.flow.PdfRasterizer {
                override suspend fun rasterize(obj: PointObject) = com.point.core.flow.RasterizedPages(ScratchRef("/pages"), total = 0)
                override suspend fun rasterizeFirstPage(obj: PointObject): ScratchRef? =
                    error(com.point.core.flow.READER_NOT_DECODED)
            },
        )

        vm.onShared("doc.pdf", "application/pdf"); advanceUntilIdle()

        val obj = vm.ui.value.frame?.obj
        assertNotNull("объект остаётся на экране", obj)
        assertTrue("негодность — часть состояния объекта", obj!!.state.has(Feature.UNUSABLE))
        val said = obj.metadata[com.point.core.flow.META_UNUSABLE_REASON]
        assertEquals(
            "подзаголовок взял слово из общего словаря по виду объекта",
            com.point.core.flow.readerFailure(com.point.core.flow.READER_NOT_DECODED, ObjectKind.PDF),
            said,
        )
        assertFalse("словами про картинку PDF больше не объясняют", said!!.contains("изображени"))
    }

    /**
     * #1271: приговор объекту выносит только ридер, и только о самом объекте.
     *
     * Полный телефон: документ разобрался, страница отрисовалась, а записать её в scratch
     * не вышло — `IOException` «No space left on device». Пока предпросмотр судил по типу
     * исключения, этот отказ был неотличим от отказа `PdfRenderer` разобрать байты: целый
     * документ получал `Feature.UNUSABLE` и «Файл не открылся — он повреждён или это не
     * PDF» до конца сеанса, потому что снять метку нечем. Место кончилось не у документа.
     */
    @Test fun `страница не записалась — виноват не документ`() = runTest(dispatcher) {
        store.kind = ObjectKind.PDF
        val vm = vm(
            pdf = object : com.point.core.flow.PdfRasterizer {
                override suspend fun rasterize(obj: PointObject) = com.point.core.flow.RasterizedPages(ScratchRef("/pages"), total = 0)
                override suspend fun rasterizeFirstPage(obj: PointObject): ScratchRef? =
                    throw java.io.IOException("No space left on device")
            },
        )

        vm.onShared("doc.pdf", "application/pdf"); advanceUntilIdle()

        val frame = vm.ui.value.frame
        assertNotNull("объект остаётся на экране", frame)
        assertFalse("кончившееся место объявило документ негодным", frame!!.obj.state.has(Feature.UNUSABLE))
        assertNull(
            "объекту приписали негодность словами о попытке",
            frame.obj.metadata[com.point.core.flow.META_UNUSABLE_REASON],
        )
        assertTrue(
            "человеку не сказали, что посмотреть не вышло: " + frame.failed,
            frame.failed.any { it.reason == com.point.core.flow.READ_NOT_NOW },
        )
    }

    /**
     * #1271: исход операции не подменяет знание об объекте (Конституция §13, §18.13;
     * CLAUDE.md: «`Failure` принадлежит операции»).
     *
     * Предпросмотр метил негодным ЛЮБОЙ свой срыв — PDF под паролем, исчезнувший файл,
     * редкий OOM, — и человек читал «Файл не открылся — он повреждён» на целом документе.
     * Снять метку в сеансе нечем: `without(Feature.UNUSABLE)` в продукте нет ни одного.
     * Поэтому она и ставится только там, где дело в самом файле; остальное — упрёк
     * операции: сказано, что не вышло, и путь наружу остаётся открытым.
     *
     * #1258 здесь же: словарь не опознал сигнал — значит и обвинять файл человека нечем.
     */
    @Test fun `сорвавшийся предпросмотр не объявляет годный документ негодным`() = runTest(dispatcher) {
        store.kind = ObjectKind.PDF
        val vm = vm(
            pdf = object : com.point.core.flow.PdfRasterizer {
                override suspend fun rasterize(obj: PointObject) = com.point.core.flow.RasterizedPages(ScratchRef("/pages"), total = 0)
                override suspend fun rasterizeFirstPage(obj: PointObject): ScratchRef? =
                    throw SecurityException("password required")
            },
        )

        vm.onShared("doc.pdf", "application/pdf"); advanceUntilIdle()

        val frame = vm.ui.value.frame
        assertNotNull("объект остаётся на экране", frame)
        assertFalse("сорвавшаяся попытка объявила объект негодным", frame!!.obj.state.has(Feature.UNUSABLE))
        assertNull(
            "объекту приписали негодность словами о попытке",
            frame.obj.metadata[com.point.core.flow.META_UNUSABLE_REASON],
        )
        assertTrue(
            "человеку не сказали, что посмотреть не вышло: " + frame.failed,
            frame.failed.any { it.reason == com.point.core.flow.READ_NOT_NOW },
        )
    }

    /**
     * #812 + #1271: пропажа файла и порча файла — разные ответы человеку.
     *
     * `BitmapFactory` на пропавшем пути молча отдаёт `null` — ровно то же, что на
     * неразобранных байтах. Пока предпросмотр читал это молчание как приговор, снимок,
     * файл которого ушёл вместе со scratch, объявлялся повреждённым на весь сеанс: снять
     * `Feature.UNUSABLE` в продукте нечем. Читать было нечего — это про попытку.
     *
     * Вторая половина сторожит, чтобы сужение не отняло у ридера его собственное слово:
     * файл на месте, а снимок из него не собрался — вот это и есть негодный объект.
     */
    @Test fun `исчезнувший снимок — про попытку, а испорченный — про сам снимок`() = runTest(dispatcher) {
        val gone = vm()
        gone.onShared("uri", "image/jpeg"); advanceUntilIdle()

        val vanished = gone.ui.value.frame!!
        assertFalse("пропажу файла назвали негодностью снимка", vanished.obj.state.has(Feature.UNUSABLE))
        assertNull(
            "объекту приписали негодность там, где читать было нечего",
            vanished.obj.metadata[com.point.core.flow.META_UNUSABLE_REASON],
        )
        assertTrue(
            "человеку не сказали, что посмотреть не вышло: " + vanished.failed,
            vanished.failed.any { it.reason == com.point.core.flow.READ_NOT_NOW },
        )

        store.path = java.io.File.createTempFile("point-shot", ".jpg")
            .apply { deleteOnExit(); writeBytes(ByteArray(8)) }
            .absolutePath
        val broken = vm()
        broken.onShared("uri", "image/jpeg"); advanceUntilIdle()

        val obj = broken.ui.value.frame!!.obj
        assertTrue("байты на месте и не разобрались — это про сам снимок", obj.state.has(Feature.UNUSABLE))
        assertEquals(
            com.point.core.flow.readerFailure(com.point.core.flow.READER_NOT_DECODED, ObjectKind.IMAGE),
            obj.metadata[com.point.core.flow.META_UNUSABLE_REASON],
        )
    }

    /**
     * Живая охота 12.08.2026 (#812): объект остался открытым, а его файл ушёл вместе со
     * scratch — обводка отвечала «Не удалось открыть страницу для выделения», хотя копия
     * того же объекта лежала в истории.
     */
    @Test fun `обводка берёт файл из истории, когда scratch уже убран`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/jpeg"); advanceUntilIdle()
        val kept = java.io.File.createTempFile("kept", ".jpg").apply { writeBytes(ByteArray(8)) }
        history.opened = PointObject(
            id = vm.ui.value.frame!!.obj.id,
            mime = "image/jpeg",
            uri = ScratchRef(kept.absolutePath),
            state = ObjectState(ObjectKind.IMAGE),
        )

        vm.openSelection(); advanceUntilIdle()

        assertEquals("к истории обратились за файлом", kept.absolutePath, noFrames.askedPath)
    }

    @Test fun `выделение открывается и без слоя слов — отказ приходит от картинки, а не от чтения`() =
        runTest(dispatcher) {

            val vm = vm()
            vm.onShared("uri", "image/jpeg"); advanceUntilIdle()

            vm.openSelection(); advanceUntilIdle()

            assertEquals("Не удалось открыть страницу для выделения", vm.ui.value.message)
            assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)
        }


    @Test fun `a direct app pick is remembered and trains usage`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onPickApp(com.point.core.flow.AppTarget("Telegram", "org.tg", "org.tg.Main")); advanceUntilIdle()

        assertEquals(listOf("org.tg"), chosenApps.recorded.map { it.packageName })
        assertEquals(ObjectKind.IMAGE, chosenApps.recorded.single().kind)
        assertTrue(usage.recorded.contains(CapabilityId("app:org.tg#IMAGE")))
    }

    @Test fun `a bridged pick is not remembered as a capability seed`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onPickApp(com.point.core.flow.AppTarget("Acrobat · PDF", "com.adobe", "com.adobe.Main", via = "pdf")); advanceUntilIdle()

        assertTrue(chosenApps.recorded.isEmpty())
    }

    @Test fun `a previous crash surfaces once and is forgotten on dismiss`() = runTest(dispatcher) {
        crashLog.report = "Point 0.2.0 crashed"
        val vm = vm(); advanceUntilIdle()

        assertEquals("Point 0.2.0 crashed", vm.crashReport.value)

        vm.dismissCrashReport(); advanceUntilIdle()
        assertNull(vm.crashReport.value)
        assertEquals(1, crashLog.clearedTimes)
    }

    private fun tempFile(content: String): String =
        java.io.File.createTempFile("snap", ".bin").apply { writeText(content); deleteOnExit() }.absolutePath

    @Test fun `restores the journey after process death`() = runTest(dispatcher) {
        snapshot.frames = listOf(
            com.point.core.model.FlowSnapshotFrame(
                "root", ObjectKind.IMAGE, "image/png", tempFile("img"),
                metadata = mapOf("entity.phone" to "+380671234567"),
            ),
            com.point.core.model.FlowSnapshotFrame(
                "step", ObjectKind.TEXT, "text/plain", tempFile("txt"),
                viaCapabilityId = "ocr", viaTitle = "Распознать текст",
            ),
        )
        val vm = vm(); vm.restoreJourney(); advanceUntilIdle()

        assertEquals(ObjectKind.TEXT, vm.ui.value.frame?.obj?.state?.kind)
        assertEquals(2, vm.ui.value.path.size)
        assertEquals("Распознать текст", vm.ui.value.path.last().via)
        assertEquals("+380671234567", vm.ui.value.path.let { snapshot.frames.first().metadata["entity.phone"] })
    }

    private fun waybill(id: String, value: String, region: String) = PointObject(
        id = id,
        mime = "text/plain",
        uri = ValueRef(value),
        state = ObjectState(com.point.core.flow.KIND_IDENTIFIER),
        metadata = mapOf(
            com.point.core.flow.META_ENTITY_TRACK to value,
            com.point.core.flow.META_AT_REGION to region,
        ),
        sourceObjects = listOf("root"),
    )

    @Test fun `restore returns found objects, relations and focus to the frame`() = runTest(dispatcher) {
        val a = waybill("root:identifier:A", "20 4514 9154 9395", "10.0 20.0 210.0 60.0")
        val b = waybill("root:identifier:B", "59 0012 3456 7890", "10.0 120.0 210.0 160.0")
        snapshot.frames = listOf(
            com.point.core.model.FlowSnapshotFrame(
                "root", ObjectKind.IMAGE, "image/png", tempFile("img"),
                found = listOf(a, b),
                relations = listOf(
                    com.point.core.model.Relation(a.id, com.point.core.model.RelationType.FOUND_IN, "root"),
                    com.point.core.model.Relation(b.id, com.point.core.model.RelationType.FOUND_IN, "root"),
                ),
                focusRegion = "10.0 120.0 210.0 160.0",
                focusIds = "w3 w4",
            ),
        )
        val vm = vm(); vm.restoreJourney(); advanceUntilIdle()

        val frame = vm.ui.value.frame!!
        assertEquals(listOf(a.id, b.id), frame.found.map { it.id })
        assertEquals(2, frame.relations.size)
        assertEquals(listOf("w3", "w4"), frame.focus?.atomIds)
        assertEquals(120f, frame.focus?.region?.top)

        val (first, second) = frame.found
        assertTrue("объекты одного kind различимы по id", first.id != second.id)
        assertTrue(
            "и по месту на источнике",
            first.metadata[com.point.core.flow.META_AT_REGION] !=
                second.metadata[com.point.core.flow.META_AT_REGION],
        )
    }

    // #769, живая охота 11.08.2026 на почтовой наклейке: человека объявляют двое — роль на
    // документе даёт имя, пара «имя + номер» даёт телефон. Второй молча заменял первого, и
    // внутри найденного человека не оставалось ни телефона, ни «Сохранить контакт».
    @Test fun `один человек объявлен дважды — знание складывается, а не заменяется`() = runTest(dispatcher) {
        val named = PointObject(
            id = "root:party:думброван",
            mime = "text/plain",
            uri = ValueRef("Думброван Олександр"),
            state = ObjectState(com.point.core.flow.KIND_PERSON),
            metadata = mapOf(com.point.core.flow.META_GRAPH_ROLE_PREFIX + "receiver" to "Думброван Олександр"),
            sourceObjects = listOf("root"),
        )
        val withPhone = named.copy(
            state = ObjectState(com.point.core.flow.KIND_PERSON, setOf(com.point.core.model.Feature.HAS_PHONE)),
            metadata = mapOf(com.point.core.flow.META_ENTITY_PREFIX + "phone" to "067 636 05 60"),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(emptySet(), emptyMap(), emptyList(), objects = listOf(named)),
            EnrichmentUpdate(emptySet(), emptyMap(), emptyList(), objects = listOf(withPhone)),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        val person = vm.ui.value.frame!!.found.single { it.id == named.id }
        assertEquals("067 636 05 60", person.metadata[com.point.core.flow.META_ENTITY_PREFIX + "phone"])
        assertEquals(
            named.uri.value,
            person.metadata[com.point.core.flow.META_GRAPH_ROLE_PREFIX + "receiver"],
        )
        assertTrue("телефон объявлен признаком", person.state.has(com.point.core.model.Feature.HAS_PHONE))
    }

    @Test fun `entering a found object carries only its own relations`() = runTest(dispatcher) {
        val a = waybill("root:identifier:A", "20 4514 9154 9395", "10.0 20.0 210.0 60.0")
        val b = waybill("root:identifier:B", "59 0012 3456 7890", "10.0 120.0 210.0 160.0")
        enrichment.updates = listOf(
            EnrichmentUpdate(
                emptySet(), emptyMap(), emptyList(),
                objects = listOf(a, b),
                relations = listOf(
                    com.point.core.model.Relation(a.id, com.point.core.model.RelationType.FOUND_IN, "root"),
                    com.point.core.model.Relation(b.id, com.point.core.model.RelationType.FOUND_IN, "root"),
                ),
            ),
        )
        enrichment.understandsOnce = true
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val root = vm.ui.value.frame!!
        assertEquals(2, root.found.size)

        vm.onFound(root.found.first { it.id == a.id }); advanceUntilIdle()

        val child = vm.ui.value.frame!!
        assertEquals(a.id, child.obj.id)
        assertEquals("только связи самого объекта", listOf(a.id), child.relations.map { it.fromId })
        assertTrue("чужие находки не тащим", child.found.isEmpty())

        vm.onBack()
        assertEquals("родительский кадр цел", 2, vm.ui.value.frame?.found?.size)
    }

    private val ownerName = "Тарасенко Світлана"

    private val owner = PointObject(
        id = com.point.core.flow.partyNodeId("root", ownerName),
        mime = "text/plain",
        uri = ValueRef(ownerName),
        state = ObjectState(com.point.core.flow.KIND_PERSON),
        metadata = mapOf(com.point.core.flow.META_GRAPH_ROLE_PREFIX + "sender" to ownerName),
        sourceObjects = listOf("root"),
    )

    private fun phoneNode(value: String) = PointObject(
        id = "root:phone",
        mime = "text/plain",
        uri = ValueRef(value),
        state = ObjectState(com.point.core.flow.KIND_PHONE),
        metadata = mapOf(com.point.core.flow.META_ENTITY_PHONE to value),
        sourceObjects = listOf("root"),
    )

    private fun belongs(node: PointObject, party: PointObject) =
        com.point.core.model.Relation(node.id, com.point.core.model.RelationType.BELONGS_TO, party.id)

    /**
     * Принадлежность едет с объектом внутрь (#1176): вход в найденный номер забирает его
     * окрестность — хозяина и связи с ним, — и внутри по-прежнему видно, чей он.
     */
    @Test fun `вход в найденный номер забирает его хозяина вместе со связью`() = runTest(dispatcher) {
        val phone = phoneNode("067 636 05 60")
        val stranger = waybill("root:identifier:B", "59 0012 3456 7890", "10.0 120.0 210.0 160.0")
        enrichment.updates = listOf(
            EnrichmentUpdate(
                emptySet(), emptyMap(), emptyList(),
                objects = listOf(phone, owner, stranger),
                relations = listOf(
                    com.point.core.model.Relation(phone.id, com.point.core.model.RelationType.FOUND_IN, "root"),
                    belongs(phone, owner),
                    com.point.core.model.Relation(owner.id, com.point.core.model.RelationType.SENDER, "root"),
                    com.point.core.model.Relation(stranger.id, com.point.core.model.RelationType.FOUND_IN, "root"),
                ),
            ),
        )
        enrichment.understandsOnce = true
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onFound(vm.ui.value.frame!!.found.first { it.id == phone.id }); advanceUntilIdle()

        val child = vm.ui.value.frame!!
        assertEquals(listOf(owner.id), child.found.map { it.id })
        assertTrue("связь с хозяином доехала", belongs(phone, owner) in child.relations)
        assertTrue("роль хозяина доехала", child.relations.any { it.fromId == owner.id })
        assertTrue("чужая находка не доехала", child.relations.none { it.fromId == stranger.id })
    }

    /**
     * У номера один хозяин (#1176): второй виток поправляет прежнего, а не добавляет второго
     * — иначе на экране оставался хозяин с прошлого витка, первый в списке.
     */
    @Test fun `свежая принадлежность узла вытесняет прежнюю, а не встаёт второй`() = runTest(dispatcher) {
        val phone = phoneNode("067 636 05 60")
        val otherName = "Лумброван Олександр"
        val other = owner.copy(
            id = com.point.core.flow.partyNodeId("root", otherName),
            uri = ValueRef(otherName),
            metadata = mapOf(com.point.core.flow.META_GRAPH_ROLE_PREFIX + "receiver" to otherName),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(emptySet(), emptyMap(), emptyList(), objects = listOf(phone, owner, other), relations = listOf(belongs(phone, owner))),
            EnrichmentUpdate(emptySet(), emptyMap(), emptyList(), relations = listOf(belongs(phone, other))),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        val belongings = vm.ui.value.frame!!.relations.filter { it.type == com.point.core.model.RelationType.BELONGS_TO }
        assertEquals(listOf(belongs(phone, other)), belongings)
    }

    /**
     * Принадлежность сказана про значение (#1176): исправленный номер прежнего хозяина не
     * наследует — ни в знании объекта, ни связью в графе.
     */
    @Test fun `исправленный номер прежнего хозяина не наследует`() = runTest(dispatcher) {
        val phone = phoneNode("067 636 05 60")
        enrichment.updates = listOf(
            EnrichmentUpdate(
                emptySet(),
                mapOf(
                    com.point.core.flow.META_ENTITY_PHONE to "067 636 05 60",
                    com.point.core.flow.META_ENTITY_PHONE + com.point.core.flow.META_OF_SUFFIX to
                        com.point.core.flow.META_GRAPH_ROLE_PREFIX + "sender",
                    com.point.core.flow.META_GRAPH_ROLE_PREFIX + "sender" to ownerName,
                ),
                emptyList(),
                objects = listOf(phone, owner),
                relations = listOf(belongs(phone, owner)),
            ),
            EnrichmentUpdate(
                emptySet(),
                mapOf(
                    com.point.core.flow.META_ENTITY_PHONE to "099 111 22 33",
                    com.point.core.flow.META_ENTITY_PHONE + com.point.core.flow.META_SOURCE_SUFFIX to
                        com.point.core.model.Provenance.HUMAN.wire,
                ),
                emptyList(),
            ),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        val frame = vm.ui.value.frame!!
        assertEquals("099 111 22 33", frame.found.single { it.id == phone.id }.metadata[com.point.core.flow.META_ENTITY_PHONE])
        assertNull(frame.obj.metadata[com.point.core.flow.META_ENTITY_PHONE + com.point.core.flow.META_OF_SUFFIX])
        assertTrue(frame.relations.none { it.type == com.point.core.model.RelationType.BELONGS_TO })
    }

    /**
     * Объект в разборе один (#1110).
     *
     * Из производного объекта видно исходник — и вход в него был не возвратом к узлу, а
     * заведением второго с тем же идентификатором: знание об одном объекте расходилось по
     * двум кадрам, а связь с уже созданным из него результатом терялась.
     */
    @Test fun `вход в уже открытый объект возвращает к нему, а не заводит второй`() = runTest(dispatcher) {
        val a = waybill("root:identifier:A", "20 4514 9154 9395", "10.0 20.0 210.0 60.0")
        enrichment.updates = listOf(
            EnrichmentUpdate(
                emptySet(), emptyMap(), emptyList(),
                objects = listOf(a),
                relations = listOf(
                    com.point.core.model.Relation(a.id, com.point.core.model.RelationType.FOUND_IN, "root"),
                ),
            ),
        )
        enrichment.understandsOnce = true
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        val rootId = vm.ui.value.frame!!.obj.id
        val depthAtRoot = vm.ui.value.path.size

        vm.onFound(vm.ui.value.frame!!.found.single()); advanceUntilIdle()
        assertEquals("вошли в находку", a.id, vm.ui.value.frame!!.obj.id)

        // Из находки видно исходник — и вход в него должен вернуть к тому же узлу.
        val backToRoot = vm.ui.value.frame!!.found.firstOrNull { it.id == rootId }
        if (backToRoot != null) {
            vm.onFound(backToRoot); advanceUntilIdle()

            assertEquals("вернулись в исходник", rootId, vm.ui.value.frame!!.obj.id)
            assertEquals("путь не углубился", depthAtRoot, vm.ui.value.path.size)
            assertTrue(
                "знание исходника на месте, а не половина в новом кадре",
                vm.ui.value.frame!!.found.any { it.id == a.id },
            )
        }
    }

    @Test fun `persist writes found, relations and focus so the journey survives`() = runTest(dispatcher) {
        val a = waybill("root:identifier:A", "20 4514 9154 9395", "10.0 20.0 210.0 60.0")
        enrichment.updates = listOf(
            EnrichmentUpdate(
                emptySet(), emptyMap(), emptyList(),
                objects = listOf(a),
                relations = listOf(
                    com.point.core.model.Relation(a.id, com.point.core.model.RelationType.FOUND_IN, "root"),
                ),
            ),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.focusOn(
            com.point.core.flow.Focus(
                objectId = vm.ui.value.frame!!.obj.id,
                region = com.point.core.flow.Box(10f, 120f, 210f, 160f),
                atomIds = listOf("w3", "w4"),
            ),
        )
        advanceUntilIdle()

        val persisted = snapshot.saved.last().first()
        assertEquals(listOf(a.id), persisted.found.map { it.id })
        assertEquals(1, persisted.relations.size)
        assertEquals("10.0 120.0 210.0 160.0", persisted.focusRegion)
        assertEquals("w3 w4", persisted.focusIds)
    }

    @Test fun `a snapshot does not auto-open without an explicit restore — launcher lands on Home`() = runTest(dispatcher) {
        snapshot.frames = listOf(
            com.point.core.model.FlowSnapshotFrame("root", ObjectKind.IMAGE, "image/png", tempFile("img")),
        )
        val vm = vm(); advanceUntilIdle()
        assertNull(vm.ui.value.frame)
    }

    @Test fun `a frame whose file died is skipped on restore`() = runTest(dispatcher) {
        snapshot.frames = listOf(
            com.point.core.model.FlowSnapshotFrame("root", ObjectKind.IMAGE, "image/png", tempFile("img")),
            com.point.core.model.FlowSnapshotFrame("gone", ObjectKind.TEXT, "text/plain", "/nowhere/gone.txt"),
        )
        val vm = vm(); vm.restoreJourney(); advanceUntilIdle()

        assertEquals(1, vm.ui.value.path.size)
        assertEquals(ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
    }

    @Test fun `a fresh share wins over a stale snapshot`() = runTest(dispatcher) {
        snapshot.frames = listOf(
            com.point.core.model.FlowSnapshotFrame("old", ObjectKind.TEXT, "text/plain", tempFile("old")),
        )
        val vm = vm()
        vm.onShared("uri", "image/png")
        vm.restoreJourney()
        advanceUntilIdle()

        assertEquals(ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
        assertEquals(1, vm.ui.value.path.size)
    }

    @Test fun `every step persists the journey, ending the flow clears it`() = runTest(dispatcher) {
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/o")))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(title = "Шаг")); advanceUntilIdle()
        vm.enterMade(); advanceUntilIdle()

        assertEquals(2, snapshot.saved.last().size)
        assertEquals("Шаг", snapshot.saved.last().last().viaTitle)

        vm.endFlow(); advanceUntilIdle()
        assertTrue(snapshot.cleared)
    }

    @Test fun `enrichment findings are persisted into the journey too`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(setOf(Feature.HAS_PHONE), mapOf("entity.phone" to "+380671234567"), emptyList()),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        assertEquals("+380671234567", snapshot.saved.last().last().metadata["entity.phone"])
    }

    @Test fun `конец разбора стирает рабочую копию объекта, а не только запись о пути`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val beforeEnd = store.clearedTimes

        vm.endFlow(); advanceUntilIdle()

        assertTrue("копия объекта обязана быть стёрта", store.clearedTimes > beforeEnd)
    }

    @Test fun `конец разбора уносит и расшаренный текст, а не только рабочую копию`() = runTest(dispatcher) {
        val texts = FakeSharedTexts()
        val vm = vm(sharedTexts = texts)
        vm.onSharedText("пароль от почты"); advanceUntilIdle()
        assertTrue("текст обязан лечь файлом — иначе разбор его не примет", texts.files().isNotEmpty())

        vm.endFlow(); advanceUntilIdle()

        assertTrue("на диске не должно остаться расшаренного текста", texts.files().isEmpty())
    }

    @Test fun `уход из разбора снимает начатую работу`() = runTest(dispatcher) {
        val vm = vm(slow = setOf(CapabilityId("a")))
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble("a"))
        assertNotNull("работа обязана идти — иначе снимать нечего", vm.ui.value.busy)

        vm.endFlow(); advanceUntilIdle()

        assertNull("после ухода работа не продолжается", vm.ui.value.busy)
        assertNull("и её результат не приезжает поверх «Недавнего»", vm.ui.value.frame)
    }

    /**
     * Пачка из очереди компьютера не теряет ни просьб, ни знания (#1090).
     *
     * Прежде две и больше записи уходили в общий набор, а `pc.action` и знание объектов не
     * передавались вовсе — после чего всё подтверждалось и исчезало из очереди компьютера:
     * повторить было неоткуда.
     */
    /**
     * Экран работы говорит, на каком он шаге (#1386).
     *
     * Кольцо крутилось одинаково всё время: «визуально неясно, что именно сейчас происходит —
     * поиск компьютера, подключение или передача объекта». Шаги названы тем, что происходит на
     * самом деле: телефон не ищет компьютер рядом, а спрашивает сервер, что тот оставил.
     */
    @Test fun `забор с компьютера называет каждый свой шаг`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc", "Компьютер")
        pcTransport.outbox = listOf(
            com.point.core.flow.PcOutboxEntry(1, mapOf("name" to "первый.txt", "mime" to "text/plain")),
            com.point.core.flow.PcOutboxEntry(2, mapOf("name" to "второй.txt", "mime" to "text/plain")),
        )
        val vm = vm()
        val said = mutableListOf<String>()
        pcTransport.atFetchOutbox = { vm.ui.value.busyStage?.let { said += it } }
        pcTransport.atDownload = { vm.ui.value.busyStage?.let { said += it } }

        vm.pullFromPc(); advanceUntilIdle()

        assertEquals(
            listOf(
                "Спрашиваю, что оставил компьютер",
                "Забираю первый.txt · 1 из 2",
                "Забираю второй.txt · 2 из 2",
            ),
            said,
        )
    }

    @Test fun `пачка с просьбами не теряет ни просьб, ни знания`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc", "Компьютер")
        pcTransport.outbox = listOf(
            com.point.core.flow.PcOutboxEntry(1, mapOf("name" to "первый.txt", "mime" to "text/plain", "pc.action" to "a")),
            com.point.core.flow.PcOutboxEntry(2, mapOf("name" to "второй.txt", "mime" to "text/plain", "pc.action" to "b")),
        )
        val vm = vm()

        vm.pullFromPc(); advanceUntilIdle()

        assertEquals("подтверждено больше, чем разобрано", listOf(1), pcTransport.acked)
        assertEquals("оставшееся не показано в очереди", 1, vm.fromPcCount.value)
    }

    /**
     * Разбор не правится из системного потока (#1117).
     *
     * Пропажа и возврат сети приходят с чужого потока — оттуда Point правил стек разбора
     * напрямую и падал с `IndexOutOfBounds`, теряя объект человека. Работа обязана попадать
     * в ту же очередь, что и любое другое изменение разбора.
     */
    @Test fun `смена сети не правит разбор из чужого потока`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val before = registry?.asked ?: 0

        val outside = Thread { vm.networkChanged() }
        outside.start()
        outside.join()

        assertEquals("разбор пересобран прямо из системного потока", before, registry?.asked)
        advanceUntilIdle()
        assertTrue("в своей очереди пересборка так и не случилась", (registry?.asked ?: 0) > before)
    }

    /**
     * «Забыть всё» забывает всё, что обещано (#1026).
     *
     * Прежде убирался только перечень: копия объекта, снимок разбора и переписка с моделью
     * оставались на устройстве, а человек читал «Пока ничего не сохранено». Здесь проверяется
     * эффект обещания, а не надпись: память спрошена целиком, открытый разбор закрыт (его
     * копии больше нет), и человеку сказано, чего он лишился.
     */
    @Test fun `забыть всё убирает всю память и закрывает разбор`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        assertNotNull("объект обязан быть открыт — иначе закрывать нечего", vm.ui.value.frame)

        vm.clearHistory(); advanceUntilIdle()

        assertEquals("память спрошена не целиком", 1, memory.forgotten)
        assertNull("человек остался на объекте, которого больше нет", vm.ui.value.frame)
        val said = vm.ui.value.message.orEmpty()
        assertTrue("о забытом не сказано ни слова-$said", said.contains("Забыто"))
        assertEquals("сводка памяти не обновилась", 0, vm.ui.value.memory?.count)
    }

    /**
     * Начатое нельзя терять молча (#1133, ADR-0001 §18).
     *
     * Прежде новый объект поверх идущей работы обрывал её без единого слова: экран
     * переключался, облачная работа доживала в пустоту, результат не приходил никуда.
     */
    @Test fun `новый объект поверх идущей работы обрывает её со сказанным исходом`() = runTest(dispatcher) {
        val vm = vm(slow = setOf(CapabilityId("a")))
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble("a"))
        assertNotNull("работа обязана идти — иначе обрывать нечего", vm.ui.value.busy)

        vm.onShared("uri2", "image/png"); advanceUntilIdle()

        val said = vm.ui.value.message.orEmpty()
        assertTrue("об обрыве не сказано ни слова-$said", said.isNotBlank())
        assertTrue("прерванный шаг не назван-$said", said.contains(bubble("a").title))
    }

    /**
     * Телефон — исполнитель, а не новый дом объекта (ADR-0001 §7).
     *
     * Просьба компьютера «сделай у себя» прежде выглядела переездом: объект открывался на
     * телефоне, работа шла здесь и здесь же оставалась, а на компьютере шаг ждал вечно.
     */
    @Test fun `просьба компьютера исполняется, но объект не переезжает на телефон`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc", "Компьютер", "http://pc")
        pcTransport.outbox = listOf(
            com.point.core.flow.PcOutboxEntry(
                1,
                mapOf(
                    "name" to "накладная.jpg",
                    "mime" to "image/jpeg",
                    com.point.core.flow.PcExecFields.ACTION to "a",
                    com.point.core.flow.PcExecFields.LABEL to "Убрать фон",
                    com.point.core.flow.PcExecFields.REQUEST to "r-1",
                    com.point.core.flow.PcExecFields.HOME to "obj-at-home",
                ),
            ),
        )
        val vm = vm()

        vm.pullFromPc(); advanceUntilIdle()

        assertNull("объект компьютера не должен открываться на телефоне", vm.ui.value.frame)
        val back = pcTransport.sent.singleOrNull()
        assertNotNull("результат не уехал домой", back)
        assertEquals("obj-at-home", back!![com.point.core.flow.PcExecFields.HOME])
        assertEquals("r-1", back[com.point.core.flow.PcExecFields.REQUEST])
    }

    /**
     * Просьба компьютера входит в те же две двери, что и тап человека здесь (#1269).
     *
     * Человек закрыл дорогу наружу, а телефон по просьбе компьютера всё равно отправлял:
     * `executeForPc` шёл мимо режима и мимо согласия. Конституция §11 — объект покидает
     * устройства только с согласия человека, и выбранный режим это согласие уже отменил.
     */
    @Test fun `просьба компьютера в закрытом режиме не исполняется — компьютер узнаёт причину`() = runTest(dispatcher) {
        cloudPrivacy.level = com.point.core.flow.PrivacyLevel.DEVICE_ONLY
        pcLinks.pc = com.point.core.flow.LinkedPc("pc", "Компьютер", "http://pc")
        pcTransport.outbox = listOf(asksPc())
        val vm = vm(cloud = setOf(CapabilityId("a")))

        vm.pullFromPc(); advanceUntilIdle()

        assertTrue("объект уехал наружу вопреки выбранному режиму", resolver.performed.isEmpty())
        val back = pcTransport.sent.singleOrNull()
        assertNotNull("компьютер не узнал ничего — шаг у него ждёт вечно", back)
        assertEquals(
            com.point.core.flow.PcResultFields.FAILED,
            back!![com.point.core.flow.PcResultFields.OUTCOME],
        )
        assertEquals(
            com.point.core.flow.chainClosedBy(com.point.core.flow.PrivacyLevel.DEVICE_ONLY),
            back[com.point.core.flow.PcResultFields.DETAIL],
        )
    }

    /**
     * Согласие на облако спрашивается там, где действие исполняется (#1269).
     *
     * До «да» объект никуда не уходит, а компьютер видит честное «ждёт», а не галочку
     * «сделано»: у него шаг ещё не состоялся. Сказанное «да» доводит ту же работу.
     */
    @Test fun `облачная просьба компьютера сначала спрашивает человека здесь`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc", "Компьютер", "http://pc")
        pcTransport.outbox = listOf(asksPc())
        val vm = vm(cloud = setOf(CapabilityId("a")))

        vm.pullFromPc(); advanceUntilIdle()

        assertTrue("вопрос об отправке не задан ни на одном экране", vm.ui.value.cloudConsent)
        assertTrue("объект ушёл наружу без ответа человека", resolver.performed.isEmpty())

        // Незавершённый шаг терминальным исходом не является (ADR-0001 §18): «ждёт» — не
        // «не вышло», иначе на компьютере поверх честного «ждёт телефона» ложится провал
        // работы, которая ещё не начиналась (#1269).
        assertEquals(
            com.point.core.flow.PcResultFields.AWAITING,
            pcTransport.sent.single()[com.point.core.flow.PcResultFields.OUTCOME],
        )
        assertEquals(
            com.point.core.flow.AWAITS_CONSENT_TEXT,
            pcTransport.sent.single()[com.point.core.flow.PcResultFields.DETAIL],
        )

        vm.confirmCloud(); advanceUntilIdle()

        assertEquals("после «да» работа не пошла", listOf(CapabilityId("a")), resolver.performed)
        val done = pcTransport.sent.last()
        assertEquals(
            com.point.core.flow.PcResultFields.DONE,
            done[com.point.core.flow.PcResultFields.OUTCOME],
        )
        assertEquals("результат ушёл не к тому объекту", "obj-at-home", done[com.point.core.flow.PcExecFields.HOME])
    }

    /**
     * Сказанное «нет» — тоже ответ, и его ждут на том конце (#1269).
     *
     * Отказ гас там, где его произнесли: на компьютере навсегда оставалось «ждёт вашего
     * ответа на телефоне», и человек там ждал ответа, которого уже не будет.
     */
    @Test fun `сказанное «нет» доезжает до компьютера`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc", "Компьютер", "http://pc")
        pcTransport.outbox = listOf(asksPc())
        val vm = vm(cloud = setOf(CapabilityId("a")))
        vm.pullFromPc(); advanceUntilIdle()

        vm.declineCloud(); advanceUntilIdle()

        assertTrue("объект ушёл наружу после отказа", resolver.performed.isEmpty())
        assertEquals("компьютер не узнал об отказе — там ждут ответа вечно", 2, pcTransport.sent.size)
        val last = pcTransport.sent.last()
        assertEquals(
            com.point.core.flow.PcResultFields.FAILED,
            last[com.point.core.flow.PcResultFields.OUTCOME],
        )
        assertEquals(
            com.point.core.flow.CONSENT_DECLINED_TEXT,
            last[com.point.core.flow.PcResultFields.DETAIL],
        )
    }

    /**
     * Две облачные просьбы в одной пачке — обе целы (#1269).
     *
     * Вопрос на экране один, и второй затирал первый: продолжение первой просьбы пропадало
     * вместе с лямбдой, а из очереди компьютера подтверждались обе. Первая не выполнялась
     * никогда, повторить её с компьютера было нечем, и там навсегда висело «ждёт ответа».
     */
    @Test fun `вторая облачная просьба не съедает первую`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc", "Компьютер", "http://pc")
        pcTransport.outbox = listOf(asksPc(), asksPc(id = 2, request = "r-2", home = "obj-второй"))
        val vm = vm(cloud = setOf(CapabilityId("a")))

        vm.pullFromPc(); advanceUntilIdle()

        assertEquals("просьба ушла из очереди компьютера, а сделана не была", listOf(1), pcTransport.acked)
        assertEquals("неразобранная просьба потерялась — забрать её нечем", 1, vm.fromPcCount.value)

        vm.confirmCloud(); advanceUntilIdle()

        assertEquals("«да» сделало не ту работу, о которой спрашивали", listOf(CapabilityId("a")), resolver.performed)
        val home = com.point.core.flow.PcExecFields.HOME
        assertEquals("результат уехал не к тому объекту", "obj-at-home", pcTransport.sent.last()[home])
    }

    /**
     * Вопрос об отправке называет, о чём он (#1269).
     *
     * Экран согласия показывается вместо объекта, а по стуку компьютера человек приходит к
     * нему с другого экрана: без имени работы и имени вещи он решает судьбу того, чего не
     * выбирал и не видит. Пояснение клалось в сообщение — а сообщение этим же экраном и
     * подменялось.
     */
    @Test fun `вопрос об отправке называет работу и объект`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc", "Компьютер", "http://pc")
        pcTransport.outbox = listOf(asksPc())
        val vm = vm(cloud = setOf(CapabilityId("a")))

        vm.pullFromPc(); advanceUntilIdle()

        val about = vm.ui.value.cloudAbout
        assertTrue("вопрос не назвал работу: «$about»", about.contains("Убрать фон"))
        assertTrue("вопрос не назвал объект: «$about»", about.contains("накладная.jpg"))
    }

    /**
     * Компьютер узнаёт «ждёт» раньше, чем вопрос встаёт человеку под палец (#1269).
     *
     * Отправка — сетевой круг, и на нём этот шов спит. Пока он спал, вопрос уже стоял на
     * экране: человек говорил «да», работа делалась, «готово» уезжало вторым письмом — и
     * стоило «ждёт» доехать последним, на компьютере навсегда оставалось «Ждёт вашего
     * ответа на телефоне» поверх сделанной работы (`recordStep` законченный шаг не трогает).
     * Порядок писем на проводе телефон не выбирает — он выбирает, когда дать ответить.
     */
    @Test fun `компьютер узнаёт «ждёт» раньше, чем вопрос встаёт под палец`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc", "Компьютер", "http://pc")
        pcTransport.outbox = listOf(asksPc())
        val vm = vm(cloud = setOf(CapabilityId("a")))
        var askedWhileTelling: Boolean? = null
        pcTransport.atSend = { meta ->
            if (meta[com.point.core.flow.PcResultFields.OUTCOME] == com.point.core.flow.PcResultFields.AWAITING) {
                askedWhileTelling = vm.ui.value.cloudConsent
            }
        }

        vm.pullFromPc(); advanceUntilIdle()

        assertEquals(
            "компьютер не узнал «ждёт» вовсе",
            com.point.core.flow.PcResultFields.AWAITING,
            pcTransport.sent.single()[com.point.core.flow.PcResultFields.OUTCOME],
        )
        assertEquals(
            "вопрос стоял под пальцем, пока «ждёт» было в пути — сказанное «да» обгонит его",
            false,
            askedWhileTelling,
        )
    }

    /**
     * Недоехавший отказ не выдаётся за доставленный (#1269).
     *
     * Транспорт исключений не бросает: выключенный компьютер приезжает обычным значением
     * `Unreachable`. Прежде здесь спрашивали «не упало ли», слышали «дошло» всегда — и
     * сказанное «нет» пропадало молча, а на компьютере оставалось вечное «ждёт ответа».
     */
    @Test fun `недоехавший отказ не выдаётся за доставленный`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc", "Компьютер", "http://pc")
        pcTransport.outbox = listOf(asksPc())
        val vm = vm(cloud = setOf(CapabilityId("a")))
        vm.pullFromPc(); advanceUntilIdle()
        pcTransport.outcome = com.point.core.flow.PcSendOutcome.Unreachable(
            "спит",
            com.point.core.flow.PcUnreachable.PC_ASLEEP,
        )

        vm.declineCloud(); advanceUntilIdle()

        val said = vm.ui.value.message.orEmpty()
        assertEquals(
            "отказ не доехал, а человеку это выдано не за провал — он уверен, что компьютер знает",
            Outcome.FAILED,
            vm.ui.value.messageOutcome,
        )
        assertTrue("не сказано, о какой работе речь-$said", said.contains("Убрать фон"))
    }

    /**
     * Недоехавший результат тоже не выдаётся за сделанное (#1269).
     *
     * «Сделано для компьютера» про письмо, которое никуда не ушло, посылает человека
     * искать результат там, где его нет.
     */
    @Test fun `недоехавший результат для компьютера не выдаётся за сделанное`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc", "Компьютер", "http://pc")
        pcTransport.outbox = listOf(asksPc())
        pcTransport.outcome = com.point.core.flow.PcSendOutcome.Unreachable(
            "спит",
            com.point.core.flow.PcUnreachable.PC_ASLEEP,
        )
        val vm = vm()

        vm.pullFromPc(); advanceUntilIdle()

        val said = vm.ui.value.message.orEmpty()
        assertEquals(
            "результат не доехал, а человеку сказано «сделано» — он пойдёт искать его на компьютере",
            Outcome.FAILED,
            vm.ui.value.messageOutcome,
        )
        assertTrue("не сказано, о какой работе речь-$said", said.contains("Убрать фон"))
    }

    /**
     * Лежащее на сервере письмо — доехало (#672, #1269).
     *
     * Выключенный компьютер — обычное дело: письмо ждёт его на сервере и будет прочитано.
     * Назвать это «не доехало» значило бы пугать человека на самом частом пути.
     */
    @Test fun `письмо, ждущее компьютер на сервере, считается доехавшим`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc", "Компьютер", "http://pc")
        pcTransport.outbox = listOf(asksPc())
        pcTransport.outcome = com.point.core.flow.PcSendOutcome.Parked
        val vm = vm()

        vm.pullFromPc(); advanceUntilIdle()

        assertEquals(
            "письмо ждёт компьютер на сервере, а человеку сказано «не доехало» — он отправит заново",
            Outcome.DONE,
            vm.ui.value.messageOutcome,
        )
    }

    /** Письмо компьютера с просьбой — такое же, каким его шлёт настоящий (`queueForPhone`). */
    private fun asksPc(
        id: Int = 1,
        request: String = "r-1",
        home: String = "obj-at-home",
    ) = com.point.core.flow.PcOutboxEntry(
        id,
        mapOf(
            "name" to "накладная.jpg",
            "mime" to "image/jpeg",
            com.point.core.flow.PcExecFields.ACTION to "a",
            com.point.core.flow.PcExecFields.LABEL to "Убрать фон",
            com.point.core.flow.PcExecFields.REQUEST to request,
            com.point.core.flow.PcExecFields.HOME to home,
        ),
    )

    /** Исполнитель-сосед, каким его заводит телефон: просьба уезжает на компьютер транспортом. */
    private fun neighbour(action: String = "pc-save-as", label: String = "Сохранить на компьютере") =
        com.point.executors.RemotePcRealizer(
            com.point.core.flow.PcRemoteAction(action, label), pcLinks, pcTransport,
        )

    /** Запись-исход, какой её кладёт компьютер: чей объект, как просьба звалась, чем кончилась. */
    private fun outcomeEntry(
        id: Int,
        outcome: com.point.core.flow.PcActionOutcome,
        home: String = "in",
        label: String = "Сохранить на компьютере",
        extra: Map<String, String> = emptyMap(),
    ) = com.point.core.flow.PcOutboxEntry(
        id,
        mapOf(
            com.point.core.flow.PcExecFields.HOME to home,
            com.point.core.flow.PcExecFields.LABEL to label,
        ) + com.point.core.flow.PcResultFields.of(outcome) + extra,
    )

    /**
     * Отмена у диалога «Сохранить в…» на компьютере не доезжала до телефона (#1073, живой
     * прогон 17–18.08): «Компьютер ещё работает — готовое появится…» висело навсегда.
     * Решение владельца: любой исход просьбы соседу возвращается и гасит обещание тихо —
     * отмена человека не ошибка. Телефон сам заглядывает в очередь, пока слово стоит.
     */
    @Test fun `поздняя отмена на компьютере гасит слово «ещё работает» тихо, а понятое ложится в объект`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        val stillWorking = com.point.core.flow.PC_STILL_WORKING
        pcTransport.outcome = com.point.core.flow.PcSendOutcome.Sent(
            action = com.point.core.flow.PcActionOutcome.Done(stillWorking),
        )
        resolver.realizer = neighbour()
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "pc-do:pc-save-as", title = "Сохранить на компьютере"))
        dispatcher.scheduler.advanceTimeBy(1_000); dispatcher.scheduler.runCurrent()
        assertEquals(stillWorking, vm.ui.value.message)

        // Человек у компьютера закрыл диалог уже после ответа телефону: исход приходит позже.
        pcTransport.outbox = listOf(
            outcomeEntry(
                1, com.point.core.flow.PcActionOutcome.Done(com.point.core.flow.PC_CANCELLED),
                extra = mapOf(com.point.core.flow.PcResultFields.UNDERSTOOD + "entity.phone" to "+380671234567"),
            ),
        )
        dispatcher.scheduler.advanceTimeBy(6_000); advanceUntilIdle()

        assertNull("обещание погашено", vm.ui.value.message)
        assertEquals(Outcome.NONE, vm.ui.value.messageOutcome)
        assertEquals("исход подтверждён компьютеру — второй раз его не привезут", listOf(1), pcTransport.acked)
        assertEquals("исход без объекта — не вещь для списка «с компьютера»", 0, vm.fromPcCount.value)
        assertEquals("понятое компьютером легло в исходник", "+380671234567", vm.ui.value.frame?.obj?.metadata?.get("entity.phone"))
        assertEquals("объект остаётся перед человеком", ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
    }

    /**
     * Отказ соседа не исчезает в молчаливой цепочке — и приходит к своему объекту, назвав
     * просьбу: человек нажимал её минуты назад, и голая красная строка над объектом ему
     * ничего не объясняет. Имя просьбы кладёт компьютер — то самое, что человек нажал.
     */
    @Test fun `поздний отказ компьютера доезжает к своему объекту причиной и называет просьбу`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        val refusal = "на компьютере нет принтера по умолчанию"
        pcTransport.outbox = listOf(
            outcomeEntry(3, com.point.core.flow.PcActionOutcome.Failed(refusal), label = "Напечатать на компьютере"),
        )
        val vm = vm()

        vm.onShared("uri", "image/png"); advanceUntilIdle()

        assertEquals("отказ не говорит, к чему относится", "Напечатать на компьютере — $refusal", vm.ui.value.message)
        assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)
        assertEquals("исход доехал — вот теперь он подтверждён", listOf(3), pcTransport.acked)
        assertEquals("исход без объекта — не вещь для списка «с компьютера»", 0, vm.fromPcCount.value)
    }

    /**
     * Расшифровка на компьютере дольше бюджета ответа приходит исходом из очереди (#1097).
     * Текст передаётся значением, и здесь он снова становится знанием этой записи: файл на
     * этом телефоне и признак «текст есть».
     *
     * Прежде исход из очереди клал полученное как есть, и текст оставался полем протокола: у
     * человека блок «Текст» не появлялся, а вопрос рядом стоял закрытым — второй раз
     * расшифровать ему уже не предлагали (CLAUDE.md, «Продолжение на компьютере»).
     */
    @Test fun `текст из очереди компьютера становится текстом самой записи`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        val heard = "Встречаемся в четверг"
        pcTransport.outbox = listOf(
            outcomeEntry(
                7, com.point.core.flow.PcActionOutcome.Done(null), label = "Расшифровать",
                extra = mapOf(
                    com.point.core.flow.PcResultFields.UNDERSTOOD + com.point.core.flow.META_READ_TEXT to heard,
                    com.point.core.flow.PcResultFields.UNDERSTOOD +
                        com.point.core.flow.investigationKey(com.point.core.flow.KnownCapabilities.TRANSCRIBE) to
                        com.point.core.flow.InvestigationState.FOUND.wire,
                ),
            ),
        )
        val vm = vm()

        vm.onShared("uri", "audio/ogg"); advanceUntilIdle()

        val obj = vm.ui.value.frame?.obj
        val ref = obj?.metadata?.get(com.point.core.flow.META_OCR_TEXT_REF)
        assertNotNull("текст с компьютера не лёг файлом этого телефона: ${obj?.metadata}", ref)
        assertEquals("у записи оказался не тот текст", heard, java.io.File(ref!!).readText())
        assertTrue("у записи не появилось признака «текст есть»", obj.state.has(Feature.HAS_TEXT))
        assertNull("поле протокола осталось знанием объекта", obj.metadata[com.point.core.flow.META_READ_TEXT])
        assertEquals(
            "вопрос расшифровки не получен закрытым",
            com.point.core.flow.InvestigationState.FOUND,
            com.point.core.flow.investigationStateOf(obj.metadata, com.point.core.flow.KnownCapabilities.TRANSCRIBE),
        )
    }

    /**
     * Человек остаётся в своём контексте (PC4): отказ по объекту A не всплывает поверх
     * объекта B и поверх главного экрана, где объекта нет вовсе, — он ждёт своего объекта.
     */
    @Test fun `отказ по чужому объекту не всплывает поверх экрана без него`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = listOf(
            outcomeEntry(5, com.point.core.flow.PcActionOutcome.Failed("сервис не ответил"), home = "другой-объект"),
        )
        val vm = vm()

        vm.loadRecent(); advanceUntilIdle()

        assertNull("отказ по чужому объекту встал красной строкой поверх главного экрана", vm.ui.value.message)
        assertTrue("отказ подтверждён компьютеру, так и не доехав до своего объекта", pcTransport.acked.isEmpty())
    }

    /**
     * Исход приезжает, когда его объекта перед человеком нет (#1073, адверсарное ревью): у
     * главного экрана свой разбор с пустым стеком, и подтверждённый там исход уносил бы с
     * собой понятое компьютером — знание и запись пропадали бы разом и навсегда (PC2).
     * Запись ждёт в очереди компьютера и доезжает входом в свой объект.
     */
    @Test fun `исход без своего объекта на экране ждёт в очереди и доезжает входом в объект`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = listOf(
            outcomeEntry(
                7, com.point.core.flow.PcActionOutcome.Done(com.point.core.flow.PC_CANCELLED),
                extra = mapOf(com.point.core.flow.PcResultFields.UNDERSTOOD + "entity.phone" to "+380671234567"),
            ),
        )
        val vm = vm()

        vm.loadRecent(); advanceUntilIdle()

        assertTrue("исход подтверждён там, где его объекта нет", pcTransport.acked.isEmpty())
        assertNull("исход чужого объекта заговорил поверх главного экрана", vm.ui.value.message)

        vm.onShared("uri", "image/png"); advanceUntilIdle()

        assertEquals("исход не доехал входом в свой объект", listOf(7), pcTransport.acked)
        assertEquals(
            "понятое компьютером потеряно при переносе",
            "+380671234567", vm.ui.value.frame?.obj?.metadata?.get("entity.phone"),
        )
    }

    /** Исход в очереди не мешает забрать вещи: с него нечего скачивать, и забор не падает. */
    @Test fun `забор с компьютера берёт вещи и не спотыкается об исход без объекта`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = listOf(
            outcomeEntry(1, com.point.core.flow.PcActionOutcome.Done(com.point.core.flow.PC_CANCELLED), home = "другой-объект"),
            com.point.core.flow.PcOutboxEntry(2, mapOf("name" to "чек.jpg", "mime" to "image/jpeg")),
        )
        val vm = vm()

        vm.pullFromPc(); advanceUntilIdle()

        assertEquals(ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
        assertEquals("забирается вещь, а исход не скачивается", listOf(2), pcTransport.acked)
        assertEquals(0, vm.fromPcCount.value)
        assertTrue(vm.ui.value.messageOutcome != Outcome.FAILED)
    }

    /**
     * Настоящее сохранение доезжает словами (#1073, адверсарное ревью): системный диалог
     * «Сохранить в:» перешагивает срок срочного ответа обычно, а не изредка — человек
     * двадцать секунд выбирал папку, сохранил, а телефон молчал. Один и тот же тап давал
     * разный продукт по секундомеру: успел компьютер — человек знает, где лежит файл (PC3),
     * не успел — не знает ничего, и отличить сохранение от отмены нечем.
     */
    @Test fun `поздний исход сохранения называет человеку место файла, а не молчит`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outcome = com.point.core.flow.PcSendOutcome.Sent(
            action = com.point.core.flow.PcActionOutcome.Done(com.point.core.flow.PC_STILL_WORKING),
        )
        resolver.realizer = neighbour()
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "pc-do:pc-save-as", title = "Сохранить на компьютере"))
        dispatcher.scheduler.advanceTimeBy(1_000); dispatcher.scheduler.runCurrent()
        assertEquals(com.point.core.flow.PC_STILL_WORKING, vm.ui.value.message)

        // Человек выбрал папку и сохранил — компьютер называет место, куда лёг файл.
        val saved = "Сохранено: C:/Users/User/Документы/акт.docx"
        pcTransport.outbox = listOf(outcomeEntry(2, com.point.core.flow.PcActionOutcome.Done(saved)))
        dispatcher.scheduler.advanceTimeBy(6_000); advanceUntilIdle()

        assertEquals(
            "человек не знает, где искать сохранённый файл",
            "Сохранить на компьютере — $saved", vm.ui.value.message,
        )
        assertEquals(Outcome.DONE, vm.ui.value.messageOutcome)
        assertEquals("исход подтверждён компьютеру — второй раз его не привезут", listOf(2), pcTransport.acked)
        assertEquals("исход без объекта — не вещь для списка «с компьютера»", 0, vm.fromPcCount.value)
    }

    /**
     * Одна несъехавшая вещь держала весь забор (#1456, живой прогон 21.10): в очереди
     * компьютера лежал APK на 230 МБ, письмо с ним не доезжало, и забор отменялся целиком —
     * скачанное не открывалось и не подтверждалось, телефон раз за разом тянул те же вещи,
     * а очередь только росла. Теперь доехавшее открывается и уходит из очереди, а
     * несъехавшее остаётся и называется по имени.
     */
    @Test fun `несъехавшая вещь не держит забор остальных`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = listOf(
            com.point.core.flow.PcOutboxEntry(1, mapOf("name" to "чек.jpg", "mime" to "image/jpeg")),
            com.point.core.flow.PcOutboxEntry(5, mapOf("name" to "app-debug.apk", "mime" to "application/octet-stream")),
        )
        pcTransport.failingDownloads = setOf(5)
        val vm = vm()

        vm.pullFromPc(); advanceUntilIdle()

        assertEquals("доехавшая вещь не открылась", ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
        assertEquals("доехавшая вещь не ушла из очереди — её привезут снова", listOf(1), pcTransport.acked)
        assertEquals("несъехавшая вещь потерялась из списка", 1, vm.fromPcCount.value)
    }

    /**
     * Плашка «с компьютера» оставалась после забора (#1458, живой прогон 21.10): вход в
     * забранный объект сам спрашивал очередь компьютера, и спрашивал раньше, чем туда
     * доходили «забрал». Ответ приходил позже итогового счёта забора и снова говорил «4».
     */
    @Test fun `после забора список «с компьютера» пуст, даже когда разговор с компьютером медленный`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = (1..4).map { id ->
            com.point.core.flow.PcOutboxEntry(id, mapOf("name" to "чек-$id.jpg", "mime" to "image/jpeg"))
        }
        pcTransport.ackDelayMs = 300
        pcTransport.fetchDelayMs = 2_000
        val vm = vm()

        vm.pullFromPc(); advanceUntilIdle()

        assertEquals("забранное не ушло из очереди", listOf(1, 2, 3, 4), pcTransport.acked)
        assertEquals("плашка снова считает уже забранное", 0, vm.fromPcCount.value)
    }

    /** Если не доехало ничего, срыв называет вещь, а не безликий «объект». */
    @Test fun `срыв забора называет несъехавшую вещь`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = listOf(
            com.point.core.flow.PcOutboxEntry(5, mapOf("name" to "app-debug.apk", "mime" to "application/octet-stream")),
        )
        pcTransport.failingDownloads = setOf(5)
        val vm = vm()

        vm.pullFromPc(); advanceUntilIdle()

        assertTrue("срыв не назвал вещь: ${vm.ui.value.message}", vm.ui.value.message.orEmpty().contains("app-debug.apk"))
        assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)
        assertTrue(pcTransport.acked.isEmpty())
    }

    /** Готовая вещь долгой просьбы, какой её кладёт компьютер (#1416): дом, название, родословная. */
    private fun resultEntry(id: Int, home: String = "in", name: String = "slides.pdf") = com.point.core.flow.PcOutboxEntry(
        id,
        mapOf(
            "name" to name,
            "mime" to "application/pdf",
            com.point.core.flow.PcExecFields.HOME to home,
            com.point.core.flow.PcExecFields.LABEL to "В PDF",
            com.point.core.flow.PcExecFields.OF to home,
            com.point.core.flow.PcExecFields.CREATOR to "pdf",
            com.point.core.flow.PcExecFields.BY to "pc",
        ),
    )

    /**
     * Готовый файл долгой просьбы не возвращался к ней (#1416, живая охота 03.09): телефон
     * десять раз видел его в очереди, а объект сказал «пока не ответил», и файл остался в
     * общем списке «с компьютера». Он приходит тем же, чем пришёл бы срочный ответ: находкой
     * рядом с исходником и словом «готово» с именем файла.
     */
    @Test fun `готовый файл долгой просьбы возвращается к своему объекту, а не в список «с компьютера»`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outcome = com.point.core.flow.PcSendOutcome.Sent(
            action = com.point.core.flow.PcActionOutcome.Done(com.point.core.flow.PC_STILL_WORKING),
        )
        resolver.realizer = neighbour(action = "pdf", label = "В PDF")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "pc-do:pdf", title = "В PDF"))
        dispatcher.scheduler.advanceTimeBy(1_000); dispatcher.scheduler.runCurrent()
        assertEquals(com.point.core.flow.PC_STILL_WORKING, vm.ui.value.message)

        pcTransport.outbox = listOf(resultEntry(4))
        dispatcher.scheduler.advanceTimeBy(6_000); advanceUntilIdle()

        val said = vm.ui.value.message.orEmpty()
        assertTrue("объект не назвал ни просьбу, ни готовый файл: $said", "В PDF" in said && "slides.pdf" in said)
        assertEquals(Outcome.DONE, vm.ui.value.messageOutcome)
        assertEquals("вещь доехала — вот теперь она подтверждена", listOf(4), pcTransport.acked)
        assertEquals("вещь просьбы осталась в общем списке «с компьютера»", 0, vm.fromPcCount.value)
        val frame = vm.ui.value.frame!!
        assertEquals("человек остаётся на исходнике", "in", frame.obj.id)
        val made = frame.found.singleOrNull { it.metadata["name"] == "slides.pdf" }
        assertNotNull("готовый файл не встал рядом с исходником: ${frame.found}", made)
        assertTrue(
            "файл не связан с объектом, из которого сделан",
            frame.relations.any { it.fromId == made!!.id && it.toId == "in" },
        )
        assertEquals("родословная потеряна", listOf("in"), made!!.sourceObjects)

        // Сторож своё отработал: «пока не ответил» не говорится, когда ответ уже дома.
        dispatcher.scheduler.advanceTimeBy(120_000); advanceUntilIdle()
        assertNotEquals(com.point.core.flow.PC_NO_ANSWER_YET, vm.ui.value.message)
    }

    /** Готовое по чужому объекту не всплывает поверх экрана без него и ждёт в списке (#1416, PC4). */
    @Test fun `готовый файл чужой просьбы не садится к другому объекту и остаётся в списке`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = listOf(resultEntry(4, home = "другой-объект"))
        val vm = vm()

        vm.onShared("uri", "image/png"); advanceUntilIdle()

        assertTrue("чужая вещь подтверждена — и пропала из очереди", pcTransport.acked.isEmpty())
        assertTrue("чужая вещь села находкой к этому объекту", vm.ui.value.frame!!.found.none { it.metadata["name"] == "slides.pdf" })
        assertEquals("вещь пропала из списка «с компьютера»", 1, vm.fromPcCount.value)
    }

    /**
     * Ждать позднего исхода стоит у того ответа, который сам говорит, что работа не кончилась
     * (#1073, адверсарное ревью). Признак на исполнителе целиком заставлял телефон целую
     * минуту стучаться в очередь реле — двенадцать запросов — и после законченного
     * «Скопировано в буфер компьютера», у которого продолжения не будет никогда.
     */
    @Test fun `законченный ответ соседа не заставляет телефон стучаться в очередь`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outcome = com.point.core.flow.PcSendOutcome.Sent(
            action = com.point.core.flow.PcActionOutcome.Done("Скопировано в буфер компьютера"),
        )
        resolver.realizer = neighbour(action = "pc-clipboard", label = "В буфер компьютера")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val knocks = pcTransport.outboxFetches

        vm.onBubble(bubble(id = "pc-do:pc-clipboard", title = "В буфер компьютера"))
        dispatcher.scheduler.advanceTimeBy(60_000); advanceUntilIdle()

        assertEquals(
            "телефон стучится в очередь по действию, которое уже кончилось",
            knocks, pcTransport.outboxFetches,
        )
    }

    /** Просьба соседу отправлена, сосед ответил «ещё работает» — и телефон ждёт исхода. */
    private fun kotlinx.coroutines.test.TestScope.askedNeighbourToSave(): FlowViewModel {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outcome = com.point.core.flow.PcSendOutcome.Sent(
            action = com.point.core.flow.PcActionOutcome.Done(com.point.core.flow.PC_STILL_WORKING),
        )
        resolver.realizer = neighbour()
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "pc-do:pc-save-as", title = "Сохранить на компьютере"))
        dispatcher.scheduler.advanceTimeBy(1_000); dispatcher.scheduler.runCurrent()
        assertEquals(com.point.core.flow.PC_STILL_WORKING, vm.ui.value.message)
        return vm
    }

    /**
     * Человек ушёл к компьютеру и вернулся к телефону (#1073, второе адверсарное ревью):
     * системное окно «Сохранить в:» он держал открытым дольше, чем телефон сторожил очередь.
     * Сторож кончался молча, а обещание за соседа оставалось на экране навсегда: пока объект
     * открыт, в очередь не смотрит больше никто — ни главный экран, ни возврат в Point, — и
     * человеку нечем было отличить сохранение от отмены, не выйдя из объекта и не войдя снова.
     */
    @Test fun `исход после сторожа доезжает возвратом человека в Point и называет место файла`() = runTest(dispatcher) {
        val vm = askedNeighbourToSave()

        // Полторы минуты у компьютера: человек выбирает папку, сторож телефона кончается.
        dispatcher.scheduler.advanceTimeBy(90_000); advanceUntilIdle()
        assertNotEquals(
            "обещание за соседа пережило сторожа и обещает дальше",
            com.point.core.flow.PC_STILL_WORKING, vm.ui.value.message,
        )

        // Человек сохранил файл и взял телефон в руки.
        val saved = "Сохранено: C:/Users/User/Документы/акт.docx"
        pcTransport.outbox = listOf(outcomeEntry(2, com.point.core.flow.PcActionOutcome.Done(saved)))
        vm.returnedToPoint(); advanceUntilIdle()

        assertEquals(
            "человек так и не узнал, где искать сохранённый файл",
            "Сохранить на компьютере — $saved", vm.ui.value.message,
        )
        assertEquals(Outcome.DONE, vm.ui.value.messageOutcome)
        assertEquals("исход подтверждён компьютеру — второй раз его не привезут", listOf(2), pcTransport.acked)
    }

    /**
     * Слово, которым телефон сменяет обещание соседа, — такое же слово ожидания (#1073): оно
     * тоже гаснет отменой человека и тоже тихо. Иначе вечная строка возвращалась бы на экран
     * другими словами.
     */
    @Test fun `поздняя отмена гасит и своё слово телефона, не только обещание соседа`() = runTest(dispatcher) {
        val vm = askedNeighbourToSave()
        dispatcher.scheduler.advanceTimeBy(90_000); advanceUntilIdle()
        assertNotNull("телефону нечего сказать про начатую просьбу", vm.ui.value.message)

        pcTransport.outbox = listOf(
            outcomeEntry(4, com.point.core.flow.PcActionOutcome.Done(com.point.core.flow.PC_CANCELLED)),
        )
        vm.returnedToPoint(); advanceUntilIdle()

        assertNull("отмена человека оставила на экране слово ожидания", vm.ui.value.message)
        assertEquals(Outcome.NONE, vm.ui.value.messageOutcome)
        assertEquals(listOf(4), pcTransport.acked)
    }

    @Test fun `назад с экрана входа возвращает в Point, а не закрывает его`() = runTest(dispatcher) {

        val vm = vm(account = FakeAccountStore(null), accountClient = CountingSignInClient(readyAfter = Int.MAX_VALUE))
        vm.signIn(); dispatcher.scheduler.advanceTimeBy(5_000)
        assertNotNull("дверь входа обязана быть на экране", vm.ui.value.signIn)

        val handled = vm.onBack()

        assertTrue("«назад» обязан быть обработан, а не уйти системе", handled)
        assertNull("экран входа закрылся", vm.ui.value.signIn)
    }

    @Test fun `открытие из истории стирает копию прошлого объекта`() = runTest(dispatcher) {
        history.opened = PointObject("old", "image/png", ScratchRef("/old"), ObjectState(ObjectKind.IMAGE))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val beforeOpen = store.clearedTimes

        vm.openFromHistory(entry("h")); advanceUntilIdle()

        assertTrue("копия прошлого объекта обязана быть стёрта", store.clearedTimes > beforeOpen)
        assertEquals("old", vm.ui.value.frame?.obj?.id)
    }

    private fun entry(id: String) =
        HistoryEntry(id, "image/png", ObjectKind.IMAGE, "Фото", 0L, ScratchRef("/hist/$id"))

    @Test fun `onShared ingests, pushes a frame and records history`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png")
        advanceUntilIdle()

        val s = vm.ui.value
        assertEquals(ObjectKind.IMAGE, s.frame?.obj?.state?.kind)
        assertNull(s.busy)
        assertEquals(1, history.recorded.size)
    }

    @Test fun `имя от двери доезжает и до экрана, и до «Недавнего»`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "text/plain", name = "Пришлите договор до пятницы")
        advanceUntilIdle()

        assertEquals("Пришлите договор до пятницы", vm.ui.value.frame?.obj?.metadata?.get("name"))
        assertEquals("Пришлите договор до пятницы", history.recorded.single().metadata["name"])
    }

    @Test fun `дверь имени не дала — объект всё равно назван человечески`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png")
        advanceUntilIdle()

        val name = vm.ui.value.frame?.obj?.metadata?.get("name")
        assertNotNull("объект остался без имени — в «Недавнем» его не узнать", name)
        assertFalse(
            "имя осталось машинным: " + name,
            com.point.core.flow.looksMachineName(name),
        )
    }

    @Test fun `пример открывается как обычный объект`() = runTest(dispatcher) {
        val vm = vm()

        vm.openExample(exampleObject("com.point", 42))
        advanceUntilIdle()

        val frame = vm.ui.value.frame
        assertNotNull("тап по примеру не открыл ничего", frame)
        assertEquals("Визитка · пример", frame?.obj?.metadata?.get("name"))
        assertTrue("у примера нет обычных действий — значит это не объект", frame!!.bubbles.isNotEmpty())
        assertEquals("«Недавнее» обязано помнить пример, как любой объект", 1, history.recorded.size)
        assertNull(vm.ui.value.busy)
    }

    @Test fun `пример проходит обычную уборку`() = runTest(dispatcher) {
        val vm = vm()
        vm.openExample(exampleObject("com.point", 42))
        advanceUntilIdle()
        val before = store.clearedTimes

        vm.endFlow()
        advanceUntilIdle()

        assertTrue("копия примера осталась лежать на диске", store.clearedTimes > before)
        assertNull(vm.ui.value.frame)
    }

    @Test fun `адрес примера ведёт в ресурсы самого приложения`() {
        val example = exampleObject("com.point", 42)

        assertEquals("android.resource://com.point/42", example.uri)
        assertEquals("image/jpeg", example.mime)
    }

    @Test fun `onShared surfaces an ingest failure and pushes no frame`() = runTest(dispatcher) {
        store.failIngest = true
        val vm = vm()
        vm.onShared("uri", "image/png")
        advanceUntilIdle()

        val s = vm.ui.value
        assertNull(s.frame)
        assertNull(s.busy)
        assertTrue(s.message?.contains("Не удалось открыть") == true)

        assertEquals(Outcome.FAILED, s.messageOutcome)

        assertEquals("Попробуйте поделиться объектом в Point ещё раз", shareAgainHint(s.messageOutcome))
    }

    @Test fun `удача после отказа не наследует знак отказа`() = runTest(dispatcher) {
        resolver.throwsOnPerform = IllegalStateException("scratch-файл исчез")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()
        assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)

        resolver.throwsOnPerform = null
        resolver.result = ActionResult.Done("Готово")
        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals(Outcome.DONE, vm.ui.value.messageOutcome)
    }

    @Test fun `вход спрашивает имя у системы, а не ждёт копии`() = runTest(dispatcher) {
        store.systemName = "договор.pdf"
        val vm = vm()

        vm.onShared("content://док", "application/pdf")
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("имя не спрошено до копии", 1, store.nameAsked)
        assertNotNull("объект не открылся", vm.ui.value.frame)
    }

    @Test fun `отменённый вход убирает недокопированное`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("content://большой", "application/zip")
        val clearedBefore = store.clearedTimes

        vm.cancelAction()
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue("scratch не убран после отмены входа", store.clearedTimes > clearedBefore)
    }

    @Test fun `отменённое человеком не выдаёт себя за сделанное`() = runTest(dispatcher) {
        resolver.holdMs = 10_000
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble())
        dispatcher.scheduler.advanceTimeBy(50)
        vm.cancelAction()
        advanceUntilIdle()

        assertEquals("Отменено", vm.ui.value.message)
        assertEquals(Outcome.NONE, vm.ui.value.messageOutcome)

        assertNull(shareAgainHint(vm.ui.value.messageOutcome))
    }

    @Test fun `кнопка отмены есть только там, где есть что отменять`() = runTest(dispatcher) {
        val vm = vm(slow = setOf(CapabilityId("a")))

        vm.onShared("uri", "image/png")
        assertTrue("экран ожидания поднят", showsBusyScreen(vm.ui.value))

        // #640: вход тоже отменяем — большой файл копируется секундами, и человек вправе
        // передумать, не убивая приложение.
        assertTrue("вход обязан быть отменяемым", showsCancel(vm.ui.value))
        advanceUntilIdle()

        resolver.holdMs = 1_000
        vm.onBubble(bubble(id = "a"))
        dispatcher.scheduler.advanceTimeBy(10)
        assertTrue(showsCancel(vm.ui.value))
    }

    /**
     * У действия есть предел (#1069): «Расшифровать» шло шестнадцать минут и не кончалось
     * ничем. Дальше предела — честный отказ операции, а не вечное «Идёт»; знание объекта
     * не трогается (ADR-0001 §9: Failure принадлежит операции).
     */
    /** Результат действия — объект человека: он должен находиться в «Недавнем» (#1057). */
    @Test fun `результат действия попадает в «Недавнее», а вход не задваивается`() = runTest(dispatcher) {
        resolver.result = ActionResult.Success(
            ResultObject(ObjectKind.IMAGE, "image/png", ScratchRef("/scan"), mapOf("op" to "scan")),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "scan", title = "Скан")); advanceUntilIdle()

        assertEquals("вход и результат — две записи", 2, history.recorded.size)
        assertEquals("/scan", history.recorded.last().uri.value)
    }

    @Test fun `действие дольше предела кончается честным отказом, а не вечным «Идёт»`() = runTest(dispatcher) {
        resolver.holdMs = 10 * 60 * 1000L
        resolver.uninterruptible = true
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.actionCeilingMs = 60_000
        vm.onBubble(bubble(id = "a", title = "Расшифровать")); advanceUntilIdle()

        assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)
        assertTrue(
            "отказ не назвал предел: ${vm.ui.value.message}",
            vm.ui.value.message.orEmpty().contains("не уложилось"),
        )
        assertNull("экран остался занят навсегда", vm.ui.value.busy)
    }

    @Test fun `отмена снимает идущую работу, а не законченную`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "a")); advanceUntilIdle()
        vm.endFlow(); advanceUntilIdle()
        history.opened = PointObject("hist", "image/png", ScratchRef("/hist"), ObjectState(ObjectKind.IMAGE))

        vm.openFromHistory(entry("h"))
        assertTrue("отсюда возвращаться есть куда — кнопка на месте", showsCancel(vm.ui.value))
        vm.cancelAction()
        advanceUntilIdle()

        assertNull("объект не открылся вопреки отмене", vm.ui.value.frame)
        assertNull("и «Отменено» не осталось висеть без объекта", vm.ui.value.message)
    }

    @Test fun `снятая работа не приземляется, даже если сама об отмене не знает`() = runTest(dispatcher) {
        resolver.result = ActionResult.Success(
            ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/out")),
        )
        resolver.holdMs = 1_000
        resolver.uninterruptible = true
        val vm = vm(slow = setOf(CapabilityId("a")))
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "a"))
        dispatcher.scheduler.advanceTimeBy(10)
        assertTrue("над идущей работой кнопка есть", showsCancel(vm.ui.value))
        vm.cancelAction()
        advanceUntilIdle()

        assertEquals("объект, доработанный после отмены, не приземлился", 1, vm.ui.value.path.size)
        assertEquals("Отменено", vm.ui.value.message)
    }

    @Test fun `отменённый поиск приложений не открывает выбор`() = runTest(dispatcher) {
        appLauncher.apps = listOf(AppTarget("Telegram", "org.tg", "org.tg.Main"))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "open-in"))
        assertTrue(showsCancel(vm.ui.value))
        vm.cancelAction()
        advanceUntilIdle()

        assertNull("выбор приложений не всплыл", vm.ui.value.appPicker)
        assertEquals("Отменено", vm.ui.value.message)
    }

    /**
     * Живой прогон #692: экран «Понять» без связи держался 11 минут, «Отменить» нажали трижды-
     * и ничего. На телефоне работа начинается прямо в потоке нажатия, поэтому шаг, начатый
     * внутри подготовки, успевал увести отслеживание на себя, а конец подготовки стирал его.
     * Экран оставался занят, а отменять было нечего.
     */
    @Test fun `экран занят — значит есть что отменять, даже если работа сменилась внутри`() {
        val onTap = UnconfinedTestDispatcher(dispatcher.scheduler)
        Dispatchers.setMain(onTap)
        runTest(onTap) {
            resolver.holdMs = 10_000
            val vm = vm(slow = setOf(CapabilityId("a")))
            vm.onShared("uri", "image/png"); advanceUntilIdle()

            vm.onBubble(bubble(id = "a"))
            assertTrue("экран ожидания с кнопкой отмены поднят", showsCancel(vm.ui.value))

            vm.cancelAction()
            advanceUntilIdle()

            assertNull("экран ожидания не ушёл по отказу", vm.ui.value.busy)
            assertEquals("Отменено", vm.ui.value.message)
            assertEquals("работа доехала до конца вопреки отказу", 1, vm.ui.value.path.size)
        }
    }

    @Test fun `отказ гасит и саму работу, а не только экран`() {
        val onTap = UnconfinedTestDispatcher(dispatcher.scheduler)
        Dispatchers.setMain(onTap)
        runTest(onTap) {
            resolver.result = ActionResult.Success(
                ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/out")),
            )
            resolver.holdMs = 10_000
            val vm = vm(slow = setOf(CapabilityId("a")))
            vm.onShared("uri", "image/png"); advanceUntilIdle()

            vm.onBubble(bubble(id = "a"))
            vm.cancelAction()
            advanceUntilIdle()

            assertEquals("снятая работа всё-таки приземлилась", 1, vm.ui.value.path.size)
            assertNull(vm.ui.value.busy)
        }
    }

    private fun alreadyAsked(id: String) = listOf(
        EnrichmentUpdate(
            emptySet(),
            com.point.core.flow.withInvestigation(
                emptyMap(),
                CapabilityId(id),
                com.point.core.flow.InvestigationState.FOUND,
            ),
            emptyList(),
        ),
    )

    @Test fun `уход с экрана посреди работы снимает её, а не бросает лететь в пустоту (#668)`() =
        runTest(dispatcher) {
            // Решение владельца: брошенное действие отменяется. Иначе облачный вызов долетает
            // и оплачивается уже после того, как человек ушёл, а исход не увидит никто.
            resolver.result = ActionResult.Success(
                ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/out")),
            )
            resolver.holdMs = 10_000
            resolver.uninterruptible = true
            val vm = vm(slow = setOf(CapabilityId("a")))
            vm.onShared("uri", "image/png"); advanceUntilIdle()

            vm.onBubble(bubble(id = "a"))
            dispatcher.scheduler.advanceTimeBy(10)
            assertTrue("работа идёт и отменяема", showsCancel(vm.ui.value))

            assertTrue("уход обязан быть обработан, а не улететь мимо", vm.onBack())
            advanceUntilIdle()

            assertNull("экран ожидания остался висеть после ухода", vm.ui.value.busy)
            assertEquals("брошенная работа всё-таки приземлилась", 1, vm.ui.value.path.size)
        }

    /**
     * Стражника повторного облака больше нет (#1176, решение владельца дословно): «если
     * повтор добавляет ценность, это не про yolo. а если нет то человек не будет 10 раз
     * тапать одно и то же. убери его вообще». Прежний #668 отменён: повторный тап — воля
     * человека, и она исполняется сразу.
     */
    @Test fun `повторное облачное действие идёт сразу — воля человека не переспрашивается`() =
        runTest(dispatcher) {
            enrichment.updates = alreadyAsked("a")
            val vm = vm(cloud = setOf(CapabilityId("a")))
            vm.onShared("uri", "image/png"); advanceUntilIdle()
            consent.granted = true

            vm.onBubble(bubble(id = "a")); advanceUntilIdle()

            assertNull("повтор снова упёрся в стражника", vm.ui.value.preview)
            assertTrue("повторный тап не дошёл до дела", CapabilityId("a") in resolver.performed)
        }

    @Test fun `первый раз облачное действие ничего не переспрашивает (#668)`() = runTest(dispatcher) {
        val vm = vm(cloud = setOf(CapabilityId("a")))
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        consent.granted = true

        vm.onBubble(bubble(id = "a")); advanceUntilIdle()

        assertNull("не спрашивали — не о чем и переспрашивать", vm.ui.value.preview)
        assertTrue(CapabilityId("a") in resolver.performed)
    }

    @Test fun `нечего отменять — нечего и объявлять отменённым`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "a")); advanceUntilIdle()

        vm.cancelAction()

        assertEquals("done", vm.ui.value.message)
    }

    @Test fun `сохранённый ключ AI — это удача, а не сорванный шаринг`() = runTest(dispatcher) {
        val vm = vm()

        vm.saveAiKey(com.point.core.flow.UserAiKey("openrouter", "sk-1")); advanceUntilIdle()

        val s = vm.ui.value
        assertNull(s.frame)
        assertEquals("Ключ сохранён", s.message)
        assertEquals(Outcome.DONE, s.messageOutcome)
        assertNull(shareAgainHint(s.messageOutcome))
    }

    @Test fun `сообщение без объекта убирается, а не запирает человека`() = runTest(dispatcher) {
        val vm = vm()

        vm.saveAiKey(com.point.core.flow.UserAiKey("openrouter", "sk-1")); advanceUntilIdle()
        assertEquals("Ключ сохранён", vm.ui.value.message)

        assertTrue("из состояния-сообщения нет выхода", vm.dismissMessage())
        assertNull(vm.ui.value.message)
        assertEquals(Outcome.NONE, vm.ui.value.messageOutcome)

        assertFalse(vm.dismissMessage())
    }

    @Test fun `недоступный объект из истории тоже отпускает человека`() = runTest(dispatcher) {
        history.opened = null
        val vm = vm()

        vm.openFromHistory(
            HistoryEntry("id", "text/plain", ObjectKind.TEXT, "имя", 0L, ScratchRef("/gone")),
        )
        advanceUntilIdle()

        assertEquals("Объект недоступен", vm.ui.value.message)
        assertTrue(vm.dismissMessage())
        assertNull(vm.ui.value.message)
    }

    @Test fun `сообщение над объектом не считается тупиком`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        assertFalse(vm.dismissMessage())
    }

    /**
     * Результат виден там, где человек его ждёт (P4): новый объект встаёт у исходника, как
     * найденное, а человек остаётся там, где нажал. Слова говорят, что и где готово (P7).
     */
    @Test fun `a Success step keeps the produced object beside its source and records usage`() = runTest(dispatcher) {
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/o")))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        val frame = vm.ui.value.frame!!
        assertEquals("человек остался у исходника", ObjectKind.IMAGE, frame.obj.state.kind)
        val made = vm.lastMade()
        assertEquals(ObjectKind.TEXT, made.state.kind)
        assertTrue(
            "исходник знает, что из него сделано",
            frame.relations.contains(
                com.point.core.model.Relation(made.id, com.point.core.model.RelationType.DERIVED_FROM, frame.obj.id),
            ),
        )
        assertEquals(com.point.core.flow.madeMessage(made), vm.ui.value.message)
        assertEquals(Outcome.DONE, vm.ui.value.messageOutcome)
        assertTrue(usage.recorded.contains(CapabilityId("a")))

        vm.enterMade(); advanceUntilIdle()
        assertEquals(ObjectKind.TEXT, vm.ui.value.frame?.obj?.state?.kind)
        assertEquals(
            "у результата — дорога назад к исходнику",
            "in",
            com.point.core.flow.madeFromOf(made.id, vm.ui.value.frame!!.found, vm.ui.value.frame!!.relations)?.id,
        )
    }

    /** Распаковать, разложить на страницы — действие открывает то, что лежало внутри. */
    @Test fun `a step that reveals the inside still opens it`() = runTest(dispatcher) {
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.COLLECTION, "inode/directory", ScratchRef("/in")))
        val vm = vm(own = listOf(com.point.core.flow.capabilities.ArchiveCapability()))
        vm.onShared("uri", "application/zip"); advanceUntilIdle()

        vm.onBubble(bubble(id = com.point.core.flow.capabilities.ArchiveCapability.ID.value, title = "Распаковать"))
        advanceUntilIdle()

        assertEquals(ObjectKind.COLLECTION, vm.ui.value.frame?.obj?.state?.kind)
    }

    @Test fun `a Done step shows its message and keeps the frame`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("Открываю…")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals("Открываю…", vm.ui.value.message)
        assertNull(vm.ui.value.busy)
        assertEquals(ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
    }

    /**
     * Вторая половина #1131: возврат из системного календаря без результата — отмена
     * человека, а не ошибка. Подпись шага гаснет молча: ни «не вышло», ни «отменено»
     * (линза «без оправданий», #1003).
     */
    @Test fun `возврат с чужого экрана без результата гасит подпись шага молча`() = runTest(dispatcher) {
        val event = com.point.core.flow.EventCapability()
        val handOff = "Открыл календарь — событие создаётся там"
        resolver.result = ActionResult.Done(handOff)
        val vm = vm(own = listOf(event))
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = event.id.value, title = event.label(ObjectState(ObjectKind.IMAGE))))
        advanceUntilIdle()
        assertEquals(handOff, vm.ui.value.message)

        vm.returnedToPoint()

        assertNull(vm.ui.value.message)
        assertEquals(Outcome.NONE, vm.ui.value.messageOutcome)
        assertEquals("объект остаётся перед человеком", ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
    }

    /**
     * Тот же шов у каждого действия этого класса (находка адверсарного аудита по #1131).
     *
     * Признак «шаг отдал человека системе» принадлежит действию (`CapabilityMeta.handsOff`),
     * а не списку id в этом экране: список знал календарь и визитку и не знал «Сохранить
     * контакт», который уводит в то же приложение контактов, — подпись «Открыл карточку
     * контакта» висела над объектом вечно, и погасить её человеку было нечем.
     */
    @Test fun `возврат гасит подпись у каждого действия, отдающего человека системе`() = runTest(dispatcher) {
        val handsOff = listOf(
            com.point.executors.SaveContactCapability(),
            com.point.executors.VCardCapability(),
            com.point.core.flow.MapCapability(),
            com.point.executors.CallCapability(),
            com.point.executors.SmsCapability(),
            com.point.core.flow.EmailCapability(),
            com.point.executors.OpenUrlCapability(),
            com.point.executors.OpenCapability(),
            com.point.executors.ShareCapability(),
            com.point.executors.ShareAllCapability(),
            com.point.executors.PhoneAppsCapability(),
            com.point.executors.AppCapability(
                com.point.core.flow.ChosenApp(ObjectKind.IMAGE, "com.example.viewer", "Main", "Viewer"),
            ),
        )

        for (cap in handsOff) {
            val said = "Открыл чужой экран: ${cap.id.value}"
            resolver.result = ActionResult.Done(said)
            val vm = vm(own = listOf(cap))
            vm.onShared("uri", "image/png"); advanceUntilIdle()
            vm.onBubble(bubble(id = cap.id.value, title = cap.label(ObjectState(ObjectKind.IMAGE))))
            advanceUntilIdle()
            assertEquals("подпись шага ${cap.id.value} не прозвучала", said, vm.ui.value.message)

            vm.returnedToPoint()

            assertNull("подпись шага ${cap.id.value} висит после возврата", vm.ui.value.message)
            assertEquals(Outcome.NONE, vm.ui.value.messageOutcome)
            assertNotNull("объект остаётся перед человеком", vm.ui.value.frame)
        }
    }

    /**
     * «Открыть другим приложением» уводит человека не своим шагом, а выбранным приложением
     * (#1131): список приложений — ещё экран Point, запуск — уже чужой. Подпись «Открываю в …»
     * висела над объектом и после возврата.
     */
    @Test fun `возврат гасит подпись выбранного приложения`() = runTest(dispatcher) {
        val viewer = AppTarget("Viewer", "com.example.viewer", "Main")
        appLauncher.apps = listOf(viewer)
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = OpenInCapability.ID.value)); advanceUntilIdle()
        vm.onPickApp(viewer); advanceUntilIdle()
        assertEquals(viewer, appLauncher.launched)
        assertNotNull("подпись ухода не прозвучала", vm.ui.value.message)

        vm.returnedToPoint()

        assertNull(vm.ui.value.message)
        assertEquals(Outcome.NONE, vm.ui.value.messageOutcome)
    }

    @Test fun `возврат не трогает подпись шага, который не уводил человека`() = runTest(dispatcher) {
        val word = "Готово"
        resolver.result = ActionResult.Done(word)
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()

        vm.returnedToPoint()

        assertEquals(word, vm.ui.value.message)
        assertEquals(Outcome.DONE, vm.ui.value.messageOutcome)
    }

    @Test fun `честный отказ календаря возвратом не гасится`() = runTest(dispatcher) {
        val event = com.point.core.flow.EventCapability()
        val refusal = "На этом устройстве нет календаря"
        resolver.result = ActionResult.Failure(refusal, recoverable = true)
        val vm = vm(own = listOf(event))
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = event.id.value, title = event.label(ObjectState(ObjectKind.IMAGE))))
        advanceUntilIdle()

        vm.returnedToPoint()

        assertEquals(refusal, vm.ui.value.message)
        assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)
    }

    @Test fun `a Failure step shows its reason, not a dead-end`() = runTest(dispatcher) {
        resolver.result = ActionResult.Failure("Не удалось распознать", recoverable = true)
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals("Не удалось распознать", vm.ui.value.message)
        assertNull(vm.ui.value.busy)
    }

    @Test fun `взорвавшийся реализатор доходит до человека сообщением, а не тишиной`() = runTest(dispatcher) {
        resolver.throwsOnPerform = IllegalStateException("scratch-файл исчез")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals("scratch-файл исчез", vm.ui.value.message)
        assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)
        assertNull("экран ожидания обязан уйти, иначе это «зависло»", vm.ui.value.busy)
    }

    @Test fun `пузырёк без реализатора отвечает отказом на языке человека, а не падением`() = runTest(dispatcher) {
        resolver.noRealizer = true
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)
        assertEquals(com.point.core.flow.NO_WAY_HERE_REASON, vm.ui.value.message)
        assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)
        assertNull(vm.ui.value.busy)
    }

    @Test fun `a previewed action shows the preview first, then confirm runs it`() = runTest(dispatcher) {
        resolver.previews = mapOf(CapabilityId("a") to Preview("Добавить в контакты", listOf("Иван")))
        resolver.result = ActionResult.Done("Открываю контакт…")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()
        assertEquals("Добавить в контакты", vm.ui.value.preview?.title)
        assertNull(vm.ui.value.message)

        vm.confirmPreview(); advanceUntilIdle()
        assertNull(vm.ui.value.preview)
        assertEquals("Открываю контакт…", vm.ui.value.message)
    }

    @Test fun `cancelling a preview runs nothing`() = runTest(dispatcher) {
        resolver.previews = mapOf(CapabilityId("a") to Preview("X"))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()
        vm.cancelPreview(); advanceUntilIdle()
        assertNull(vm.ui.value.preview)
        assertNull(vm.ui.value.message)
    }

    @Test fun `NeedsInput asks for input, then submit runs with that text`() = runTest(dispatcher) {
        resolver.result = ActionResult.NeedsInput("Введите язык")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()
        assertEquals("Введите язык", vm.ui.value.inputPrompt)

        resolver.result = ActionResult.Done("готово")
        vm.submitAmendment("русский"); advanceUntilIdle()

        assertEquals("русский", resolver.lastAmendment)
        assertNull(vm.ui.value.inputPrompt)
        assertEquals("готово", vm.ui.value.message)
    }

    @Test fun `interrupted question survives as a dismissal notice without phantom focus`() = runTest(dispatcher) {
        resolver.result = ActionResult.NeedsInput("What to find")
        enrichment.updates = listOf(EnrichmentUpdate(setOf(Feature.HAS_TEXT), emptyMap(), emptyList()))
        val first = vm()
        first.onShared("uri", "image/png"); advanceUntilIdle()
        first.onBubble(bubble()); advanceUntilIdle()
        val saved = snapshot.saved.last().last()
        assertTrue(saved.interruptedQuestion)
        assertTrue(Feature.HAS_TEXT in saved.features)
        assertNull(saved.focusIds)
        assertNull(saved.focusRegion)

        snapshot.frames = listOf(saved.copy(ref = tempFile("synthetic image")))
        enrichment.updates = emptyList()
        val restored = vm()
        restored.restoreJourney(); advanceUntilIdle()
        assertNull(restored.ui.value.inputPrompt)
        assertEquals(com.point.core.model.tr("Вопрос прерван — выберите действие ещё раз"), restored.ui.value.message)
        assertNull(restored.ui.value.frame?.focus)
        assertTrue(restored.ui.value.frame?.obj?.state?.has(Feature.HAS_TEXT) == true)
        assertEquals(1, restored.ui.value.path.size)
        assertTrue(!snapshot.saved.last().last().interruptedQuestion)
    }

    @Test fun `NeedsInput surfaces its prompt suggestions, cleared on submit`() = runTest(dispatcher) {
        resolver.result = ActionResult.NeedsInput("Что сделать?", listOf("Опиши", "Переведи"))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()
        assertEquals(listOf("Опиши", "Переведи"), vm.ui.value.inputSuggestions)

        resolver.result = ActionResult.Done("готово")
        vm.submitAmendment("Опиши"); advanceUntilIdle()
        assertTrue(vm.ui.value.inputSuggestions.isEmpty())
    }

    @Test fun `NeedsImage raises the picker flag, cleared when the picked image is submitted`() = runTest(dispatcher) {
        resolver.result = ActionResult.NeedsImage("Выберите фон")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()
        assertEquals("Выберите фон", vm.ui.value.needsImage)

        resolver.result = ActionResult.Done("готово")
        vm.submitAmendment("content://bg/1"); advanceUntilIdle()
        assertNull(vm.ui.value.needsImage)
        assertEquals("content://bg/1", resolver.lastAmendment)
    }

    /**
     * «Снять ещё страницу» ждёт снимка листа, а не картинки из галереи (#1042): шаг называет
     * дверь, которой его продолжают, и приложение открывает камеру.
     */
    @Test fun `шаг, которому нужен снимок листа, зовёт камеру`() = runTest(dispatcher) {
        resolver.result = ActionResult.NeedsImage(
            "Снимите следующую страницу",
            from = com.point.core.flow.SOURCE_CAMERA,
        )
        val vm = vm()
        vm.onShared("uri", "image/jpeg"); advanceUntilIdle()
        vm.onBubble(bubble(id = "shoot-more", title = "Снять ещё страницу")); advanceUntilIdle()

        assertEquals(com.point.core.flow.SOURCE_CAMERA, vm.ui.value.needsImageFrom)

        resolver.result = ActionResult.Done("готово")
        vm.submitAmendment("/next.jpg"); advanceUntilIdle()

        assertNull(vm.ui.value.needsImage)
        assertNull(vm.ui.value.needsImageFrom)
        assertEquals("/next.jpg", resolver.lastAmendment)
    }

    /**
     * Снятая страница видна в наборе, а путь не двоится (#1042): шаг положил страницу в тот
     * же набор — объект в разборе остался один (ADR-0001 §2), и «назад» не показывает ту же
     * папку без только что снятой страницы.
     */
    @Test fun `страница, снятая в набор, видна в нём, а кадр набора не двоится`() = runTest(dispatcher) {
        fun pages(n: Int) = CollectionContent(
            shown = (1..n).map {
                PointObject("p$it", "image/jpeg", ScratchRef("/p$it"), ObjectState(ObjectKind.IMAGE))
            },
            total = n,
        )
        store.content = pages(1)
        val vm = vm()
        vm.onSharedMultiple(listOf("a")); advanceUntilIdle()
        val steps = vm.ui.value.path.size

        store.content = pages(2)
        resolver.result = ActionResult.Success(
            ResultObject(ObjectKind.COLLECTION, "inode/directory", ScratchRef("/coll")),
        )
        vm.onBubble(bubble(id = "shoot-more", title = "Снять ещё страницу")); advanceUntilIdle()

        assertEquals(2, vm.ui.value.frame?.items?.size)
        assertEquals(steps, vm.ui.value.path.size)
    }

    @Test fun `the busy label is the action title while it runs`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(title = "Распознать текст"))
        assertEquals("Распознать текст", vm.ui.value.busy)

        advanceUntilIdle()
        assertNull(vm.ui.value.busy)
    }

    @Test fun `sound toggle persists and reflects in ui`() = runTest(dispatcher) {
        val vm = vm()
        vm.setSoundEnabled(false); advanceUntilIdle()
        assertEquals(false, vm.ui.value.soundEnabled)
        assertEquals(false, sensorySettings.enabled)
    }

    @Test fun `a bubble tap clicks, a Done answers with success in the hand`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("Скопировано")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals(listOf("tap", "success"), sensory.events)
    }

    /**
     * Звук ухода спрашивает исполнителя, а не имя способности (#1334).
     *
     * Путь человека: он тапает «Распознать текст» над снимком, и работу берёт компьютер —
     * умение соседа телефон знает под тем же именем, «ocr», а не «pc-do:ocr». Снимок уезжает
     * с телефона, и рука обязана услышать уход, а не обычный успех: на той стороне его
     * подхватит парный звук того же тембра (#650).
     */
    @Test fun `работу взял компьютер - рука слышит уход, даже если имя способности своё`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("Готово")
        resolver.realizerKind = com.point.core.flow.RealizerKind.REMOTE
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble("ocr")); advanceUntilIdle()

        assertEquals(listOf("tap", "sent"), sensory.events)
    }

    @Test fun `ту же работу сделал сам телефон - рука слышит успех, а не уход`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("Готово")
        resolver.realizerKind = com.point.core.flow.RealizerKind.LOCAL
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble("ocr")); advanceUntilIdle()

        assertEquals(listOf("tap", "success"), sensory.events)
    }

    @Test fun `a Failure answers with the failure buzz`() = runTest(dispatcher) {
        resolver.result = ActionResult.Failure("не вышло", recoverable = true)
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals(listOf("tap", "failure"), sensory.events)
    }

    /**
     * Ожидание — не отказ (#992).
     *
     * При первом «Убрать фон» модуль сегментации ещё качается. Point говорит об этом своими
     * словами и зовёт вернуться через минуту — а человек видел над этой просьбой красный крест
     * «Не получилось» и слышал звук провала. Ничего не сломалось — работа ещё не начиналась.
     */
    @Test fun `движок ещё готовится — просьба подождать без креста и без звука провала`() = runTest(dispatcher) {
        resolver.result = ActionResult.Failure(com.point.core.flow.ENGINE_PREPARING, recoverable = true)
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals(com.point.core.flow.ENGINE_PREPARING, vm.ui.value.message)
        assertEquals(Outcome.NONE, vm.ui.value.messageOutcome)
        assertEquals(listOf("tap"), sensory.events)
    }

    @Test fun `a Success transformation answers with success too`() = runTest(dispatcher) {
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/o")))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals(listOf("tap", "success"), sensory.events)
    }

    @Test fun `a fast local action is quiet busy — the screen must not switch away`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble())
        assertTrue(vm.ui.value.busyQuiet)

        advanceUntilIdle()
        assertNull(vm.ui.value.busy)
    }

    @Test fun `only local non-slow work is quiet — cloud and slow keep the full busy screen`() {
        assertTrue(quietWork(CapabilityMeta()))
        assertTrue(quietWork(CapabilityMeta(latency = Latency.FAST)))
        assertEquals(false, quietWork(CapabilityMeta(network = true)))
        assertEquals(false, quietWork(CapabilityMeta(latency = Latency.SLOW)))
    }

    // Модель сегментации на медленном телефоне разворачивается минутами, и «тихое» объявление
    // оставляло человека перед экраном, на котором не менялось ничего: в живом прогоне
    // (AND-068) тап не дал ни строки состояния, ни счётчика, ни отмены (#1128).
    @Test fun `вырез фона — не тихая работа, ему положен тот же экран ожидания, что облачным`() {
        assertEquals(false, quietWork(com.point.core.flow.CutoutCapability().meta))
        assertEquals(false, quietWork(com.point.core.flow.BlurBgCapability().meta))
        assertEquals(false, quietWork(com.point.core.flow.ReplaceBgCapability().meta))
    }

    @Test fun `a quiet action speaks on the object — its stage reaches the state`() = runTest(dispatcher) {
        resolver.stage = "Распаковываю архив"
        resolver.holdMs = 1_000
        val vm = vm()
        vm.onShared("uri", "application/zip"); advanceUntilIdle()

        vm.onBubble(bubble())
        dispatcher.scheduler.advanceTimeBy(50)

        assertEquals("Распаковываю архив", quietStage(vm.ui.value))
    }

    @Test fun `a quiet action does not raise the busy screen — the object stays on screen`() = runTest(dispatcher) {
        resolver.stage = "Распаковываю архив"
        resolver.holdMs = 1_000
        val vm = vm()
        vm.onShared("uri", "application/zip"); advanceUntilIdle()

        vm.onBubble(bubble())
        dispatcher.scheduler.advanceTimeBy(50)

        assertEquals(false, showsBusyScreen(vm.ui.value))
        assertTrue(objectWorking(vm.ui.value))
    }

    /**
     * Тяжесть — свойство прогона, а не имени способности (#1128).
     *
     * «Убрать фон» объявили долгим поимённо, а «Скан», «Сжать» и «В PDF» остались быстрыми —
     * и на большом снимке или на медленном устройстве человек ждал у объекта минутами, а на
     * экране не менялось ничего. Счёта секунд и «Отменить» в тишине нет вовсе, а два знака,
     * которые в коде у неё есть, в живом прогоне (AND-068) до человека не дошли. Здесь
     * действие быстрое по объявлению, но прогон затянулся: счёт ожидания и «Отменить» обязаны
     * прийти к любому.
     */
    @Test fun `затянувшееся местное действие перестаёт молчать — тот же экран ожидания и отмена`() = runTest(dispatcher) {
        resolver.stage = "Свожу к чёрно-белому"
        resolver.holdMs = 10 * 60 * 1000L
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble())
        dispatcher.scheduler.advanceTimeBy(50)
        assertTrue("доли секунды работа идёт тихо — объект остаётся на экране", objectWorking(vm.ui.value))

        dispatcher.scheduler.advanceTimeBy(com.point.core.flow.QUIET_GRACE_S * 1000L)

        assertTrue("работа идёт дольше пары секунд — человек обязан это видеть", showsBusyScreen(vm.ui.value))
        assertTrue("и обязан иметь возможность её прервать", showsCancel(vm.ui.value))
        assertEquals("чем занят Point, говорит сама работа", resolver.stage, vm.ui.value.busyStage)
        assertEquals(
            "экран поднялся позже начала работы — и обязан знать, сколько она уже шла",
            com.point.core.flow.QUIET_GRACE_S,
            vm.ui.value.busySpentS,
        )

        vm.cancelAction()
        dispatcher.scheduler.advanceTimeBy(50)
        assertNull("отмена снимает работу, а не только кнопку", vm.ui.value.busy)
    }

    /**
     * У тишины есть предел, названный в секундах человека, а не в имени константы (#1128).
     *
     * Соседняя проверка берёт срок тишины из `QUIET_GRACE_S` и потому переживёт любое его
     * расширение. А расширить его как раз и захочется: в коде у тихой работы два знака — гаснет
     * список действий и пишется строка стадии, — и по коду кажется, что человеку сказано
     * достаточно. Живой прогон говорит обратное: на медленном устройстве до человека не дошёл
     * ни один знак, экран не менялся вовсе (AND-068). Поэтому здесь секунда живая: сколько бы
     * ни стал `QUIET_GRACE_S`, к третьей секунде ожидания счёт и «Отменить» обязаны быть на
     * экране.
     */
    @Test fun `к третьей секунде ожидания у человека уже есть счёт и «Отменить»`() = runTest(dispatcher) {
        resolver.holdMs = 10 * 60 * 1000L
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble())
        dispatcher.scheduler.advanceTimeBy(3_000)

        assertTrue("три секунды немого ожидания человек читает как мёртвый экран", showsBusyScreen(vm.ui.value))
        assertTrue("и всё это время не знает, как его прервать", showsCancel(vm.ui.value))
    }

    /**
     * Обратная сторона того же правила (#1128): уложившаяся в тишину работа портала не поднимает.
     *
     * Сторож заведён теперь у каждой местной работы, поэтому мало проверить первую секунду —
     * тишина обязана дожить до конца самой работы. Смотрим в последний тихий миг у самой
     * границы и на исход: человек читает его на объекте, а не в портале.
     */
    @Test fun `работа, уложившаяся в тишину, не поднимает портал до самого исхода`() = runTest(dispatcher) {
        resolver.holdMs = com.point.core.flow.QUIET_GRACE_S * 1000L - 100
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble())
        dispatcher.scheduler.advanceTimeBy(com.point.core.flow.QUIET_GRACE_S * 1000L - 150)
        assertTrue("последний миг отпущенной тишины — объект всё ещё на экране", objectWorking(vm.ui.value))

        advanceUntilIdle()
        assertNull("работа кончилась, не потревожив экран", vm.ui.value.busy)
        assertEquals("исход человек читает на объекте, а не в портале", Outcome.DONE, vm.ui.value.messageOutcome)
    }

    /**
     * Сторож тишины живёт ровно столько, сколько его работа (#1128).
     *
     * Иначе быстрое действие оставляет после себя заведённый будильник, и следующее — начатое
     * сразу за ним — теряет свою пару секунд тишины: объект подменяется порталом на первой же
     * секунде, хотя новая работа только началась.
     */
    @Test fun `быстрая работа не отбирает у следующей её пару секунд тишины`() = runTest(dispatcher) {
        resolver.holdMs = 1_000
        val vm = vm(caps = mapOf(CapabilityId("a") to setOf(Intent.PREPARE), CapabilityId("b") to setOf(Intent.PREPARE)))
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "a"))
        dispatcher.scheduler.advanceTimeBy(1_200)
        assertNull("первое действие уложилось в отпущенную ему тишину", vm.ui.value.busy)

        resolver.holdMs = 10 * 60 * 1000L
        vm.onBubble(bubble(id = "b"))

        // Здесь сработал бы сторож ПЕРВОГО действия: две секунды с его начала уже прошли.
        dispatcher.scheduler.advanceTimeBy(1_000)
        assertTrue("второе действие идёт секунду — тишина ещё его", objectWorking(vm.ui.value))

        dispatcher.scheduler.advanceTimeBy(1_500)
        assertTrue("а своя пара секунд кончается у него вовремя", showsBusyScreen(vm.ui.value))
    }

    @Test fun `slow work keeps the full busy screen — and the object says nothing over it`() = runTest(dispatcher) {
        resolver.stage = "Читаю текст на устройстве"
        resolver.holdMs = 1_000
        val vm = vm(slow = setOf(CapabilityId("a")))
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble())
        dispatcher.scheduler.advanceTimeBy(50)

        assertTrue(showsBusyScreen(vm.ui.value))
        assertEquals("Читаю текст на устройстве", vm.ui.value.busyStage)
        assertNull(quietStage(vm.ui.value))
    }

    @Test fun `a new action never wears the words of the previous one`() = runTest(dispatcher) {
        resolver.stage = "Распаковываю архив"
        resolver.holdMs = 1_000
        val vm = vm(caps = mapOf(CapabilityId("a") to setOf(Intent.PREPARE), CapabilityId("b") to setOf(Intent.PREPARE)))
        vm.onShared("uri", "application/zip"); advanceUntilIdle()

        vm.onBubble(bubble(id = "a"))
        dispatcher.scheduler.advanceTimeBy(50)
        assertEquals("Распаковываю архив", quietStage(vm.ui.value))

        resolver.stage = null
        vm.onBubble(bubble(id = "b"))
        dispatcher.scheduler.advanceTimeBy(50)

        assertNull(quietStage(vm.ui.value))
    }

    @Test fun `смененная работа замолкает — новое действие не носит её слов`() = runTest(dispatcher) {

        resolver.stage = "Читаю текст на устройстве"
        resolver.lateStage = "Пробую повернуть страницу — 2 из 3"
        resolver.holdMs = 1_000
        val vm = vm(caps = mapOf(CapabilityId("a") to setOf(Intent.PREPARE), CapabilityId("b") to setOf(Intent.PREPARE)))
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "a"))
        dispatcher.scheduler.advanceTimeBy(10)

        resolver.stage = null
        resolver.lateStage = null
        vm.onBubble(bubble(id = "b"))
        dispatcher.scheduler.advanceTimeBy(500)

        assertTrue("объект работает — строке есть где появиться", objectWorking(vm.ui.value))
        assertNull("но слова принадлежали бы снятой работе", quietStage(vm.ui.value))
    }

    @Test fun `остановленная работа не оставляет слов в состоянии`() = runTest(dispatcher) {

        resolver.stage = "Читаю текст на устройстве"
        resolver.lateStage = "Пробую повернуть страницу — 2 из 3"
        resolver.holdMs = 1_000
        val vm = vm(slow = setOf(CapabilityId("a")))
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "a"))
        dispatcher.scheduler.advanceTimeBy(10)
        assertTrue(showsBusyScreen(vm.ui.value))

        vm.cancelAction()
        dispatcher.scheduler.advanceTimeBy(500)

        assertNull(vm.ui.value.busyStage)
    }

    @Test fun `the path mirrors the stack — kinds with the actions between them`() = runTest(dispatcher) {
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/o")))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        assertEquals(listOf(ObjectKind.IMAGE), vm.ui.value.path.map { it.kind })

        vm.onBubble(bubble(title = "Распознать текст")); advanceUntilIdle()
        assertEquals("результат встал рядом — путь тот же", listOf(ObjectKind.IMAGE), vm.ui.value.path.map { it.kind })

        vm.enterMade(); advanceUntilIdle()
        assertEquals(listOf(ObjectKind.IMAGE, ObjectKind.TEXT), vm.ui.value.path.map { it.kind })
        assertEquals("Распознать текст", vm.ui.value.path.last().via)

        vm.onBack()
        assertEquals(listOf(ObjectKind.IMAGE), vm.ui.value.path.map { it.kind })
    }

    @Test fun `tapping a timeline node jumps back to that object`() = runTest(dispatcher) {
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/o")))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()
        vm.enterMade(); advanceUntilIdle()

        // Второй шаг делает ДРУГУЮ вещь: шаг, вернувший ту же самую копию, объект не меняет
        // и узла пути не добавляет (#1042).
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/o2")))
        vm.onBubble(bubble()); advanceUntilIdle()
        vm.enterMade(); advanceUntilIdle()
        assertEquals(3, vm.ui.value.path.size)

        vm.jumpTo(0)

        assertEquals(ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
        assertEquals(1, vm.ui.value.path.size)
    }

    @Test fun `jumping to the current node changes nothing`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.jumpTo(0)

        assertEquals(1, vm.ui.value.path.size)
        assertEquals(ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
    }

    @Test fun `back pops to the previous object`() = runTest(dispatcher) {
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/o")))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()
        vm.enterMade(); advanceUntilIdle()
        assertEquals(ObjectKind.TEXT, vm.ui.value.frame?.obj?.state?.kind)

        val handled = vm.onBack()

        assertTrue(handled)
        assertEquals(ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
    }

    @Test fun `back cancels a pending input`() = runTest(dispatcher) {
        resolver.result = ActionResult.NeedsInput("Введите язык")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()
        assertEquals("Введите язык", vm.ui.value.inputPrompt)

        val handled = vm.onBack()

        assertTrue(handled)
        assertNull(vm.ui.value.inputPrompt)
    }

    @Test fun `back at the root object is not handled`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        assertEquals(false, vm.onBack())
    }

    @Test fun `background enrichment augments the state with the discovered hint`() = runTest(dispatcher) {
        enrichment.features = setOf(Feature.HAS_URL)
        val vm = vm()
        vm.onShared("uri", "text/plain"); advanceUntilIdle()

        assertTrue(vm.ui.value.frame?.obj?.state?.has(Feature.HAS_URL) == true)
    }

    @Test fun `enrichment updates land progressively — each finding refreshes the frame`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(setOf(Feature.HAS_URL), emptyMap(), listOf("Распознаю текст…")),
            EnrichmentUpdate(setOf(Feature.HAS_URL, Feature.HAS_PHONE), emptyMap(), emptyList()),
        )
        enrichment.stepDelayMs = 100
        val vm = vm()
        vm.onShared("uri", "image/png")
        dispatcher.scheduler.advanceTimeBy(150)

        val mid = vm.ui.value.frame
        assertTrue(mid?.obj?.state?.has(Feature.HAS_URL) == true)
        assertEquals(false, mid?.obj?.state?.has(Feature.HAS_PHONE))
        assertEquals(listOf("Распознаю текст…"), mid?.enriching)

        advanceUntilIdle()
        val end = vm.ui.value.frame
        assertTrue(end?.obj?.state?.has(Feature.HAS_PHONE) == true)
        assertTrue(end?.enriching?.isEmpty() == true)
    }

    private fun humanFindings(key: String, value: String) = com.point.core.model.Findings(
        metadata = mapOf(
            key to value,
            key + com.point.core.flow.META_SOURCE_SUFFIX to com.point.core.model.Provenance.HUMAN.wire,
        ),
    )

    @Test fun `done findings from a user action land in the graph and persist`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(setOf(Feature.HAS_PHONE), mapOf("entity.phone" to "111"), emptyList()),
        )
        resolver.result = ActionResult.Done("Исправлено", humanFindings("entity.phone", "112"))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()

        val meta = vm.ui.value.frame!!.obj.metadata
        assertEquals("человеческое слово стало главным", "112", meta["entity.phone"])
        assertEquals(
            com.point.core.model.Provenance.HUMAN,
            com.point.core.flow.provenanceOf(meta, "entity.phone"),
        )
        assertTrue("машинное чтение осталось историей",
            com.point.core.flow.alternativesOf(meta, "entity.phone").contains("111"))
        assertTrue("спора нет", !com.point.core.flow.isDisputed(meta, "entity.phone"))

        val persisted = snapshot.saved.last().first().metadata
        assertEquals("112", persisted["entity.phone"])
    }

    @Test fun `done without findings behaves exactly as before`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("done")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val before = vm.ui.value.frame!!.obj.metadata
        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals("done", vm.ui.value.message)
        assertEquals(before, vm.ui.value.frame!!.obj.metadata)
    }

    @Test fun `a correction made inside the found value reaches the parent fact`() = runTest(dispatcher) {
        val node = PointObject(
            id = "in:phone",
            mime = "text/plain",
            uri = ValueRef("111"),
            state = ObjectState(com.point.core.flow.KIND_PHONE),
            metadata = mapOf("entity.phone" to "111"),
            sourceObjects = listOf("in"),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(
                setOf(Feature.HAS_PHONE), mapOf("entity.phone" to "111"), emptyList(),
                objects = listOf(node),
                relations = listOf(com.point.core.model.Relation(node.id, com.point.core.model.RelationType.FOUND_IN, "in")),
            ),
        )
        enrichment.understandsOnce = true
        resolver.result = ActionResult.Done("Исправлено", humanFindings("entity.phone", "112"))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onFound(vm.ui.value.frame!!.found.single()); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals("правка легла в кадр значения", "112", vm.ui.value.frame!!.obj.metadata["entity.phone"])

        vm.onBack()
        val parent = vm.ui.value.frame!!
        assertEquals("носитель истины — родительский факт", "112", parent.obj.metadata["entity.phone"])
        assertEquals(
            com.point.core.model.Provenance.HUMAN,
            com.point.core.flow.provenanceOf(parent.obj.metadata, "entity.phone"),
        )

        val chip = parent.found.single()
        assertEquals("найденный узел не остался со старым значением", "112", chip.metadata["entity.phone"])
        assertEquals(com.point.core.model.Provenance.HUMAN, chip.provenance)

        val persisted = snapshot.saved.last().first()
        assertEquals("112", persisted.metadata["entity.phone"])
        assertEquals("112", persisted.found.single().metadata["entity.phone"])
    }

    /**
     * #1023: человек берёт кусок текста из прочитанного снимка и правит ошибки в нём.
     * Исправленный текст — прочтение самой вырезки, а страницу целиком никто не перечитывал:
     * прежде правка фрагмента вставала прочтением родителя, и снимок терял свой текст —
     * знание об объекте подменялось знанием о его части.
     */
    @Test fun `исправленный текст вырезки не подменяет прочтение снимка`() = runTest(dispatcher) {
        val readKey = com.point.core.flow.META_OCR_TEXT_REF
        val page = tempFile("Первая строка страницы. Превет, Иван! И ещё три строки ниже.")
        val piece = tempFile("Превет, Иван!")
        val fixed = tempFile("Привет, Иван!")

        // Снимок прочитан фоновым исследованием — это и есть прочтение страницы.
        enrichment.updates = listOf(
            EnrichmentUpdate(setOf(Feature.HAS_TEXT), mapOf(readKey to page), emptyList()),
        )
        enrichment.understandsOnce = true
        val vm = vm()
        vm.onShared("uri", "image/jpeg"); advanceUntilIdle()
        assertEquals("страница прочитана", page, vm.ui.value.frame!!.obj.metadata[readKey])

        // Человек берёт из страницы кусок текста: самостоятельный объект, порождённый снимком.
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef(piece)))
        vm.onBubble(bubble()); advanceUntilIdle()
        vm.enterMade(); advanceUntilIdle()
        assertEquals("вырезка помнит, из чего сделана", listOf("in"), vm.ui.value.frame!!.obj.sourceObjects)

        // На вырезке — «Исправить ошибки»: исправленный текст ложится прочтением объекта.
        resolver.result = ActionResult.Done(
            "Исправлено",
            com.point.core.model.Findings(metadata = mapOf(readKey to fixed)),
        )
        vm.onBubble(bubble()); advanceUntilIdle()
        assertEquals("правка легла знанием самой вырезки", fixed, vm.ui.value.frame!!.obj.metadata[readKey])

        vm.onBack()
        assertEquals("у страницы прежнее прочтение", page, vm.ui.value.frame!!.obj.metadata[readKey])
    }

    /**
     * #1242: снимок → «Скан» → на скане «Прочитать сильнее». Кадр скана ложится поверх кадра
     * снимка, и наверх уходило собственное знание скана без своего текста — одна голая пометка
     * силы. Снимок оставался с «здесь прочитано сильнее» при пустом месте, и его собственное
     * чтение — идущий Тессеракт, повторный вход, «Извлечь текст» — уходило в «или»: у страницы
     * не оставалось текста вовсе, и снять пометку было нечем.
     */
    @Test fun `сила прочтения скана не запирает прочтение самого снимка (#1242)`() = runTest(dispatcher) {
        val readKey = com.point.core.flow.META_OCR_TEXT_REF
        val strengthKey = readKey + com.point.core.flow.META_STRENGTH_SUFFIX
        val scanText = tempFile("Скан прочитан сильнее")
        val pageText = tempFile("Текст самого снимка")

        val vm = vm()
        vm.onShared("uri", "image/jpeg"); advanceUntilIdle()

        // «Скан»: кадр скана рождается из снимка и встаёт поверх него.
        resolver.result = ActionResult.Success(
            ResultObject(ObjectKind.IMAGE, "image/jpeg", ScratchRef(tempFile("скан"))),
        )
        vm.onBubble(bubble()); advanceUntilIdle()
        vm.enterMade(); advanceUntilIdle()
        assertEquals("скан помнит, из чего сделан", listOf("in"), vm.ui.value.frame!!.obj.sourceObjects)

        // На скане — «Прочитать сильнее»: текст и сила прочтения ложатся знанием скана.
        resolver.result = ActionResult.Done(
            "Прочитано сильнее",
            com.point.core.model.Findings(
                metadata = mapOf(readKey to scanText, strengthKey to com.point.core.flow.READING_STRONG),
            ),
        )
        vm.onBubble(bubble()); advanceUntilIdle()
        assertEquals("сильное прочтение не легло знанием скана", scanText, vm.ui.value.frame!!.obj.metadata[readKey])

        vm.onBack()
        assertNull(
            "снимок унёс наверх пометку силы без прочтения, к которому она относится",
            vm.ui.value.frame!!.obj.metadata[strengthKey],
        )

        // Прочтение самого снимка — то, ради чего он и открыт.
        resolver.result = ActionResult.Done(
            "Прочитано",
            com.point.core.model.Findings(metadata = mapOf(readKey to pageText)),
        )
        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals(
            "прочтение снимка ушло в «или» — у страницы не осталось текста",
            pageText,
            vm.ui.value.frame!!.obj.metadata[readKey],
        )
    }

    @Test fun `правка человека доезжает до карточки «Недавнего», а не только до журнала`() = runTest(dispatcher) {
        val node = PointObject(
            id = "in:email",
            mime = "text/plain",
            uri = ValueRef("greatfloridaagent321@gmail.com"),
            state = ObjectState(com.point.core.flow.KIND_EMAIL),
            metadata = mapOf("entity.email" to "greatfloridaagent321@gmail.com"),
            sourceObjects = listOf("in"),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(
                setOf(Feature.HAS_EMAIL), mapOf("entity.email" to "greatfloridaagent321@gmail.com"), emptyList(),
                objects = listOf(node),
                relations = listOf(com.point.core.model.Relation(node.id, com.point.core.model.RelationType.FOUND_IN, "in")),
            ),
        )
        enrichment.understandsOnce = true
        resolver.result = ActionResult.Done("Исправлено", humanFindings("entity.email", "liz321@gmail.com"))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onFound(vm.ui.value.frame!!.found.single()); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        val card = history.updated.last { it.id == history.recorded.single().id }
        assertEquals("карточка несёт слово человека", "liz321@gmail.com", card.metadata["entity.email"])
    }

    @Test fun `human provenance never comes from focus or navigation`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(setOf(Feature.HAS_PHONE), mapOf("entity.phone" to "111"), emptyList()),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.focusOn(com.point.core.flow.Focus(vm.ui.value.frame!!.obj.id, com.point.core.flow.Box(0f, 0f, 5f, 5f)))
        advanceUntilIdle()

        val meta = vm.ui.value.frame!!.obj.metadata
        assertTrue(
            "ни один факт не стал человеческим от жеста",
            meta.keys.none {
                it.endsWith(com.point.core.flow.META_SOURCE_SUFFIX) &&
                    meta[it] == com.point.core.model.Provenance.HUMAN.wire
            },
        )
    }

    @Test fun `a restored journey keeps the human word as primary`() = runTest(dispatcher) {
        snapshot.frames = listOf(
            com.point.core.model.FlowSnapshotFrame(
                "root", ObjectKind.IMAGE, "image/png", tempFile("img"),
                metadata = mapOf(
                    "entity.phone" to "112",
                    "entity.phone" + com.point.core.flow.META_SOURCE_SUFFIX to
                        com.point.core.model.Provenance.HUMAN.wire,
                    "entity.phone" + com.point.core.flow.META_ALT_SUFFIX to "111",
                ),
            ),
        )
        val vm = vm(); vm.restoreJourney(); advanceUntilIdle()

        val meta = vm.ui.value.frame!!.obj.metadata
        assertEquals("112", meta["entity.phone"])
        assertEquals(com.point.core.model.Provenance.HUMAN, com.point.core.flow.provenanceOf(meta, "entity.phone"))
        assertEquals(listOf("111"), com.point.core.flow.alternativesOf(meta, "entity.phone"))
    }

    @Test fun `machine repair of the primary also updates the found node`() = runTest(dispatcher) {
        val ocrRead = "Іваненко 1ван"
        val repaired = "Іваненко Іван"
        val node = PointObject(
            "in:address", "text/plain", ValueRef(ocrRead),
            ObjectState(com.point.core.flow.KIND_ADDRESS), mapOf("entity.address" to ocrRead),
            sourceObjects = listOf("in"),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(emptySet(), mapOf("entity.address" to ocrRead), emptyList(), objects = listOf(node)),
            EnrichmentUpdate(emptySet(), mapOf("entity.address" to repaired), emptyList()),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        val frame = vm.ui.value.frame!!
        assertEquals("ремонт стал главным значением", repaired, frame.obj.metadata["entity.address"])

        val chip = frame.found.single()
        assertEquals("узел не остался со старым прочтением", repaired, chip.metadata["entity.address"])
        assertEquals("идентичность узла стабильна", "in:address", chip.id)

        // идемпотентность: то же самое ещё раз ничего не меняет
        val again = vm.ui.value.frame!!.found.single()
        assertEquals(repaired, again.metadata["entity.address"])
        assertEquals(1, vm.ui.value.frame!!.found.size)
    }

    @Test fun `a failed look reaches the frame so the human can see it`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(
                emptySet(), emptyMap(), emptyList(),
                failed = listOf(
                    com.point.core.flow.FailedInvestigation(
                        CapabilityId("qr"), "QR", "изображение не открылось",
                    ),
                ),
            ),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        val failed = vm.ui.value.frame!!.failed
        assertEquals(
            listOf("изображение не открылось"),
            failed.filter { it.id == CapabilityId("qr") }.map { it.reason },
        )
    }

    @Test fun `a successful retry clears the failed note for that question`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(
                emptySet(), emptyMap(), emptyList(),
                failed = listOf(
                    com.point.core.flow.FailedInvestigation(CapabilityId("qr"), "QR", "изображение не открылось"),
                ),
            ),
            EnrichmentUpdate(
                setOf(Feature.HAS_QR),
                com.point.core.flow.withInvestigation(
                    mapOf("entity.qr" to "https://x"),
                    CapabilityId("qr"),
                    com.point.core.flow.InvestigationState.FOUND,
                ),
                emptyList(),
            ),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        val failed = vm.ui.value.frame!!.failed
        assertTrue("получилось — упрёк снят: $failed", failed.none { it.id == CapabilityId("qr") })
        assertEquals("https://x", vm.ui.value.frame!!.obj.metadata["entity.qr"])
    }

    @Test fun `operation failures are not knowledge and are not persisted`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(
                emptySet(), mapOf("entity.phone" to "111"), emptyList(),
                failed = listOf(
                    com.point.core.flow.FailedInvestigation(CapabilityId("qr"), "QR", "изображение не открылось"),
                ),
            ),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        val persisted = snapshot.saved.last().first()
        assertEquals("знание — в журнале", "111", persisted.metadata["entity.phone"])
        assertTrue(
            "состояние операции журналом не является",
            persisted.metadata.keys.none { it.contains("fail", ignoreCase = true) },
        )
    }

    // ---- Этап 9 G2: знание объекта переживает pull с компьютера (ADR-0001 §20) ----

    private fun outboxEntry(meta: Map<String, String>) =
        com.point.core.flow.PcOutboxEntry(1, meta)

    @Test fun `pull приносит знание объекта, а не только файл`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc-1", "Рабочий")
        pcTransport.outbox = listOf(
            outboxEntry(
                mapOf(
                    "name" to "накладная.txt",
                    "mime" to "text/plain",
                    "entity.track" to "20 4514 9154 9395",
                    "entity.track" + com.point.core.flow.META_ALT_SUFFIX to "20 4514 9154 9999",
                    "entity.track" + com.point.core.flow.META_SOURCE_SUFFIX to
                        com.point.core.model.Provenance.HUMAN.wire,
                    com.point.core.flow.investigationKey(CapabilityId("qr")) to
                        com.point.core.flow.InvestigationState.NOT_FOUND.wire,
                ),
            ),
        )
        val vm = vm()
        vm.pullFromPc(); advanceUntilIdle()

        val meta = vm.ui.value.frame!!.obj.metadata
        assertEquals("знание доехало", "20 4514 9154 9395", meta["entity.track"])
        assertEquals("история доехала", listOf("20 4514 9154 9999"),
            com.point.core.flow.alternativesOf(meta, "entity.track"))
        assertEquals("слово человека не потеряло происхождение",
            com.point.core.model.Provenance.HUMAN,
            com.point.core.flow.provenanceOf(meta, "entity.track"))
        assertEquals("состояние знания доехало",
            com.point.core.flow.InvestigationState.NOT_FOUND,
            com.point.core.flow.investigationStateOf(meta, CapabilityId("qr")))
        assertEquals("имя работает как раньше", "накладная.txt", meta["name"])
        assertTrue("служебные ключи не мусорят объект",
            meta.keys.none { it == "mime" || it == "pc.action" })

        val persisted = snapshot.saved.last().first().metadata
        assertEquals("20 4514 9154 9395", persisted["entity.track"])
        assertEquals(com.point.core.model.Provenance.HUMAN.wire,
            persisted["entity.track" + com.point.core.flow.META_SOURCE_SUFFIX])
    }

    @Test fun `pull нескольких объектов работает как раньше`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("pc-1", "Рабочий")
        pcTransport.outbox = listOf(
            outboxEntry(mapOf("name" to "a.txt", "mime" to "text/plain", "entity.phone" to "111")),
            outboxEntry(mapOf("name" to "b.txt", "mime" to "text/plain")).copy(id = 2),
        )
        val vm = vm()
        vm.pullFromPc(); advanceUntilIdle()

        assertEquals(ObjectKind.COLLECTION, vm.ui.value.frame?.obj?.state?.kind)
        assertEquals(0, vm.fromPcCount.value)
    }

    @Test fun `pc result stays a found chip while its knowledge lands on the source`() = runTest(dispatcher) {
        val born = PointObject(
            "in:pc:read:txt", "text/plain", ScratchRef("/pc-born.txt"),
            ObjectState(ObjectKind.UNKNOWN), mapOf("name" to "страница.txt"),
            sourceObjects = listOf("in"),
        )
        resolver.result = ActionResult.Done(
            "Прочитать — готово: страница.txt",
            com.point.core.model.Findings(
                metadata = mapOf("entity.phone" to "+380671234567"),
                objects = listOf(born),
                relations = listOf(
                    com.point.core.model.Relation(born.id, com.point.core.model.RelationType.FOUND_IN, "in"),
                ),
            ),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()

        val frame = vm.ui.value.frame!!
        assertEquals("человек остаётся на исходном объекте", "in", frame.obj.id)
        assertEquals("знание с компьютера — в исходнике", "+380671234567", frame.obj.metadata["entity.phone"])
        assertEquals("результат — найденный объект", listOf(born.id), frame.found.map { it.id })
        assertEquals(1, vm.ui.value.path.size)

        val persisted = snapshot.saved.last().first()
        assertEquals("+380671234567", persisted.metadata["entity.phone"])
        assertEquals(listOf(born.id), persisted.found.map { it.id })
    }

    @Test fun `понять остаётся на исходнике — знание прирастает, дубль не рождается`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done(
            "Стало понятнее",
            com.point.core.model.Findings(
                metadata = mapOf("semantic.type" to "purchase", "entity.amount" to "128500"),
            ),
        )
        val vm = vm()
        vm.onShared("uri", "text/plain"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        val frame = vm.ui.value.frame!!
        assertEquals("человек остаётся на своём объекте", "in", frame.obj.id)
        assertEquals("кадр один — дубля нет", 1, vm.ui.value.path.size)
        assertEquals("purchase", frame.obj.metadata["semantic.type"])
        assertEquals("128500", frame.obj.metadata["entity.amount"])
    }

    @Test fun `новое знание действия перезапускает исследования над исходником`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done(
            "Стало понятнее",
            com.point.core.model.Findings(metadata = mapOf("entity.phone" to "+79161234567")),
        )
        val vm = vm()
        vm.onShared("uri", "text/plain"); advanceUntilIdle()
        val before = enrichment.runs

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals("пространство пересматривается после обогащения", before + 1, enrichment.runs)
        assertEquals(
            "пересмотр видит новое знание",
            "+79161234567",
            enrichment.seen.last().metadata["entity.phone"],
        )
    }

    @Test fun `узел второго значения не зеркалится под первый — два телефона остаются двумя`() = runTest(dispatcher) {
        val first = PointObject(
            "in:phone", "text/plain", ValueRef("+380111111111"),
            ObjectState(com.point.core.flow.KIND_PHONE), mapOf("entity.phone" to "+380111111111"),
            sourceObjects = listOf("in"),
        )
        val second = PointObject(
            "in:phone:+380222222222", "text/plain", ValueRef("+380222222222"),
            ObjectState(com.point.core.flow.KIND_PHONE), mapOf("entity.phone" to "+380222222222"),
            sourceObjects = listOf("in"),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(
                setOf(Feature.HAS_PHONE),
                mapOf(
                    "entity.phone" to "+380111111111",
                    "entity.phone" + com.point.core.flow.META_MORE_SUFFIX to "+380222222222",
                ),
                emptyList(),
                objects = listOf(first, second),
            ),
        )
        val vm = vm()
        vm.onShared("uri", "text/plain"); advanceUntilIdle()

        val chips = vm.ui.value.frame!!.found
        assertEquals(
            "второй узел хранит своё значение, не первое",
            "+380222222222",
            chips.single { it.id == second.id }.metadata["entity.phone"],
        )
    }

    @Test fun `подтверждение того же значения делает узел подтверждённым вами`() = runTest(dispatcher) {
        val node = PointObject(
            "in:phone", "text/plain", ValueRef("111"),
            ObjectState(com.point.core.flow.KIND_PHONE), mapOf("entity.phone" to "111"),
            sourceObjects = listOf("in"),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(emptySet(), mapOf("entity.phone" to "111"), emptyList(), objects = listOf(node)),
        )
        resolver.result = ActionResult.Done("Подтверждено вами", humanFindings("entity.phone", "111"))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        val chip = vm.ui.value.frame!!.found.single()
        assertEquals(
            "слово человека видно на узле даже при том же значении",
            com.point.core.model.Provenance.HUMAN,
            chip.provenance,
        )
    }

    @Test fun `результат с компьютера исследуется сразу — знание видно у находки без входа`() = runTest(dispatcher) {
        val born = PointObject(
            "in:pc:read:txt", "text/plain", ScratchRef("/pc-born.txt"),
            ObjectState(ObjectKind.TEXT), mapOf("name" to "Текст со снимка"),
            sourceObjects = listOf("in"),
        )
        resolver.result = ActionResult.Done(
            "Прочитать — готово: Текст со снимка",
            com.point.core.model.Findings(
                objects = listOf(born),
                relations = listOf(
                    com.point.core.model.Relation(born.id, com.point.core.model.RelationType.FOUND_IN, "in"),
                ),
            ),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(setOf(Feature.HAS_PHONE), mapOf("entity.phone" to "+380671234567"), emptyList()),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertTrue("прибывший объект прошёл цикл понимания", enrichment.seen.any { it.id == born.id })
        val chip = vm.ui.value.frame!!.found.single()
        assertEquals("знание видно у находки без входа", "+380671234567", chip.metadata["entity.phone"])
        assertEquals(
            "журнал хранит знание находки",
            "+380671234567",
            snapshot.saved.last().first().found.single().metadata["entity.phone"],
        )
    }

    @Test fun `повторный результат с компьютера обновляет chip, а не остаётся первым`() = runTest(dispatcher) {
        fun run(uri: String) = ActionResult.Done(
            "Прочитать — готово: страница.txt",
            com.point.core.model.Findings(
                objects = listOf(
                    PointObject(
                        "in:pc:read:txt", "text/plain", ScratchRef(uri),
                        ObjectState(ObjectKind.UNKNOWN), mapOf("name" to "страница.txt"),
                        sourceObjects = listOf("in"),
                    ),
                ),
                relations = listOf(
                    com.point.core.model.Relation("in:pc:read:txt", com.point.core.model.RelationType.FOUND_IN, "in"),
                ),
            ),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        resolver.result = run("/pc-born-1.txt")
        vm.onBubble(bubble()); advanceUntilIdle()
        resolver.result = run("/pc-born-2.txt")
        vm.onBubble(bubble()); advanceUntilIdle()

        val chips = vm.ui.value.frame!!.found
        assertEquals("тот же результат — один chip", 1, chips.size)
        assertEquals("chip показывает свежие байты", ScratchRef("/pc-born-2.txt"), chips.single().uri)
        assertEquals(
            "журнал хранит свежий результат",
            "/pc-born-2.txt",
            snapshot.saved.last().first().found.single().uri.value,
        )
    }

    @Test fun `navigation alone does not change the offered order`() = runTest(dispatcher) {
        val node = PointObject(
            "in:phone", "text/plain", ValueRef("111"),
            ObjectState(com.point.core.flow.KIND_PHONE), mapOf("entity.phone" to "111"),
            sourceObjects = listOf("in"),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(emptySet(), emptyMap(), emptyList(), objects = listOf(node)),
        )
        enrichment.understandsOnce = true
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val before = vm.ui.value.frame!!.bubbles

        vm.onFound(node); advanceUntilIdle()
        vm.onBack()

        assertEquals("вход и возврат не меняют порядок действий", before, vm.ui.value.frame!!.bubbles)
    }

    @Test fun `picking a bubble does not change the offered order`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("done")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val before = vm.ui.value.frame!!.bubbles

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals("выбор действия — не намерение", before, vm.ui.value.frame!!.bubbles)
    }

    @Test fun `intent is never persisted — it is derived, not stored`() = runTest(dispatcher) {

        assertTrue(
            "у кадра журнала нет поля intent",
            com.point.core.model.FlowSnapshotFrame::class.java.declaredFields.none {
                it.name.contains("intent", ignoreCase = true)
            },
        )

        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.focusOn(com.point.core.flow.Focus(vm.ui.value.frame!!.obj.id, com.point.core.flow.Box(0f, 0f, 5f, 5f)))
        advanceUntilIdle()

        val persisted = snapshot.saved.last().first()
        assertTrue(
            "intent не просочился в metadata журнала",
            persisted.metadata.keys.none { it.contains("intent", ignoreCase = true) },
        )
    }

    @Test fun `focusOn hands the captured area to the background cycle`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(setOf(Feature.HAS_PHONE), mapOf("entity.phone" to "+380671234567"), emptyList()),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        assertEquals(1, enrichment.runs)

        vm.focusOn(
            com.point.core.flow.Focus(
                objectId = vm.ui.value.frame!!.obj.id,
                region = com.point.core.flow.Box(10f, 20f, 110f, 60f),
            ),
        )
        advanceUntilIdle()

        assertEquals("Focus запускает ровно один новый проход", 2, enrichment.runs)
        val handed = enrichment.seen.last()
        assertEquals("10.0 20.0 110.0 60.0", handed.metadata[com.point.core.flow.META_FOCUS_REGION])
        assertEquals(
            "накопленное знание едет вместе с областью",
            "+380671234567",
            handed.metadata["entity.phone"],
        )
        assertEquals("объект тот же, не новый", vm.ui.value.frame!!.obj.id, handed.id)
    }

    @Test fun `clearFocus does not start another cycle`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.focusOn(com.point.core.flow.Focus(vm.ui.value.frame!!.obj.id, com.point.core.flow.Box(0f, 0f, 5f, 5f)))
        advanceUntilIdle()
        val runsAfterFocus = enrichment.runs

        vm.clearFocus(); advanceUntilIdle()

        assertEquals("clearFocus не запускает исследования", runsAfterFocus, enrichment.runs)
        assertNull(vm.ui.value.frame?.focus)

        // Снятый фокус уходит с экрана вместе со своей картинкой (#757): иначе человек
        // видит область, в которую Point уже не смотрит.
        assertNull("превью снятой области осталось на экране", vm.ui.value.focusPreview)
    }

    /**
     * Человек показал область — и тем самым спросил «что здесь» (#1000). Point посмотрел,
     * не нашёл и прежде молчал: экран после области выглядел ровно так же, как до неё, и
     * «посмотрел и не нашёл» было не отличить от «не посмотрел вовсе». Прошенное получает
     * слово.
     */
    @Test fun `an area that was looked at and came up empty is answered in words`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val area = com.point.core.flow.Focus(
            vm.ui.value.frame!!.obj.id,
            com.point.core.flow.Box(10f, 20f, 110f, 60f),
        )
        enrichment.updates = listOf(emptyLook(area))

        vm.focusOn(area); advanceUntilIdle()

        assertEquals(com.point.core.ui.FOCUS_NOTHING_FOUND, vm.ui.value.message)
        assertTrue("«не нашлось» — знание, а не сбой", vm.ui.value.messageOutcome != Outcome.FAILED)
    }

    @Test fun `an area where something was found is not answered as empty`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val area = com.point.core.flow.Focus(
            vm.ui.value.frame!!.obj.id,
            com.point.core.flow.Box(0f, 0f, 50f, 50f),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(
                setOf(Feature.HAS_PHONE),
                com.point.core.flow.withInvestigation(
                    mapOf("entity.phone" to "+380671234567"),
                    CapabilityId("entities"),
                    com.point.core.flow.InvestigationState.FOUND,
                    area,
                ),
                emptyList(),
            ),
        )

        vm.focusOn(area); advanceUntilIdle()

        assertNull("нашлось — говорить «ничего» неправда", vm.ui.value.message)
    }

    @Test fun `an area nobody looked at is not answered as empty`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        enrichment.updates = listOf(EnrichmentUpdate(emptySet(), emptyMap(), emptyList()))

        vm.focusOn(com.point.core.flow.Focus(vm.ui.value.frame!!.obj.id, com.point.core.flow.Box(0f, 0f, 5f, 5f)))
        advanceUntilIdle()

        assertNull("не смотрели — не «не нашлось»", vm.ui.value.message)
    }

    /**
     * Без области вопроса не было — и отвечать не на что (#1016, решение владельца дословно:
     * «не нашлось не надо показывать - я не просил»).
     */
    @Test fun `an unasked not found stays silent`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(
                emptySet(),
                com.point.core.flow.withInvestigation(
                    emptyMap(),
                    CapabilityId("qr-content"),
                    com.point.core.flow.InvestigationState.NOT_FOUND,
                ),
                emptyList(),
            ),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        assertNull(vm.ui.value.message)
    }

    @Test fun `a late empty answer about area A is not spoken under area B`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val id = vm.ui.value.frame!!.obj.id
        val areaA = com.point.core.flow.Focus(id, com.point.core.flow.Box(0f, 0f, 50f, 50f))
        val areaB = com.point.core.flow.Focus(id, com.point.core.flow.Box(0f, 100f, 50f, 150f))
        enrichment.updates = listOf(emptyLook(areaA))
        enrichment.stepDelayMs = 200

        vm.focusOn(areaA)
        dispatcher.scheduler.advanceTimeBy(50)
        vm.focusOn(areaB)
        advanceUntilIdle()

        assertNull("ответ про область A под областью B — неправда", vm.ui.value.message)
    }

    @Test fun `clearing the focus takes its answer off the screen`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val area = com.point.core.flow.Focus(vm.ui.value.frame!!.obj.id, com.point.core.flow.Box(0f, 0f, 5f, 5f))
        enrichment.updates = listOf(emptyLook(area))
        vm.focusOn(area); advanceUntilIdle()
        assertEquals(com.point.core.ui.FOCUS_NOTHING_FOUND, vm.ui.value.message)

        vm.clearFocus(); advanceUntilIdle()

        assertNull("вопроса больше нет — и ответа на экране быть не должно", vm.ui.value.message)
    }

    /**
     * Пока Point смотрит в область, человек не ждёт молча: он нажимает действие и слышит о
     * нём слово. Ответ про область приходит позже — и затирал это слово собой, унося
     * единственное подтверждение того, что человек только что сделал (#1000).
     */
    @Test fun `an area answer does not talk over the word about what the person just did`() = runTest(dispatcher) {
        val said = "Скопировано"
        resolver.result = ActionResult.Done(said)
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val area = com.point.core.flow.Focus(vm.ui.value.frame!!.obj.id, com.point.core.flow.Box(0f, 0f, 50f, 50f))
        enrichment.updates = listOf(emptyLook(area))
        enrichment.stepDelayMs = 200

        vm.focusOn(area)
        dispatcher.scheduler.advanceTimeBy(50)
        vm.onBubble(bubble())
        dispatcher.scheduler.advanceTimeBy(50)
        assertEquals("слово о действии человека не сказано", said, vm.ui.value.message)
        advanceUntilIdle()

        assertEquals("ответ про область перебил слово о действии человека", said, vm.ui.value.message)
    }

    /**
     * Проход под областью сорвался: часть вопросов успела записать «не нашлось», остальные
     * не спрошены. «В области ничего не нашлось» выдало бы недоделанный разбор за ответ —
     * сорвавшееся исследование знанием не становится (ADR-0001 §9).
     */
    @Test fun `an area whose look broke off is not answered as empty`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val area = com.point.core.flow.Focus(vm.ui.value.frame!!.obj.id, com.point.core.flow.Box(0f, 0f, 50f, 50f))
        enrichment.updates = listOf(emptyLook(area))
        enrichment.breaksOff = true

        vm.focusOn(area); advanceUntilIdle()

        assertNull("сорвавшийся проход выдал себя за ответ про область", vm.ui.value.message)
    }

    /** Вопрос под областью сорвался — спрошено ещё не всё, и объявлять область пустой рано. */
    @Test fun `an area where a question failed is not answered as empty`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val area = com.point.core.flow.Focus(vm.ui.value.frame!!.obj.id, com.point.core.flow.Box(0f, 0f, 50f, 50f))
        enrichment.updates = listOf(
            emptyLook(area).copy(
                failed = listOf(
                    com.point.core.flow.FailedInvestigation(CapabilityId("qr-content"), "Ищу QR", "не вышло"),
                ),
            ),
        )

        vm.focusOn(area); advanceUntilIdle()

        assertNull("сорвавшийся вопрос не мешает объявить область пустой", vm.ui.value.message)
    }

    /** Посмотрели в область — и на единственный вопрос под ней ничего не нашлось. */
    private fun emptyLook(area: com.point.core.flow.Focus) = EnrichmentUpdate(
        emptySet(),
        com.point.core.flow.withInvestigation(
            emptyMap(),
            CapabilityId("entities"),
            com.point.core.flow.InvestigationState.NOT_FOUND,
            area,
        ),
        emptyList(),
    )

    @Test fun `a late result of area A lands while the current focus is already B`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(setOf(Feature.HAS_PHONE), mapOf("entity.phone" to "+380671234567"), emptyList()),
        )
        enrichment.stepDelayMs = 200
        val vm = vm()
        vm.onShared("uri", "image/png")
        dispatcher.scheduler.advanceTimeBy(300)

        val id = vm.ui.value.frame!!.obj.id
        val areaA = com.point.core.flow.Focus(id, com.point.core.flow.Box(0f, 0f, 50f, 50f))
        val areaB = com.point.core.flow.Focus(id, com.point.core.flow.Box(0f, 100f, 50f, 150f))
        vm.focusOn(areaA)
        dispatcher.scheduler.advanceTimeBy(50)
        vm.focusOn(areaB)
        advanceUntilIdle()

        assertEquals("текущий Focus остаётся B", 100f, vm.ui.value.frame?.focus?.region?.top)

        assertEquals("поздний результат A всё равно знание объекта", "+380671234567",
            vm.ui.value.frame?.obj?.metadata?.get("entity.phone"))
    }

    @Test fun `restore with focus does not run an unexpected focused cycle`() = runTest(dispatcher) {
        snapshot.frames = listOf(
            com.point.core.model.FlowSnapshotFrame(
                "root", ObjectKind.IMAGE, "image/png", tempFile("img"),
                metadata = mapOf("entity.phone" to "+380671234567"),
                focusRegion = "10.0 20.0 110.0 60.0",
                focusIds = "w3 w4",
            ),
        )
        val vm = vm(); vm.restoreJourney(); advanceUntilIdle()

        assertEquals("только обычный проход кадра, focused не самозапускается", 1, enrichment.runs)
        assertEquals(listOf("w3", "w4"), vm.ui.value.frame?.focus?.atomIds)
        assertEquals("+380671234567", vm.ui.value.frame?.obj?.metadata?.get("entity.phone"))
    }

    @Test fun `a second reading that disagrees is kept beside the first, not dropped`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(setOf(Feature.HAS_PHONE), mapOf("entity.phone" to "+380671234567"), emptyList()),
            EnrichmentUpdate(setOf(Feature.HAS_PHONE), mapOf("entity.phone" to "+380671234599"), emptyList()),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        val metadata = vm.ui.value.frame!!.obj.metadata
        val kept = com.point.core.flow.alternativesOf(metadata, "entity.phone") + metadata.getValue("entity.phone")

        assertTrue("оба прочтения обязаны остаться-" + kept, kept.contains("+380671234567"))
        assertTrue("оба прочтения обязаны остаться-" + kept, kept.contains("+380671234599"))
    }

    @Test fun `focus reaches the executor without losing what the object already knows`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(setOf(Feature.HAS_PHONE), mapOf("entity.phone" to "+380671234567"), emptyList()),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.focusOn(
            com.point.core.flow.Focus(
                objectId = vm.ui.value.frame!!.obj.id,
                region = com.point.core.flow.Box(10f, 20f, 110f, 60f),
                atomIds = listOf("w3", "w4"),
            ),
        )
        vm.onBubble(bubble()); advanceUntilIdle()

        val seen = resolver.lastInput!!

        assertEquals("+380671234567", seen.metadata["entity.phone"])

        assertEquals("10.0 20.0 110.0 60.0", seen.metadata[com.point.core.flow.META_FOCUS_REGION])
        assertEquals("w3 w4", seen.metadata[com.point.core.flow.META_FOCUS_IDS])
    }

    @Test fun `focus does not replace the object with a new one`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        val before = vm.ui.value.frame!!.obj

        vm.focusOn(com.point.core.flow.Focus(before.id, com.point.core.flow.Box(0f, 0f, 5f, 5f)))

        assertEquals(before.id, vm.ui.value.frame?.obj?.id)
        assertEquals(1, vm.ui.value.path.size)
        assertEquals(before.uri, vm.ui.value.frame?.obj?.uri)
    }

    @Test fun `enrichment merges discovered metadata into the frame object`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(setOf(Feature.HAS_PHONE), mapOf("ocr.text.ref" to "/scratch/ocr.txt"), emptyList()),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        assertEquals("/scratch/ocr.txt", vm.ui.value.frame?.obj?.metadata?.get("ocr.text.ref"))
    }

    @Test fun `late enrichment still lands on its object below the top of the stack`() = runTest(dispatcher) {
        enrichment.updates = listOf(EnrichmentUpdate(setOf(Feature.HAS_PHONE), emptyMap(), emptyList()))
        enrichment.stepDelayMs = 500
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/o")))
        val vm = vm()
        vm.onShared("uri", "image/png")
        dispatcher.scheduler.advanceTimeBy(50)
        vm.onBubble(bubble())
        dispatcher.scheduler.advanceTimeBy(100)
        vm.enterMade()
        dispatcher.scheduler.advanceTimeBy(10)
        assertEquals(ObjectKind.TEXT, vm.ui.value.frame?.obj?.state?.kind)

        advanceUntilIdle()

        vm.onBack()
        assertTrue(vm.ui.value.frame?.obj?.state?.has(Feature.HAS_PHONE) == true)
    }

    @Test fun `finished enrichment lands its understanding in history`() = runTest(dispatcher) {
        enrichment.updates = listOf(
            EnrichmentUpdate(setOf(Feature.HAS_PHONE), mapOf("entity.phone" to "+380671234567"), emptyList()),
        )
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        val updated = history.updated.single()
        assertTrue(updated.state.has(Feature.HAS_PHONE))
        assertEquals("+380671234567", updated.metadata["entity.phone"])
    }

    @Test fun `ending the flow cancels running enrichment`() = runTest(dispatcher) {
        enrichment.updates = listOf(EnrichmentUpdate(setOf(Feature.HAS_PHONE), emptyMap(), emptyList()))
        enrichment.stepDelayMs = 10_000
        val vm = vm()
        vm.onShared("uri", "image/png")
        dispatcher.scheduler.advanceTimeBy(50)

        vm.endFlow(); advanceUntilIdle()

        assertNull(vm.ui.value.frame)
    }

    /**
     * #1242: человек нажал «Прочитать сильнее», облако ответило за секунды — а начатое до
     * того офлайн-чтение того же снимка грело телефон до конца своего бюджета и клало поверх
     * сильного своё слабое. Ответ обязан дойти до идущего прохода, пока тот ещё идёт.
     */
    @Test fun `ответ сильнее доходит до идущего чтения — и только по своему вопросу (#1242)`() = runTest(dispatcher) {
        enrichment.updates = listOf(EnrichmentUpdate(setOf(Feature.HAS_TEXT), emptyMap(), emptyList()))
        enrichment.stepDelayMs = 10_000
        resolver.result = ActionResult.Done(
            "Прочитано",
            com.point.core.model.Findings(
                metadata = mapOf(
                    com.point.core.flow.investigationKey(CapabilityId("image-text")) to
                        com.point.core.flow.InvestigationState.FOUND.wire,

                    // Вопрос под областью — другой вопрос: «что здесь», а не «что в объекте».
                    com.point.core.flow.investigationKey(
                        CapabilityId("qr-content"),
                        com.point.core.flow.Focus("x", atomIds = listOf("a1")),
                    ) to com.point.core.flow.InvestigationState.FOUND.wire,
                ),
            ),
        )
        val vm = vm()
        vm.onShared("uri", "image/png")
        dispatcher.scheduler.advanceTimeBy(50)

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals(
            "идущее чтение не узнало, что на его вопрос уже ответили сильнее",
            listOf(CapabilityId("image-text")),
            enrichment.toldAnswered,
        )
    }

    /**
     * #1242: облако посмотрело на снимок и текста не увидело — «Текста на снимке не нашлось».
     * Идущее офлайн-чтение того же снимка это рубило на полуслове, и найденное им выбрасывалось
     * целиком: у объекта оставалось `not_found` от того, кто видит слабее. Пустой ответ одного
     * читателя не закрывает вопрос за тех, кто видит сильнее (`OcrAction.noTextFound`).
     */
    @Test fun `«не нашлось» не рубит идущее чтение — оно не ответ сильнее (#1242)`() = runTest(dispatcher) {
        enrichment.updates = listOf(EnrichmentUpdate(setOf(Feature.HAS_TEXT), emptyMap(), emptyList()))
        enrichment.stepDelayMs = 10_000
        resolver.result = ActionResult.Done(
            "Текста на снимке не нашлось",
            com.point.core.model.Findings(
                metadata = mapOf(
                    com.point.core.flow.investigationKey(CapabilityId("image-text")) to
                        com.point.core.flow.InvestigationState.NOT_FOUND.wire,
                ),
            ),
        )
        val vm = vm()
        vm.onShared("uri", "image/png")
        dispatcher.scheduler.advanceTimeBy(50)

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals(
            "чтение остановили пустым ответом другого читателя",
            emptyList<CapabilityId>(),
            enrichment.toldAnswered,
        )
    }

    @Test fun `«Выйти» стирает всё, что устройство знало про аккаунт и про свой компьютер (#472)`() = runTest(dispatcher) {

        val store = FakeAccountStore(TEST_ACCOUNT)
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        val circle = com.point.core.flow.InMemoryCircleStore()
        circle.save(listOf(com.point.core.flow.CircleDevice("d-pc", com.point.core.flow.DeviceKind.PC, "Ноутбук")))
        val vm = vm(account = store, circleStore = circle)

        vm.openDevices(); advanceUntilIdle()
        vm.signOut(); advanceUntilIdle()

        assertNull(store.current())
        assertNull(pcLinks.pc)
        assertTrue(pcCaps.cleared)

        // Запомненный круг принадлежит аккаунту и не переживает выхода (#1076).
        assertNull(circle.current())
        assertTrue(vm.ui.value.signIn is com.point.core.flow.SignIn.SignedOut)
    }

    @Test fun `компьютер в круге узнаётся экраном — и забывается с выходом`() = runTest(dispatcher) {

        // По этому знанию Point сам предлагает разрешить уведомления (#1449): прежде
        // разрешение пряталось строкой в «Моих устройствах», и стук не видел никто.
        val vm = vm(
            account = FakeAccountStore(TEST_ACCOUNT),
            accountClient = FakeCircleClient(listOf(
                com.point.core.flow.CircleDevice("d-pc", com.point.core.flow.DeviceKind.PC, "Ноутбук", key = "ключ-ПК"),
            )),
        )
        assertFalse(vm.ui.value.pcInCircle)

        vm.openDevices(); advanceUntilIdle()
        assertTrue("экран не узнал о компьютере в круге", vm.ui.value.pcInCircle)

        vm.signOut(); advanceUntilIdle()
        assertFalse("компьютер вышедшего аккаунта остался в круге", vm.ui.value.pcInCircle)
    }

    @Test fun `без компьютера в круге экран о нём не знает`() = runTest(dispatcher) {
        val vm = vm(
            account = FakeAccountStore(TEST_ACCOUNT),
            accountClient = FakeCircleClient(listOf(
                com.point.core.flow.CircleDevice("d2", com.point.core.flow.DeviceKind.PHONE, "Второй телефон"),
            )),
        )

        vm.openDevices(); advanceUntilIdle()

        assertFalse(vm.ui.value.pcInCircle)
    }

    @Test fun `ключ с компьютера доезжает до телефона и включает AI`() = runTest(dispatcher) {

        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.secretsReply = com.point.core.flow.SharedSecrets(aiKey = "sk-с-компьютера", at = 900)
        val vm = vm(
            account = FakeAccountStore(TEST_ACCOUNT),
            accountClient = FakeCircleClient(listOf(
                com.point.core.flow.CircleDevice("d-pc", com.point.core.flow.DeviceKind.PC, "Ноутбук", key = "ключ-ПК"),
            )),
        )

        vm.openDevices(); advanceUntilIdle()

        assertEquals("sk-с-компьютера", userKeys.saved?.apiKey)
        assertTrue("экран не узнал, что ключ появился", vm.ui.value.aiKeySet)
    }

    @Test fun `свой ключ не затирается пустым ответом компьютера`() = runTest(dispatcher) {

        userKeys.stored = com.point.core.flow.UserAiKeys.NONE
            .with(com.point.core.flow.UserAiKey("openrouter", "sk-мой", savedAt = 100))
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.secretsReply = com.point.core.flow.SharedSecrets(at = 900)
        val vm = vm(
            account = FakeAccountStore(TEST_ACCOUNT),
            accountClient = FakeCircleClient(listOf(
                com.point.core.flow.CircleDevice("d-pc", com.point.core.flow.DeviceKind.PC, "Ноутбук", key = "ключ-ПК"),
            )),
        )

        vm.openDevices(); advanceUntilIdle()

        assertEquals("ключ перезаписан пустым", null, userKeys.saved)
    }

    @Test fun `свой ключ уезжает на компьютер вместе с меткой`() = runTest(dispatcher) {
        userKeys.stored = com.point.core.flow.UserAiKeys.NONE
            .with(com.point.core.flow.UserAiKey("openrouter", "sk-мой", savedAt = 777))
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        val vm = vm(
            account = FakeAccountStore(TEST_ACCOUNT),
            accountClient = FakeCircleClient(listOf(
                com.point.core.flow.CircleDevice("d-pc", com.point.core.flow.DeviceKind.PC, "Ноутбук", key = "ключ-ПК"),
            )),
        )

        vm.openDevices(); advanceUntilIdle()

        assertEquals("sk-мой", pcTransport.sentSecrets?.aiKey)
        assertEquals(777L, pcTransport.sentSecrets?.at)
    }

    @Test fun `«Удалить аккаунт» уносит и аккаунт, и память об этом устройстве`() = runTest(dispatcher) {

        val client = FakeCircleClient()
        val store = FakeAccountStore(TEST_ACCOUNT)
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        val vm = vm(account = store, accountClient = client)

        vm.openDevices(); advanceUntilIdle()
        vm.deleteAccount(); advanceUntilIdle()

        assertTrue("сервер не получил приказа удалить аккаунт", client.deleted)
        assertNull(store.current())
        assertNull(pcLinks.pc)
        assertTrue(vm.ui.value.signIn is com.point.core.flow.SignIn.SignedOut)
    }

    @Test fun `не удалили — значит не удалили, и молчание сервера не стирает пропуск`() = runTest(dispatcher) {

        val client = FakeCircleClient().apply { deleteFails = true }
        val store = FakeAccountStore(TEST_ACCOUNT)
        val vm = vm(account = store, accountClient = client)

        vm.openDevices(); advanceUntilIdle()
        vm.deleteAccount(); advanceUntilIdle()

        assertNotNull("пропуск стёрт, хотя аккаунт цел", store.current())
        assertNotNull("экран промолчал о неудаче", vm.ui.value.devicesScreen?.error)
        assertNull(vm.ui.value.signIn)
    }

    @Test fun `круг устройств приезжает с сервера, а до него экран говорит о себе правду (#472)`() = runTest(dispatcher) {
        val client = FakeCircleClient(
            circle = listOf(
                com.point.core.flow.CircleDevice("d1", com.point.core.flow.DeviceKind.PHONE, "Pixel", self = true),
                com.point.core.flow.CircleDevice("d2", com.point.core.flow.DeviceKind.PC, "Ноутбук"),
            ),
        )
        val vm = vm(accountClient = client)

        vm.openDevices()

        assertEquals(1, vm.ui.value.devicesScreen?.devices?.size)
        assertEquals(true, vm.ui.value.devicesScreen?.loading)

        advanceUntilIdle()

        assertEquals(listOf("Pixel", "Ноутбук"), vm.ui.value.devicesScreen?.devices?.map { it.name })
        assertEquals(false, vm.ui.value.devicesScreen?.loading)
        vm.closeDevices()
    }

    @Test fun `молчание сервера не стирает того, что устройство знает про себя (#472)`() = runTest(dispatcher) {
        val vm = vm(accountClient = FakeCircleClient(circle = null))

        vm.openDevices(); advanceUntilIdle()

        assertEquals(1, vm.ui.value.devicesScreen?.devices?.size)
        assertTrue(vm.ui.value.devicesScreen?.error != null)
        assertEquals(false, vm.ui.value.devicesScreen?.loading)
        vm.closeDevices()
    }

    @Test fun `сервер молчит — телефон показывает последний запомненный круг, а не пустоту (#1076)`() = runTest(dispatcher) {
        val circle = com.point.core.flow.InMemoryCircleStore()
        circle.save(
            listOf(
                com.point.core.flow.CircleDevice("d1", com.point.core.flow.DeviceKind.PHONE, "Pixel", self = true),
                com.point.core.flow.CircleDevice("d2", com.point.core.flow.DeviceKind.PC, "Ноутбук"),
            ),
        )
        val vm = vm(circleStore = circle, accountClient = FakeCircleClient(circle = null))

        vm.openDevices(); advanceUntilIdle()

        // Честная строка об операции остаётся, но незнание не выдаётся за одиночество.
        assertNotNull(vm.ui.value.devicesScreen?.error)
        assertEquals(listOf("Pixel", "Ноутбук"), vm.ui.value.devicesScreen?.devices?.map { it.name })
        vm.closeDevices()
    }

    @Test fun `успешный ответ сервера остаётся кругом в памяти телефона (#1076)`() = runTest(dispatcher) {
        val circle = com.point.core.flow.InMemoryCircleStore()
        val vm = vm(
            circleStore = circle,
            accountClient = FakeCircleClient(
                circle = listOf(
                    com.point.core.flow.CircleDevice("d1", com.point.core.flow.DeviceKind.PHONE, "Pixel", self = true),
                    com.point.core.flow.CircleDevice("d2", com.point.core.flow.DeviceKind.PC, "Ноутбук"),
                ),
            ),
        )

        vm.openDevices(); advanceUntilIdle()

        assertEquals(listOf("d1", "d2"), circle.current()?.map { it.id })

        // Список от сервера только что — проверенный; запомненный таким не считается.
        assertEquals(true, vm.ui.value.devicesScreen?.checkedNow)
        vm.closeDevices()
    }

    @Test fun `отключённое устройство не переживает отключения в памяти круга (#1076)`() = runTest(dispatcher) {
        val circle = com.point.core.flow.InMemoryCircleStore()
        val client = FakeCircleClient(
            circle = listOf(
                com.point.core.flow.CircleDevice("d1", com.point.core.flow.DeviceKind.PHONE, "Pixel", self = true),
                com.point.core.flow.CircleDevice("d2", com.point.core.flow.DeviceKind.PC, "Ноутбук", key = "ключ-ПК"),
            ),
        )
        pcLinks.pc = com.point.core.flow.LinkedPc("d2", "Ноутбук", "ключ-ПК")
        val vm = vm(circleStore = circle, accountClient = client)
        vm.openDevices(); advanceUntilIdle()

        // Сервер отключил компьютер — и тут же замолчал: повторное чтение круга не дошло.
        client.unreachableAfterRevoke = true
        vm.revokeDevice("d2"); advanceUntilIdle()

        assertEquals("d2", client.revoked)
        assertNotNull(vm.ui.value.devicesScreen?.error)

        // «Компьютера в круге больше нет» — знание, и оно не ждёт следующего ответа сервера:
        // ни в памяти, ни на экране, ни в связке с компьютером отключённого нет.
        assertEquals(listOf("d1"), circle.current()?.map { it.id })
        assertEquals(listOf("Pixel"), vm.ui.value.devicesScreen?.devices?.map { it.name })
        assertNull(pcLinks.pc)
        vm.closeDevices()
    }

    @Test fun `офлайн «Отключить» не делает запомненный круг проверенным, пока сервер молчит (#1076)`() = runTest(dispatcher) {
        val circle = com.point.core.flow.InMemoryCircleStore()
        circle.save(
            listOf(
                com.point.core.flow.CircleDevice("d1", com.point.core.flow.DeviceKind.PHONE, "Pixel", self = true),
                com.point.core.flow.CircleDevice("d2", com.point.core.flow.DeviceKind.PC, "Ноутбук", System.currentTimeMillis() - 40_000),
            ),
        )
        val client = FakeCircleClient(circle = null).apply { revokeHangs = true }
        val vm = vm(circleStore = circle, accountClient = client)
        vm.openDevices(); advanceUntilIdle()
        assertEquals(false, vm.ui.value.devicesScreen?.checkedNow)

        vm.revokeDevice("d2"); advanceUntilIdle()

        // Ошибка прошлой операции погасла с началом новой, список всё тот же — из памяти.
        // Свежесть — свойство списка: «на связи» не возвращается оттого, что ошибки нет.
        val screen = vm.ui.value.devicesScreen!!
        assertNull(screen.error)
        assertEquals(true, screen.busy)
        assertEquals(listOf("Pixel", "Ноутбук"), screen.devices.map { it.name })
        assertEquals(false, screen.checkedNow)
        vm.closeDevices()
    }

    @Test fun `человек ушёл с экрана, пока шло «Отключить» — память круга теряет одно устройство (#1076)`() = runTest(dispatcher) {
        val circle = com.point.core.flow.InMemoryCircleStore()
        val client = FakeCircleClient(
            circle = listOf(
                com.point.core.flow.CircleDevice("d1", com.point.core.flow.DeviceKind.PHONE, "Pixel", self = true),
                com.point.core.flow.CircleDevice("d2", com.point.core.flow.DeviceKind.PC, "Ноутбук", key = "ключ-ПК"),
            ),
        )
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        client.revokeGate = gate
        client.unreachableAfterRevoke = true
        val vm = vm(circleStore = circle, accountClient = client)
        vm.openDevices(); advanceUntilIdle()

        vm.revokeDevice("d2"); advanceUntilIdle()

        // Человек нажал «Отключить» и вышел, не дожидаясь сервера. Экрана больше нет —
        // знание о круге есть, и строить его не из чего, кроме памяти телефона.
        vm.closeDevices()
        gate.complete(Unit); advanceUntilIdle()

        assertEquals(listOf("d1"), circle.current()?.map { it.id })
        assertNull(pcLinks.pc)
    }

    @Test fun `памяти круга нет, человек ушёл с экрана — отключённый компьютер всё равно уходит из связки (#1076)`() = runTest(dispatcher) {

        // Телефон, у которого шифрованное хранилище круга не создалось: `current()` молчит
        // всегда. Это не выдумка проверки, а рабочее состояние `EncryptedCircleStore`.
        val circle = ForgetfulCircleStore()
        val client = FakeCircleClient(
            circle = listOf(
                com.point.core.flow.CircleDevice("d1", com.point.core.flow.DeviceKind.PHONE, "Pixel", self = true),
                com.point.core.flow.CircleDevice("d2", com.point.core.flow.DeviceKind.PC, "Ноутбук", key = "ключ-ПК"),
            ),
        )
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        client.revokeGate = gate
        client.unreachableAfterRevoke = true
        val vm = vm(circleStore = circle, accountClient = client)
        vm.openDevices(); advanceUntilIdle()

        vm.revokeDevice("d2"); advanceUntilIdle()

        // Человек отключил компьютер и вышел, не дождавшись сервера, а сервер после этого
        // замолчал. Памяти круга нет — прежний круг остаётся тем, что человек видел, нажимая
        // «Отключить»; из пустого экрана он не строится, иначе отключённый компьютер остался
        // бы связанным с телефоном.
        vm.closeDevices()
        gate.complete(Unit); advanceUntilIdle()

        assertNull(pcLinks.pc)
    }

    @Test fun `одно отключение не пишет связку с компьютером в два голоса (#1076)`() = runTest(dispatcher) {
        val circle = com.point.core.flow.InMemoryCircleStore()
        val client = FakeCircleClient(
            circle = listOf(
                com.point.core.flow.CircleDevice("d1", com.point.core.flow.DeviceKind.PHONE, "Pixel", self = true),
                com.point.core.flow.CircleDevice("d2", com.point.core.flow.DeviceKind.PC, "Ноутбук", 40_000L, key = "ключ-ПК"),
                com.point.core.flow.CircleDevice("d3", com.point.core.flow.DeviceKind.PHONE, "Старый телефон", 30_000L),
            ),
        )
        pcTransport.capsDelayMs = 10
        val vm = vm(circleStore = circle, accountClient = client)
        vm.openDevices(); advanceUntilIdle()
        pcTransport.capsOverlapped = false

        // Отключается не компьютер: круг узнаётся дважды подряд — своё знание об отключении
        // и уточнение сервера. Пока эти два знания уходили работать вдогонку, связку с
        // компьютером писали оба разом, и кто победит, решал порядок ответов сети.
        vm.revokeDevice("d3"); advanceUntilIdle()

        assertEquals(false, pcTransport.capsOverlapped)
        assertEquals(com.point.core.flow.LinkedPc("d2", "Ноутбук", "ключ-ПК"), pcLinks.pc)
        assertEquals(listOf("d1", "d2"), circle.current()?.map { it.id })
        vm.closeDevices()
    }

    @Test fun `человек вышел, пока ответ о круге шёл — вышедший телефон круга не помнит (#1076)`() = runTest(dispatcher) {
        val circle = com.point.core.flow.InMemoryCircleStore()
        val client = FakeCircleClient(
            circle = listOf(
                com.point.core.flow.CircleDevice("d1", com.point.core.flow.DeviceKind.PHONE, "Pixel", self = true),
                com.point.core.flow.CircleDevice("d2", com.point.core.flow.DeviceKind.PC, "Ноутбук", 40_000L, key = "ключ-ПК"),
                com.point.core.flow.CircleDevice("d3", com.point.core.flow.DeviceKind.PHONE, "Старый телефон", 30_000L),
            ),
        )
        val vm = vm(circleStore = circle, accountClient = client)
        vm.openDevices(); advanceUntilIdle()
        assertEquals(com.point.core.flow.LinkedPc("d2", "Ноутбук", "ключ-ПК"), pcLinks.pc)

        // Отключён старый телефон. Отключить сервер успел, а уточняющий вопрос о круге
        // застрял в пути — тот самый молчащий сервер, из-за которого карточку и завели.
        val onTheWay = kotlinx.coroutines.CompletableDeferred<Unit>()
        client.circleGate = onTheWay
        vm.revokeDevice("d3"); advanceUntilIdle()

        // Ждать человеку нечего: кнопки на экране снова живые — и он жмёт «Выйти».
        assertEquals(false, vm.ui.value.devicesScreen?.busy)
        vm.signOut(); advanceUntilIdle()
        assertNull(circle.current())
        assertNull(pcLinks.pc)

        // Ответ дошёл, когда аккаунта уже нет. Круг принадлежит аккаунту: учить некого.
        // Иначе вышедший телефон снова помнит чужой компьютер и снова с ним связан.
        onTheWay.complete(Unit); advanceUntilIdle()

        assertNull(circle.current())
        assertNull(pcLinks.pc)
    }

    @Test fun `круг устройств встаёт поверх настроек, а не вместо них (#544)`() = runTest(dispatcher) {

        val vm = vm(account = FakeAccountStore(TEST_ACCOUNT))

        vm.openKeySettings(); advanceUntilIdle()
        vm.openDevices(); advanceUntilIdle()

        assertNotNull("настройки погасли под кругом устройств", vm.ui.value.keyScreen)
        assertNotNull(vm.ui.value.devicesScreen)
        vm.closeDevices()
    }

    @Test fun `«назад» из круга устройств возвращает в настройки, а из них — на «Недавнее» (#544)`() =
        runTest(dispatcher) {

            val vm = vm(account = FakeAccountStore(TEST_ACCOUNT))
            vm.openKeySettings(); advanceUntilIdle()
            vm.openDevices(); advanceUntilIdle()

            assertTrue(vm.onBack())
            assertNull("круг не закрылся — «назад» ушёл мимо верхнего экрана", vm.ui.value.devicesScreen)
            assertNotNull("настройки закрылись вместе с кругом", vm.ui.value.keyScreen)

            assertTrue(vm.onBack())
            assertNull(vm.ui.value.keyScreen)
        }

    @Test fun `без аккаунта раздел устройств поднимает вход, не теряя настроек (#544)`() = runTest(dispatcher) {

        val vm = vm(account = FakeAccountStore(null))
        vm.openKeySettings(); advanceUntilIdle()

        vm.openDevices(); advanceUntilIdle()

        assertTrue(vm.ui.value.signIn is com.point.core.flow.SignIn.SignedOut)
        assertNotNull(vm.ui.value.keyScreen)

        assertTrue(vm.onBack())
        assertNull(vm.ui.value.signIn)
        assertNotNull("вход увёл человека из настроек вместо возврата в них", vm.ui.value.keyScreen)
    }

    @Test fun `начатый вход спрашивает сервер, чем он кончился (#561)`() = runTest(dispatcher) {
        val client = CountingSignInClient(readyAfter = 3)
        val vm = vm(account = FakeAccountStore(null), accountClient = client)
        vm.openKeySettings(); advanceUntilIdle()
        vm.openDevices(); advanceUntilIdle()

        vm.signIn(); advanceUntilIdle()

        assertEquals("вход начат один раз", 1, client.starts)
        assertTrue("опрос сессии не ушёл ни разу", client.polls > 0)
    }

    @Test fun `удачный вход сохраняет пропуск и закрывает свой экран сам (#561)`() = runTest(dispatcher) {
        val store = FakeAccountStore(null)
        val vm = vm(account = store, accountClient = CountingSignInClient(readyAfter = 2))
        vm.openKeySettings(); advanceUntilIdle()
        vm.openDevices(); advanceUntilIdle()
        assertTrue("дверь входа обязана стоять — иначе нечего закрывать", vm.ui.value.signIn is com.point.core.flow.SignIn.SignedOut)

        vm.signIn(); advanceUntilIdle()

        assertNotNull("пропуск устройства обязан лечь в хранилище", store.current())
        assertNull("экран входа обязан закрыться сам", vm.ui.value.signIn)
        assertNotNull("под дверью — круг устройств, ради которого её открывали", vm.ui.value.devicesScreen)
    }

    @Test fun `вход, начатый до смерти экрана, дожимается вернувшимся человеком (#561)`() = runTest(dispatcher) {
        val store = FakeAccountStore(null)
        val logins = com.point.core.flow.InMemoryPendingLogins()
        val client = CountingSignInClient(readyAfter = Int.MAX_VALUE)
        val first = vm(account = store, accountClient = client, pendingLogins = logins)
        first.openDevices(); advanceUntilIdle()
        first.signIn(); dispatcher.scheduler.advanceTimeBy(5_000)
        first.endFlow(); advanceUntilIdle()
        assertNull(store.current())
        assertNotNull("начатый вход обязан пережить экран", logins.current())

        client.readyNow()
        val returned = vm(account = store, accountClient = client, pendingLogins = logins)
        returned.resumeSignIn(); advanceUntilIdle()

        assertEquals("второго входа человек не начинал", 1, client.starts)
        assertNotNull("вернувшийся человек обязан оказаться вошедшим", store.current())
        assertNull("законченный вход не остаётся лежать на устройстве", logins.current())
        assertNull("своего экрана дожатый вход не поднимает", returned.ui.value.signIn)
    }

    @Test fun `возврат без начатого входа не идёт в сеть (#561)`() = runTest(dispatcher) {
        val client = CountingSignInClient()
        val vm = vm(account = FakeAccountStore(null), accountClient = client)

        vm.resumeSignIn(); advanceUntilIdle()

        assertEquals(0, client.starts)
        assertEquals(0, client.polls)
        assertNull(vm.ui.value.signIn)
    }

    @Test fun `отмена входа гасит опрос и снимает начатый вход (#561)`() = runTest(dispatcher) {
        val logins = com.point.core.flow.InMemoryPendingLogins()
        val client = CountingSignInClient(readyAfter = Int.MAX_VALUE)
        val vm = vm(account = FakeAccountStore(null), accountClient = client, pendingLogins = logins)
        vm.openDevices(); advanceUntilIdle()
        vm.signIn(); dispatcher.scheduler.advanceTimeBy(5_000)
        val pollsWhenCancelled = client.polls
        assertTrue("опрос обязан идти — иначе гасить нечего", pollsWhenCancelled > 0)

        vm.cancelSignIn(); advanceUntilIdle()

        assertEquals("опрос продолжился после отмены", pollsWhenCancelled, client.polls)
        assertNull("снятый вход не дожимается на возврате", logins.current())
        assertTrue(vm.ui.value.signIn is com.point.core.flow.SignIn.SignedOut)

        vm.resumeSignIn(); advanceUntilIdle()
        assertEquals("отменённый вход ожил на возврате", pollsWhenCancelled, client.polls)
    }

    @Test fun `отозванное устройство узнаёт об этом от сервера и показывает вход (#472)`() = runTest(dispatcher) {

        val store = FakeAccountStore(TEST_ACCOUNT)
        val vm = vm(account = store, accountClient = FakeCircleClient(gone = true))

        vm.openDevices(); advanceUntilIdle()

        assertNull(store.current())
        assertEquals(
            com.point.core.flow.ACCOUNT_REVOKED,
            vm.ui.value.signIn,
        )
    }

    @Test fun `отключили само это устройство — дверь входа поднимается тут же (#472)`() = runTest(dispatcher) {

        val store = FakeAccountStore(TEST_ACCOUNT)
        val client = FakeCircleClient()
        val vm = vm(account = store, accountClient = client)
        vm.openDevices(); advanceUntilIdle()

        vm.revokeDevice(TEST_ACCOUNT.deviceId); advanceUntilIdle()

        assertEquals(TEST_ACCOUNT.deviceId, client.revoked)
        assertNull(store.current())
        assertTrue(vm.ui.value.signIn is com.point.core.flow.SignIn.SignedOut)
    }

    @Test fun `чужое устройство отключается, а это остаётся в аккаунте (#472)`() = runTest(dispatcher) {
        val store = FakeAccountStore(TEST_ACCOUNT)
        val client = FakeCircleClient(
            circle = listOf(
                com.point.core.flow.CircleDevice("d1", com.point.core.flow.DeviceKind.PHONE, "Pixel", self = true),
                com.point.core.flow.CircleDevice("d2", com.point.core.flow.DeviceKind.PC, "Ноутбук"),
            ),
        )
        val vm = vm(account = store, accountClient = client)
        vm.openDevices(); advanceUntilIdle()

        vm.revokeDevice("d2"); advanceUntilIdle()

        assertEquals("d2", client.revoked)
        assertNotNull(store.current())
        assertEquals(listOf("Pixel"), vm.ui.value.devicesScreen?.devices?.map { it.name })
        vm.closeDevices()
    }

    @Test fun `убранная запись уходит из «Недавнего», соседняя остаётся (#543)`() = runTest(dispatcher) {
        history.entries += historyEntry("a", "чек.jpg")
        history.entries += historyEntry("b", "смета.pdf")
        val vm = vm()
        vm.loadRecent(); advanceUntilIdle()

        vm.removeFromHistory("a"); advanceUntilIdle()

        assertEquals(listOf("a"), history.removed)
        assertEquals(listOf("b"), vm.recent.value.map { it.id })
    }

    private fun historyEntry(id: String, name: String) = HistoryEntry(
        id = id,
        mime = "image/jpeg",
        kind = ObjectKind.IMAGE,
        name = name,
        epochMillis = 1L,
        ref = ScratchRef("/scratch/$id"),
    )

    @Test fun `a paired Home visit lights the from-PC banner, throttled, and pull opens the flow (#161)`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = listOf(com.point.core.flow.PcOutboxEntry(1, mapOf("name" to "чек.jpg", "mime" to "image/jpeg")))
        val vm = vm()

        vm.loadRecent(); advanceUntilIdle()
        assertEquals(1, vm.fromPcCount.value)
        vm.loadRecent(); advanceUntilIdle()
        assertEquals(1, pcTransport.outboxFetches)

        vm.pullFromPc(); advanceUntilIdle()
        assertEquals(ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
        assertEquals(listOf(1), pcTransport.acked)
        assertEquals(0, vm.fromPcCount.value)
    }

    @Test fun `pull uses the CURRENT PC outbox, not a stale throttled snapshot (#161)`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = listOf(com.point.core.flow.PcOutboxEntry(1, mapOf("name" to "old.txt", "mime" to "text/plain")))
        val vm = vm()
        vm.loadRecent(); advanceUntilIdle()

        pcTransport.outbox = listOf(
            com.point.core.flow.PcOutboxEntry(1, mapOf("name" to "old.txt", "mime" to "text/plain")),
            com.point.core.flow.PcOutboxEntry(2, mapOf("name" to "new.txt", "mime" to "text/plain")),
        )
        vm.pullFromPc(); advanceUntilIdle()

        assertEquals(listOf(1, 2), pcTransport.acked)
    }

    @Test fun `closing the devices screen refreshes the from-PC banner for Home (#161)`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = listOf(com.point.core.flow.PcOutboxEntry(2, mapOf("name" to "a.txt", "mime" to "text/plain")))
        val vm = vm()

        vm.openDevices(); advanceUntilIdle()
        vm.closeDevices(); advanceUntilIdle()

        assertEquals(1, vm.fromPcCount.value)
    }

    @Test fun `a pulled entry carrying a PC intent runs that action after ingest (#161 v2)`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = listOf(
            com.point.core.flow.PcOutboxEntry(1, mapOf("name" to "т.txt", "mime" to "text/plain", "pc.action" to "call")),
        )
        val vm = vm(caps = mapOf(CapabilityId("call") to setOf(Intent.OPEN)))
        vm.loadRecent(); advanceUntilIdle()

        resolver.lastAmendment = "__unset__"
        vm.pullFromPc(); advanceUntilIdle()

        assertEquals(null, resolver.lastAmendment)
        assertEquals(listOf(1), pcTransport.acked)
    }

    @Test fun `названного компьютером действия на телефоне нет — объект открыт, человек предупреждён`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = listOf(
            com.point.core.flow.PcOutboxEntry(1, mapOf("name" to "т.txt", "mime" to "text/plain", "pc.action" to "видеомонтаж")),
        )
        val vm = vm()
        vm.loadRecent(); advanceUntilIdle()

        vm.pullFromPc(); advanceUntilIdle()

        assertTrue("объект обязан остаться открытым", vm.ui.value.frame != null)
        assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)
        assertEquals("Компьютер попросил действие, которого в Point нет", vm.ui.value.message)
    }

    @Test fun `компьютер из круга становится известен сам — сопряжения нет вовсе`() = runTest(dispatcher) {

        val vm = vm(
            accountClient = FakeCircleClient(
                circle = listOf(
                    com.point.core.flow.CircleDevice("d1", com.point.core.flow.DeviceKind.PHONE, "Pixel", self = true),
                    com.point.core.flow.CircleDevice(
                        "d2", com.point.core.flow.DeviceKind.PC, "Ноутбук", lastSeenMillis = 5, key = "ключ-ПК",
                    ),
                ),
            ),
        )

        vm.openDevices(); advanceUntilIdle()

        assertEquals("d2", pcLinks.pc?.deviceId)
        assertEquals("ключ-ПК", pcLinks.pc?.key)
        assertEquals(listOf("pc-open"), pcCaps.saved?.map { it.id })
        assertTrue(pcTransport.pushedPhoneCaps.any { it.id == "call" })
        vm.closeDevices()
    }

    @Test fun `компьютер ушёл из круга — память о нём уходит вместе с ним`() = runTest(dispatcher) {

        pcLinks.pc = com.point.core.flow.LinkedPc("d2", "Ноутбук", "ключ-ПК")
        val vm = vm(
            accountClient = FakeCircleClient(
                circle = listOf(
                    com.point.core.flow.CircleDevice("d1", com.point.core.flow.DeviceKind.PHONE, "Pixel", self = true),
                ),
            ),
        )

        vm.openDevices(); advanceUntilIdle()

        assertNull(pcLinks.pc)
        assertTrue(pcCaps.cleared)
        assertNull("это не отказ, а факт круга", vm.ui.value.devicesScreen?.error)
        vm.closeDevices()
    }

    @Test fun `круг не приехал — то, что телефон знает про компьютер, не стирается`() = runTest(dispatcher) {

        pcLinks.pc = com.point.core.flow.LinkedPc("d2", "Ноутбук", "ключ-ПК")
        val vm = vm(accountClient = FakeCircleClient(circle = null))

        vm.openDevices(); advanceUntilIdle()

        assertEquals("d2", pcLinks.pc?.deviceId)
        vm.closeDevices()
    }

    @Test fun `a failed download keeps the entries un-acked (#161)`() = runTest(dispatcher) {
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")
        pcTransport.outbox = listOf(com.point.core.flow.PcOutboxEntry(1, mapOf("name" to "a.txt", "mime" to "text/plain")))
        pcTransport.downloadOk = false
        val vm = vm()
        vm.loadRecent(); advanceUntilIdle()

        vm.pullFromPc(); advanceUntilIdle()

        assertTrue(pcTransport.acked.isEmpty())
        assertEquals(1, vm.fromPcCount.value)
    }

    @Test fun `opening the devices screen refreshes the cached remote actions (#80 v2)`() = runTest(dispatcher) {
        val vm = vm()
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Ноутбук", "ключ-ПК")

        vm.openDevices(); advanceUntilIdle()

        assertEquals(listOf("pc-open"), pcCaps.saved?.map { it.id })
        vm.closeDevices()
    }

    @Test fun `обрезанный набор доносит до экрана настоящее число файлов`() = runTest(dispatcher) {

        store.content = CollectionContent(
            shown = (1..2).map { PointObject("f$it", "text/plain", ScratchRef("/f$it"), ObjectState(ObjectKind.TEXT)) },
            total = 1340,
        )
        val vm = vm()

        vm.onSharedMultiple(listOf("a", "b")); advanceUntilIdle()

        assertEquals(2, vm.ui.value.frame?.items?.size)
        assertEquals(1340, vm.ui.value.frame?.itemsTotal)
        assertEquals(false, vm.ui.value.frame?.itemsTotalAtLeast)
    }

    @Test fun `onItem drills into a collection item as a new frame`() = runTest(dispatcher) {
        val vm = vm()
        vm.onSharedMultiple(listOf("a", "b")); advanceUntilIdle()
        assertEquals(ObjectKind.COLLECTION, vm.ui.value.frame?.obj?.state?.kind)

        vm.onItem(PointObject("item", "image/png", ScratchRef("/i"), ObjectState(ObjectKind.IMAGE)))
        advanceUntilIdle()

        assertEquals(ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
    }

    /**
     * Перестановка страниц — знание набора (#1207): список на экране меняется сразу, порядок
     * ложится в сам объект-набор и доезжает до журнала — его прочтут «В Excel» и «Сканировать
     * в PDF», а после возврата к набору он не потеряется.
     */
    @Test fun `перестановка страницы меняет список и становится знанием набора`() = runTest(dispatcher) {
        fun page(name: String) = PointObject(
            name, "image/jpeg", ScratchRef("/$name"), ObjectState(ObjectKind.IMAGE), mapOf("name" to name),
        )
        store.content = CollectionContent(shown = listOf(page("1.jpg"), page("2.jpg"), page("3.jpg")), total = 3)
        val vm = vm()
        vm.onSharedMultiple(listOf("a", "b", "c")); advanceUntilIdle()

        vm.moveItem(page("3.jpg"), -1); advanceUntilIdle()

        val frame = vm.ui.value.frame!!
        assertEquals(listOf("1.jpg", "3.jpg", "2.jpg"), frame.items.map { it.metadata["name"] })
        assertEquals(
            listOf("1.jpg", "3.jpg", "2.jpg"),
            com.point.core.flow.collectionOrder(frame.obj.metadata),
        )
        assertEquals(
            "порядок доехал до журнала",
            listOf("1.jpg", "3.jpg", "2.jpg"),
            com.point.core.flow.collectionOrder(snapshot.saved.last().first().metadata),
        )

        // Второй шаг заменяет порядок, а не спорит с первым.
        vm.moveItem(page("3.jpg"), -1); advanceUntilIdle()
        val again = vm.ui.value.frame!!
        assertEquals(listOf("3.jpg", "1.jpg", "2.jpg"), com.point.core.flow.collectionOrder(again.obj.metadata))
        assertTrue(again.obj.metadata.keys.none { it.startsWith(com.point.core.flow.META_COLLECTION_ORDER + ".") })
    }

    /**
     * Порядок страниц разложенного PDF — знание набора страниц, не документа (#1207):
     * `landFindings` разнёс бы его и в исходник кадра, и в карточку PDF в «Недавнем».
     */
    @Test fun `порядок страниц не утекает в исходник набора`() = runTest(dispatcher) {
        fun page(name: String) = PointObject(
            name, "image/png", ScratchRef("/$name"), ObjectState(ObjectKind.IMAGE), mapOf("name" to name),
        )
        val born = PointObject(
            "in:pages", "inode/directory", ScratchRef("/pages"), ObjectState(ObjectKind.COLLECTION),
            mapOf("name" to "Страницы"), sourceObjects = listOf("in"),
        )
        resolver.result = ActionResult.Done(
            "Страницы — готово",
            com.point.core.model.Findings(
                objects = listOf(born),
                relations = listOf(
                    com.point.core.model.Relation(born.id, com.point.core.model.RelationType.DERIVED_FROM, "in"),
                ),
            ),
        )
        store.kind = ObjectKind.PDF
        store.content = CollectionContent(shown = listOf(page("1.png"), page("2.png")), total = 2)
        val vm = vm()
        vm.onShared("uri", "application/pdf"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()
        vm.onFound(vm.ui.value.frame!!.found.single()); advanceUntilIdle()
        assertEquals(ObjectKind.COLLECTION, vm.ui.value.frame?.obj?.state?.kind)

        vm.moveItem(page("2.png"), -1); advanceUntilIdle()

        val key = com.point.core.flow.META_COLLECTION_ORDER
        assertEquals(listOf("2.png", "1.png"), com.point.core.flow.collectionOrder(vm.ui.value.frame!!.obj.metadata))
        assertTrue("набор доехал до «Недавнего» со своим порядком", history.updated.any { it.id == born.id && key in it.metadata })

        vm.onBack()
        val pdf = vm.ui.value.frame!!
        assertEquals("in", pdf.obj.id)
        assertNull("порядок страниц — не знание PDF", pdf.obj.metadata[key])
        assertTrue("в «Недавнее» PDF с порядком не уезжал", history.updated.none { it.id == "in" && key in it.metadata })
        assertTrue(snapshot.saved.last().none { it.id == "in" && key in it.metadata })
    }

    @Test fun `страницу не увести за край списка`() = runTest(dispatcher) {
        fun page(name: String) = PointObject(
            name, "image/jpeg", ScratchRef("/$name"), ObjectState(ObjectKind.IMAGE), mapOf("name" to name),
        )
        store.content = CollectionContent(shown = listOf(page("1.jpg"), page("2.jpg")), total = 2)
        val vm = vm()
        vm.onSharedMultiple(listOf("a", "b")); advanceUntilIdle()

        vm.moveItem(page("1.jpg"), -1); advanceUntilIdle()

        val frame = vm.ui.value.frame!!
        assertEquals(listOf("1.jpg", "2.jpg"), frame.items.map { it.metadata["name"] })
        assertNull(frame.obj.metadata[com.point.core.flow.META_COLLECTION_ORDER])
    }

    @Test fun `objects found by enrichment land on the frame`() = runTest(dispatcher) {
        val vm = vm()
        val waybill = PointObject(
            "o:id", "text/plain", ValueRef("20 4514 9154 9395"),
            ObjectState(ObjectKind.of("Identifier")),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(emptySet(), emptyMap(), emptyList(), listOf(waybill), emptyList()),
        )

        vm.onShared("/parcel.jpg", "image/jpeg"); advanceUntilIdle()

        assertEquals(listOf("20 4514 9154 9395"), vm.ui.value.frame?.found?.map { it.uri.value })
    }

    @Test fun `the same object arriving twice stays one node`() = runTest(dispatcher) {

        val vm = vm()
        val addr = PointObject(
            "o:address", "text/plain", ValueRef("Київ"),
            ObjectState(ObjectKind.of("Address"), setOf(Feature.HAS_ADDRESS)),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(emptySet(), emptyMap(), emptyList(), listOf(addr), emptyList()),
            EnrichmentUpdate(emptySet(), emptyMap(), emptyList(), listOf(addr, addr), emptyList()),
        )

        vm.onShared("/parcel.jpg", "image/jpeg"); advanceUntilIdle()

        assertEquals(1, vm.ui.value.frame?.found?.size)
    }

    @Test fun `tapping a found object opens it as a frame of its own`() = runTest(dispatcher) {
        val vm = vm()
        val addr = PointObject(
            "o:address", "text/plain", ValueRef("Відділення №9"),
            ObjectState(ObjectKind.of("Address"), setOf(Feature.HAS_ADDRESS)),
        )
        enrichment.updates = listOf(
            EnrichmentUpdate(emptySet(), emptyMap(), emptyList(), listOf(addr), emptyList()),
        )
        vm.onShared("/parcel.jpg", "image/jpeg"); advanceUntilIdle()

        vm.onFound(addr); advanceUntilIdle()

        assertEquals("Відділення №9", vm.ui.value.frame?.obj?.uri?.value)
        assertEquals(ObjectKind.of("Address"), vm.ui.value.frame?.obj?.state?.kind)
    }

    @Test fun `an object the frame never found is not an open door`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("/parcel.jpg", "image/jpeg"); advanceUntilIdle()
        val before = vm.ui.value.frame?.obj?.id

        vm.onFound(PointObject("stranger", "text/plain", ValueRef("x"), ObjectState(ObjectKind.of("Address"))))
        advanceUntilIdle()

        assertEquals(before, vm.ui.value.frame?.obj?.id)
    }

    @Test fun `a fact the object already knows is not overwritten by a later reading`() = runTest(dispatcher) {

        val vm = vm()
        enrichment.updates = listOf(
            EnrichmentUpdate(emptySet(), mapOf("entity.address" to "первое"), emptyList()),
            EnrichmentUpdate(emptySet(), mapOf("entity.address" to "второе"), emptyList()),
        )

        vm.onShared("/x.jpg", "image/jpeg"); advanceUntilIdle()

        assertEquals("первое", vm.ui.value.frame?.obj?.metadata?.get("entity.address"))
    }

    @Test fun `the pointer to recognised text still refreshes`() = runTest(dispatcher) {

        val vm = vm()
        enrichment.updates = listOf(
            EnrichmentUpdate(emptySet(), mapOf(com.point.core.flow.META_OCR_TEXT_REF to "/scratch/a.txt"), emptyList()),
            EnrichmentUpdate(emptySet(), mapOf(com.point.core.flow.META_OCR_TEXT_REF to "/scratch/b.txt"), emptyList()),
        )

        vm.onShared("/x.jpg", "image/jpeg"); advanceUntilIdle()

        assertEquals("/scratch/b.txt", vm.ui.value.frame?.obj?.metadata?.get(com.point.core.flow.META_OCR_TEXT_REF))
    }

    private fun cardWithQr(
        objects: List<PointObject> = emptyList(),
        relations: List<com.point.core.model.Relation> = emptyList(),
    ) = EnrichmentUpdate(
        setOf(Feature.HAS_QR),
        mapOf("entity.qr" to "https://example.org/vcard/17"),
        emptyList(),
        objects,
        relations,
    )

    private fun understood(vararg facts: Pair<String, String>) = ActionResult.Success(
        ResultObject(
            ObjectKind.IMAGE, "image/jpeg", ScratchRef("/in"),
            mapOf(*facts) + ("op" to "understand"),
        ),
    )

    @Test fun `локально найденный QR остаётся при объекте после облачного «Понять»`() = runTest(dispatcher) {

        enrichment.updates = listOf(cardWithQr())
        enrichment.understandsOnce = true
        resolver.result = understood("entity.phone" to "+380671234567")
        val vm = vm()
        vm.onShared("/card.jpg", "image/jpeg"); advanceUntilIdle()
        assertTrue(vm.ui.value.frame?.obj?.state?.has(Feature.HAS_QR) == true)

        vm.onBubble(bubble(title = "Понять")); advanceUntilIdle()

        val obj = vm.ui.value.frame?.obj
        assertTrue("QR обязан пережить шаг", obj?.state?.has(Feature.HAS_QR) == true)
        assertEquals("https://example.org/vcard/17", obj?.metadata?.get("entity.qr"))

        assertEquals("+380671234567", obj?.metadata?.get("entity.phone"))
    }

    @Test fun `найденное внутри объекта переживает шаг вместе со связями`() = runTest(dispatcher) {
        val waybill = PointObject(
            "o:id", "text/plain", ValueRef("20 4514 9154 9395"),
            ObjectState(ObjectKind.of("Identifier")),
        )
        val foundIn = com.point.core.model.Relation(
            "o:id", com.point.core.model.RelationType.FOUND_IN, "in",
        )
        enrichment.updates = listOf(cardWithQr(listOf(waybill), listOf(foundIn)))
        enrichment.understandsOnce = true
        resolver.result = understood("entity.phone" to "+380671234567")
        val vm = vm()
        vm.onShared("/parcel.jpg", "image/jpeg"); advanceUntilIdle()

        vm.onBubble(bubble(title = "Понять")); advanceUntilIdle()

        assertEquals(listOf("20 4514 9154 9395"), vm.ui.value.frame?.found?.map { it.uri.value })
        assertEquals(listOf(foundIn), vm.ui.value.frame?.relations)

        vm.onFound(waybill); advanceUntilIdle()
        assertEquals("20 4514 9154 9395", vm.ui.value.frame?.obj?.uri?.value)
    }

    @Test fun `понятое шагом доезжает до «Недавнего» — объект остаётся собой`() = runTest(dispatcher) {
        enrichment.updates = listOf(cardWithQr())
        enrichment.understandsOnce = true
        resolver.result = understood("entity.phone" to "+380671234567")
        val vm = vm()
        vm.onShared("/card.jpg", "image/jpeg"); advanceUntilIdle()

        vm.onBubble(bubble(title = "Понять")); advanceUntilIdle()

        assertEquals(history.recorded.single().id, history.updated.last().id)
        assertEquals("+380671234567", history.updated.last().metadata["entity.phone"])
        assertTrue(history.updated.last().state.has(Feature.HAS_QR))
    }

    @Test fun `спор двух чтений виден и после шага`() = runTest(dispatcher) {

        enrichment.updates = listOf(
            EnrichmentUpdate(
                emptySet(),
                mapOf(
                    "entity.address" to "вул. Сонячна, 15",
                    "entity.address" + com.point.core.flow.META_ALT_SUFFIX to
                        com.point.core.flow.altValue(listOf("вул. Сонячна, 15", "вул. Сонячна, 51")),
                ),
                emptyList(),
            ),
        )
        enrichment.understandsOnce = true
        resolver.result = understood("entity.phone" to "+380671234567")
        val vm = vm()
        vm.onShared("/card.jpg", "image/jpeg"); advanceUntilIdle()

        vm.onBubble(bubble(title = "Понять")); advanceUntilIdle()

        assertEquals("вул. Сонячна, 15", vm.ui.value.frame?.obj?.metadata?.get("entity.address"))
        assertEquals(
            listOf("вул. Сонячна, 15", "вул. Сонячна, 51"),
            com.point.core.flow.alternativesOf(vm.ui.value.frame?.obj?.metadata.orEmpty(), "entity.address"),
        )
    }

    @Test fun `новый объект чужого понятого не наследует`() = runTest(dispatcher) {

        enrichment.updates = listOf(cardWithQr())
        enrichment.understandsOnce = true
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/out.txt")))
        val vm = vm()
        vm.onShared("/card.jpg", "image/jpeg"); advanceUntilIdle()

        vm.onBubble(bubble(title = "Распознать текст")); advanceUntilIdle()
        vm.enterMade(); advanceUntilIdle()

        assertFalse(vm.ui.value.frame?.obj?.state?.has(Feature.HAS_QR) == true)
        assertNull(vm.ui.value.frame?.obj?.metadata?.get("entity.qr"))
    }

    @Test fun `«нового нет» — не отказ, и объект остаётся со всем, что о нём знали`() = runTest(dispatcher) {
        enrichment.updates = listOf(cardWithQr())
        enrichment.understandsOnce = true
        resolver.result = ActionResult.Done("Point уже прочитал всё, что здесь есть")
        val vm = vm()
        vm.onShared("/card.jpg", "image/jpeg"); advanceUntilIdle()

        vm.onBubble(bubble(title = "Понять")); advanceUntilIdle()

        assertEquals("Point уже прочитал всё, что здесь есть", vm.ui.value.message)
        assertEquals(Outcome.DONE, vm.ui.value.messageOutcome)
        assertTrue(vm.ui.value.frame?.obj?.state?.has(Feature.HAS_QR) == true)
    }

    /**
     * Обогащение снимка, как оно идёт на самом деле (`DefaultEnrichment`): исследования идут
     * волнами по latency, и в конце каждой волны список идущего пустеет — быстрый поиск QR
     * уже кончился, медленное чтение ещё не началось. Текст приходит последним, вместе с
     * ответом на сам вопрос чтения.
     */
    private fun readingAfterAWaveGap(): List<EnrichmentUpdate> = listOf(
        EnrichmentUpdate(emptySet(), emptyMap(), listOf("Ищу QR")),
        EnrichmentUpdate(emptySet(), emptyMap(), emptyList()),
        EnrichmentUpdate(emptySet(), emptyMap(), listOf("Распознаю текст…")),
        EnrichmentUpdate(
            setOf(Feature.HAS_TEXT),
            mapOf(
                com.point.core.flow.META_OCR_TEXT_REF to "/ocr.txt",
                com.point.core.flow.investigationKey(com.point.core.flow.KnownCapabilities.IMAGE_TEXT) to
                    com.point.core.flow.InvestigationState.FOUND.wire,
            ),
            emptyList(),
        ),
    )

    /** Настоящее «Понять»: признак «судит по знанию» объявляет оно само, а не экран (#1060). */
    private val understand =
        com.point.core.flow.UnderstandCapability(com.point.core.flow.AiReadiness { true })

    private fun understandBubble() = bubble(id = understand.id.value, title = "Понять")

    /**
     * Снимок принят, быстрая волна кончилась, чтение ещё не началось: тап приходится ровно на
     * промежуток между волнами.
     */
    private fun tapMomentBetweenWaves(): FlowViewModel {
        consent.granted = true
        enrichment.updates = readingAfterAWaveGap()
        enrichment.stepDelayMs = 1_000
        val vm = vm(own = listOf(understand))
        vm.onShared("/long.png", "image/png")
        dispatcher.scheduler.advanceTimeBy(2_500)
        assertTrue("между волнами не идёт ничего", vm.ui.value.frame?.enriching?.isEmpty() == true)
        assertFalse("текста ещё нет", vm.ui.value.frame?.obj?.state?.has(Feature.HAS_TEXT) == true)
        return vm
    }

    /**
     * Живой прогон #1060: «Понять», нажатое на десятой секунде двухминутного чтения, судило по
     * пустому графу и объявляло «На снимке ничего не разобрать» — над ста двадцатью прочитанными
     * адресами. Решение владельца: дождаться чтения и судить по полному графу.
     *
     * Тап здесь приходится на промежуток между волнами — там, где не идёт ни одного
     * исследования, а чтение ещё впереди: «сейчас никто не крутится» не значит «читать некому».
     */
    @Test fun `«Понять», нажатое до начала чтения снимка, дожидается текста (#1060)`() = runTest(dispatcher) {
        val vm = tapMomentBetweenWaves()

        vm.onBubble(understandBubble())
        dispatcher.scheduler.advanceTimeBy(100)

        assertTrue("ожидание — тем же экраном «Идёт»", showsCancel(vm.ui.value))
        assertEquals(FlowViewModel.waitingForReadingStage(ObjectKind.IMAGE), vm.ui.value.busyStage)
        assertTrue("суд не начинается до конца чтения", resolver.performed.isEmpty())

        advanceUntilIdle()

        assertEquals(listOf(understand.id), resolver.performed)
        assertTrue("суд идёт по полному графу", resolver.lastInput?.state?.has(Feature.HAS_TEXT) == true)
        assertEquals("/ocr.txt", resolver.lastInput?.metadata?.get(com.point.core.flow.META_OCR_TEXT_REF))
        assertNull(vm.ui.value.busy)
    }

    /** Прочитанный снимок ждать нечего: «Понять сильнее» идёт сразу, как шло всегда (#1060). */
    @Test fun `после чтения «Понять» ничего не ждёт (#1060)`() = runTest(dispatcher) {
        consent.granted = true
        enrichment.updates = readingAfterAWaveGap()
        val vm = vm(own = listOf(understand))
        vm.onShared("/long.png", "image/png"); advanceUntilIdle()
        assertTrue("снимок прочитан", vm.ui.value.frame?.obj?.state?.has(Feature.HAS_TEXT) == true)

        vm.onBubble(understandBubble())
        dispatcher.scheduler.advanceTimeBy(100)

        assertEquals(listOf(understand.id), resolver.performed)
        assertNull("ждать было нечего", vm.ui.value.busyStage)
    }

    @Test fun `действие, не судящее знание, чтения снимка не ждёт (#1060)`() = runTest(dispatcher) {
        val vm = tapMomentBetweenWaves()

        vm.onBubble(bubble())
        dispatcher.scheduler.advanceTimeBy(100)

        assertEquals(listOf(CapabilityId("a")), resolver.performed)
    }

    /**
     * Тот же разбор над объектом, которому вопроса чтения не задают вовсе: быстрая волна
     * кончилась, знание придёт последней.
     */
    private fun findingAfterAWaveGap(): List<EnrichmentUpdate> = listOf(
        EnrichmentUpdate(emptySet(), emptyMap(), listOf("Ищу ссылки")),
        EnrichmentUpdate(emptySet(), emptyMap(), emptyList()),
        EnrichmentUpdate(emptySet(), emptyMap(), listOf("Ищу телефоны")),
        EnrichmentUpdate(setOf(Feature.HAS_PHONE), emptyMap(), emptyList()),
    )

    /**
     * Правило — про судящее действие над любым объектом, а не про снимок (#1060). У текста
     * вопроса чтения нет вовсе, и ответа на него не будет никогда: ожидание кончает конец
     * разбора, и суд всё равно видит то, что нашла последняя волна.
     */
    @Test fun `«Понять» на объекте без чтения ждёт конца разбора (#1060)`() = runTest(dispatcher) {
        consent.granted = true
        store.kind = ObjectKind.TEXT
        enrichment.updates = findingAfterAWaveGap()
        enrichment.stepDelayMs = 1_000
        val vm = vm(own = listOf(understand))
        vm.onShared("uri", "text/plain")
        dispatcher.scheduler.advanceTimeBy(2_500)
        assertTrue("между волнами не идёт ничего", vm.ui.value.frame?.enriching?.isEmpty() == true)

        vm.onBubble(understandBubble())
        dispatcher.scheduler.advanceTimeBy(100)

        assertEquals(FlowViewModel.waitingForReadingStage(ObjectKind.TEXT), vm.ui.value.busyStage)
        assertTrue("суд не начинается посреди разбора", resolver.performed.isEmpty())

        advanceUntilIdle()

        assertEquals(listOf(understand.id), resolver.performed)
        assertTrue("суд идёт по полному графу", resolver.lastInput?.state?.has(Feature.HAS_PHONE) == true)
    }

    @Test fun `отмена во время ожидания чтения снимает экран, и суд не начинается (#1060)`() = runTest(dispatcher) {
        val vm = tapMomentBetweenWaves()
        vm.onBubble(understandBubble())
        dispatcher.scheduler.advanceTimeBy(100)

        vm.cancelAction()
        advanceUntilIdle()

        assertNull(vm.ui.value.busy)
        assertTrue("отменённый суд не начинается и после чтения", resolver.performed.isEmpty())
        assertTrue("чтение отмена суда не трогает", vm.ui.value.frame?.obj?.state?.has(Feature.HAS_TEXT) == true)
    }

    @Test fun `экран ключей открывается всеми известными сервисами списком`() = runTest(dispatcher) {
        val vm = vm()
        vm.openKeySettings(); advanceUntilIdle()

        val screen = vm.ui.value.keyScreen
        assertNotNull(screen)
        assertEquals(AI_PROVIDERS.map { it.id }, screen?.services?.map { it.providerId })
        assertEquals("Ещё не проверяли", screen?.checkedLine)
    }

    @Test fun `в строке сервиса стоит и то, что он умеет, и последний факт о нём`() = runTest(dispatcher) {
        val groq = AI_PROVIDERS.first { it.id == "groq" }
        aiFacts.facts["groq"] = com.point.core.flow.AiFact(com.point.core.flow.AiOutcome.LIMIT, 1L)
        builtInKeys.ours = mapOf("groq" to "встроенный")
        val vm = vm()

        vm.openKeySettings(); advanceUntilIdle()

        val line = vm.ui.value.keyScreen?.services?.single { it.providerId == "groq" }
        assertEquals(groq.what, line?.what)
        assertEquals("работает на ключе Point", line?.keyLine)
        assertTrue("последний факт пропал из строки", line?.factLine?.startsWith("лимит исчерпан") == true)
    }

    @Test fun `«Проверить все» спрашивает каждый сервис с ключом ровно один раз`() = runTest(dispatcher) {
        builtInKeys.ours = mapOf("groq" to "встроенный", "cerebras" to "встроенный")
        userKeys.stored = com.point.core.flow.UserAiKeys.NONE
            .with(com.point.core.flow.UserAiKey("openrouter", "sk-мой"))
        val vm = vm()
        vm.openKeySettings(); advanceUntilIdle()

        vm.checkAllAiKeys(); advanceUntilIdle()

        assertEquals(setOf("openrouter", "groq", "cerebras"), aiFacts.facts.keys)
        assertNull("кнопка осталась бы в «Проверяю…»", vm.ui.value.keyChecking)
        assertTrue(
            "после проверки человек видит итог, а не только её время",
            vm.ui.value.keyScreen?.checkedLine?.contains("все 3") == true,
        )
    }

    @Test fun `сервис без единого ключа проверять нечем — сеть туда не идёт`() = runTest(dispatcher) {
        val vm = vm()
        vm.openKeySettings(); advanceUntilIdle()

        vm.checkAllAiKeys(); advanceUntilIdle()

        assertTrue("проверка ушла туда, где нет ключа", aiFacts.facts.isEmpty())
        assertNull(keyCheck.asked)
    }

    @Test fun `отказ «нет ключа» остаётся сказанным, а не подменяется экраном настроек`() = runTest(dispatcher) {
        resolver.result = ActionResult.Failure("AI недоступен — задайте свой ключ", recoverable = true)
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals("AI недоступен — задайте свой ключ", vm.ui.value.message)
        assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)
        assertNull("экран ключей больше не открывается сам за человека", vm.ui.value.keyScreen)
        assertEquals("Задать свой ключ AI", keyOfferLabel(vm.ui.value.message))
    }

    @Test fun `обычный отказ ключа не предлагает`() = runTest(dispatcher) {
        resolver.result = ActionResult.Failure("Не удалось прочитать страницу", recoverable = true)
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertNull(keyOfferLabel(vm.ui.value.message))
    }

    @Test fun `отказ переживает поход за ключом и «Отмену»`() = runTest(dispatcher) {
        resolver.result = ActionResult.Failure("AI недоступен — задайте свой ключ", recoverable = true)
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()

        vm.openKeySettings(); advanceUntilIdle()
        assertEquals("AI недоступен — задайте свой ключ", vm.ui.value.message)

        vm.closeKeySettings()

        assertEquals("AI недоступен — задайте свой ключ", vm.ui.value.message)
        assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)
    }

    @Test fun `постороннее сообщение экран ключей всё так же стирает`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("Готово")
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()
        assertEquals("Готово", vm.ui.value.message)

        vm.openKeySettings(); advanceUntilIdle()

        assertNull(vm.ui.value.message)
        assertEquals(Outcome.NONE, vm.ui.value.messageOutcome)
    }

    @Test fun `отказ расшифровки тоже получает предложение задать ключ`() = runTest(dispatcher) {
        val why = "Расшифровать некому: Whisper слушает по ключу Groq. " +
            com.point.core.flow.KEY_SETTINGS_CALL
        resolver.result = ActionResult.Failure(why, recoverable = true)
        val vm = vm()
        vm.onShared("voice.ogg", "audio/ogg"); advanceUntilIdle()

        vm.onBubble(bubble()); advanceUntilIdle()

        assertEquals(why, vm.ui.value.message)
        assertNull("экран ключей открывает человек, а не отказ за него", vm.ui.value.keyScreen)
        assertEquals("Задать свой ключ AI", keyOfferLabel(vm.ui.value.message))
    }

    @Test fun `причина доезжает до экрана ключей вместе с человеком`() = runTest(dispatcher) {
        val why = "Расшифровать некому: Whisper слушает по ключу Groq. " +
            com.point.core.flow.KEY_SETTINGS_CALL
        resolver.result = ActionResult.Failure(why, recoverable = true)
        val vm = vm()
        vm.onShared("voice.ogg", "audio/ogg"); advanceUntilIdle()
        vm.onBubble(bubble()); advanceUntilIdle()

        vm.openKeySettings(); advanceUntilIdle()

        assertEquals(why, vm.ui.value.keyScreenNote)
    }

    @Test fun `пришедший сам не видит на экране ключей чужой причины`() = runTest(dispatcher) {
        val vm = vm()

        vm.openKeySettings(); advanceUntilIdle()

        assertNull(vm.ui.value.keyScreenNote)
    }

    @Test fun `сохранённый ключ ложится к своему сервису, а экран остаётся на месте`() = runTest(dispatcher) {
        val vm = vm()
        vm.openKeySettings(); advanceUntilIdle()

        vm.saveAiKey(com.point.core.flow.UserAiKey("groq", "gsk-1")); advanceUntilIdle()

        assertEquals("gsk-1", userKeys.saved?.apiKey)
        assertEquals("groq", userKeys.saved?.providerId)
        assertEquals("gsk-1", vm.ui.value.keyScreen?.keys?.keyFor("groq"))
    }

    @Test fun `«Забыть ключ» стирает его с устройства и возвращает приглашение подключить AI`() = runTest(dispatcher) {
        userKeys.stored = com.point.core.flow.UserAiKeys.NONE
            .with(com.point.core.flow.UserAiKey("openrouter", "sk-1"))
        val vm = vm()
        vm.openKeySettings(); advanceUntilIdle()
        assertTrue("ключ был задан — иначе забывать нечего", vm.ui.value.aiKeySet)

        vm.forgetAiKey("openrouter"); advanceUntilIdle()

        assertEquals("", userKeys.stored.keyFor("openrouter"))
        assertFalse("«Недавнее» обязано снова звать подключить AI", vm.ui.value.aiKeySet)
    }

    @Test fun `забытый ключ не уносит с собой экран и остальные сервисы`() = runTest(dispatcher) {
        val openRouter = AI_PROVIDERS.first()
        userKeys.stored = com.point.core.flow.UserAiKeys.NONE
            .with(com.point.core.flow.UserAiKey(openRouter.id, "sk-1"))
            .with(com.point.core.flow.UserAiKey("groq", "gsk-1"))
        val vm = vm()
        vm.openKeySettings(); advanceUntilIdle()
        vm.checkAiKey(com.point.core.flow.UserAiKey(openRouter.id, "sk-1")); advanceUntilIdle()
        assertNotNull("проверка сказала «работает»", vm.ui.value.keyVerdict)

        vm.forgetAiKey(openRouter.id); advanceUntilIdle()

        val screen = vm.ui.value.keyScreen
        assertNotNull("человек остался бы гадать, случилось ли что-нибудь", screen)
        assertEquals("ключа на экране больше нет", "", screen?.keys?.keyFor(openRouter.id))

        assertEquals("чужой ключ ушёл заодно", "gsk-1", screen?.keys?.keyFor("groq"))

        assertNull(vm.ui.value.keyVerdict)
    }

    @Test fun `удачная проверка сохраняет ключ и показывает слова сервиса`() = runTest(dispatcher) {
        val vm = vm()
        vm.openKeySettings(); advanceUntilIdle()
        val key = com.point.core.flow.UserAiKey("groq", "gsk-1")
        keyCheck.probe = com.point.core.flow.KeyProbe(status = 200, reply = "Готово")

        vm.checkAiKey(key); advanceUntilIdle()

        assertEquals("проверять надо ровно то, что человек набрал", "gsk-1", keyCheck.asked?.apiKey)
        assertEquals(com.point.core.flow.KeyVerdict.Works("Готово"), vm.ui.value.keyVerdict)
        assertEquals("приговор потерял, к чьей строке он относится", "groq", vm.ui.value.keyVerdictFor)
        assertEquals("доказанный ключ обязан сохраниться сам", "gsk-1", userKeys.saved?.apiKey)
        assertEquals(
            "исход проверки не запомнился за сервисом",
            com.point.core.flow.AiOutcome.ANSWERED,
            aiFacts.facts["groq"]?.outcome,
        )

        assertNotNull(vm.ui.value.keyScreen)
        assertTrue(vm.ui.value.aiKeySet)
    }

    @Test fun `непрошедший проверку ключ не сохраняется`() = runTest(dispatcher) {
        val vm = vm()
        vm.openKeySettings(); advanceUntilIdle()
        keyCheck.probe = com.point.core.flow.KeyProbe(status = 401, error = "unauthorized")

        vm.checkAiKey(com.point.core.flow.UserAiKey("groq", "не-тот")); advanceUntilIdle()

        assertNull("отказавший ключ не имеет права осесть на диске", userKeys.saved)
        assertEquals(
            "«ключ не подошёл» обязан пережить перезапуск",
            com.point.core.flow.AiOutcome.BAD_KEY,
            aiFacts.facts["groq"]?.outcome,
        )
        val verdict = vm.ui.value.keyVerdict as com.point.core.flow.KeyVerdict.Refused
        assertTrue(verdict.what.contains("не подошёл"))
        assertNotNull("с отказом человек остаётся на экране, где стоит его ключ", vm.ui.value.keyScreen)
    }

    @Test fun `упавшая проверка — это отказ, а не тишина`() = runTest(dispatcher) {
        val vm = vm()
        vm.openKeySettings(); advanceUntilIdle()
        keyCheck.explode = true

        vm.checkAiKey(com.point.core.flow.UserAiKey("groq", "gsk-1")); advanceUntilIdle()

        assertNull("кнопка осталась бы в «Проверяю…» навсегда", vm.ui.value.keyChecking)
        assertTrue(vm.ui.value.keyVerdict is com.point.core.flow.KeyVerdict.Refused)
    }

    @Test fun `приговор не переживает закрытие экрана`() = runTest(dispatcher) {
        val vm = vm()
        vm.openKeySettings(); advanceUntilIdle()
        vm.checkAiKey(com.point.core.flow.UserAiKey("groq", "gsk-1")); advanceUntilIdle()
        assertNotNull(vm.ui.value.keyVerdict)

        vm.closeKeySettings()
        vm.openKeySettings(); advanceUntilIdle()

        assertNull(vm.ui.value.keyVerdict)
        assertNull(vm.ui.value.keyChecking)
    }

    @Test fun `пустой ключ не гоняет сеть`() = runTest(dispatcher) {
        val vm = vm()
        vm.checkAiKey(com.point.core.flow.UserAiKey("groq", "   ")); advanceUntilIdle()

        assertNull("сеть не имеет права уйти без ключа", keyCheck.asked)
        assertNull(vm.ui.value.keyVerdict)
    }

    private val needsKey = CapabilityId("a")

    private fun keyErrandVm() = vm(
        caps = mapOf(needsKey to setOf(Intent.UNDERSTAND)),
        keyNeeding = setOf(needsKey),
    )

    private fun FlowViewModel.needsKeyBubble(): Bubble =
        ui.value.frame!!.bubbles.single { com.point.core.flow.labelNeedsKey(it.title) }

    /**
     * Пропажа сети видна на открытом экране (#758).
     *
     * Причина «нет интернета» появлялась только при следующем открытии объекта: список
     * действий собирается один раз, а состояние мира спрашивается в момент сборки. Здесь
     * под открытым экраном меняется то, чем действие может работать, — и подписи обязаны
     * догнать это без перезахода. Ключ вместо сети взят потому, что оба живут одинаково:
     * список пересобирается тем же ходом.
     */
    @Test fun `смена мира под открытым экраном пересобирает действия`() = runTest(dispatcher) {
        val vm = keyErrandVm()
        vm.onShared("card.jpg", "image/jpeg"); advanceUntilIdle()
        assertTrue("до правки нечего проверять", vm.ui.value.frame!!.bubbles.any {
            com.point.core.flow.labelNeedsKey(it.title)
        })

        userKeys.stored = com.point.core.flow.UserAiKeys(
            listOf(com.point.core.flow.UserAiKey(providerId = "openai", apiKey = "sk-появился")),
        )
        vm.networkChanged(); advanceUntilIdle()

        assertTrue(
            "экран остался с прежним обещанием до перезахода",
            vm.ui.value.frame!!.bubbles.none { com.point.core.flow.labelNeedsKey(it.title) },
        )
    }

    @Test fun `пересборка без изменений не трогает экран`() = runTest(dispatcher) {
        val vm = keyErrandVm()
        vm.onShared("card.jpg", "image/jpeg"); advanceUntilIdle()
        val before = vm.ui.value.frame

        vm.networkChanged(); advanceUntilIdle()

        assertSame("кадр пересоздан впустую", before, vm.ui.value.frame)
    }

    @Test fun `тап по действию с «нужен ключ» ведёт за ключом, а не в реализатор`() = runTest(dispatcher) {
        val vm = keyErrandVm()
        vm.onShared("card.jpg", "image/jpeg"); advanceUntilIdle()

        vm.onBubble(vm.needsKeyBubble()); advanceUntilIdle()

        assertNotNull("человек остался перед действием, которому нечем работать", vm.ui.value.keyScreen)

        assertTrue("действие ушло в реализатор впустую", resolver.performed.isEmpty())
    }

    @Test fun `экран ключа называет и действие, и объект, к которому вернуться`() = runTest(dispatcher) {
        val vm = keyErrandVm()
        vm.onShared("card.jpg", "image/jpeg", name = "чек.jpg"); advanceUntilIdle()

        vm.onBubble(vm.needsKeyBubble()); advanceUntilIdle()

        val errand = vm.ui.value.keyErrand
        assertNotNull("без поручения экран снова безымянный", errand)

        assertEquals("Action a", errand?.action)
        assertEquals("чек.jpg", errand?.objectName)
    }

    @Test fun `безымянный объект зовётся видом, а не пустой строкой`() = runTest(dispatcher) {
        val vm = keyErrandVm()
        vm.onShared("card.jpg", "image/jpeg"); advanceUntilIdle()

        vm.onBubble(vm.needsKeyBubble()); advanceUntilIdle()

        val name = vm.ui.value.keyErrand?.objectName
        assertTrue("объект назван не своим видом: " + name, name?.startsWith("Изображение") == true)
    }

    @Test fun `после удачной проверки человек возвращается к объекту, и действие ждёт его тапа`() = runTest(dispatcher) {
        val vm = keyErrandVm()
        vm.onShared("card.jpg", "image/jpeg", name = "чек.jpg"); advanceUntilIdle()
        vm.onBubble(vm.needsKeyBubble()); advanceUntilIdle()

        keyCheck.probe = com.point.core.flow.KeyProbe(status = 200, reply = "Готово")
        vm.checkAiKey(com.point.core.flow.UserAiKey(AI_PROVIDERS.first().id, "sk-1")); advanceUntilIdle()
        assertEquals(com.point.core.flow.KeyVerdict.Works("Готово"), vm.ui.value.keyVerdict)

        vm.closeKeySettings()

        assertNull("экран ключей остался поверх объекта", vm.ui.value.keyScreen)
        val frame = vm.ui.value.frame
        assertNotNull("человек вернулся в пустоту, а не к своему объекту", frame)
        assertEquals("чек.jpg", frame?.obj?.metadata?.get("name"))

        assertEquals("Action a", frame?.bubbles?.single()?.title)
    }

    @Test fun `прерванное действие не выполняется само после починки ключа`() = runTest(dispatcher) {
        val vm = keyErrandVm()
        vm.onShared("card.jpg", "image/jpeg"); advanceUntilIdle()
        vm.onBubble(vm.needsKeyBubble()); advanceUntilIdle()

        vm.checkAiKey(com.point.core.flow.UserAiKey(AI_PROVIDERS.first().id, "sk-1")); advanceUntilIdle()
        vm.closeKeySettings(); advanceUntilIdle()

        assertTrue("Point сделал выбор за человека", resolver.performed.isEmpty())
        assertNull("и даже не начал", vm.ui.value.busy)
    }

    @Test fun `пришедший дверью «AI-ключ» приходит без поручения`() = runTest(dispatcher) {
        val vm = vm()

        vm.openKeySettings(); advanceUntilIdle()

        assertNull(vm.ui.value.keyErrand)
    }

    @Test fun `поручение уходит вместе с экраном`() = runTest(dispatcher) {
        val vm = keyErrandVm()
        vm.onShared("card.jpg", "image/jpeg"); advanceUntilIdle()
        vm.onBubble(vm.needsKeyBubble()); advanceUntilIdle()
        assertNotNull(vm.ui.value.keyErrand)

        vm.closeKeySettings()

        assertNull(vm.ui.value.keyErrand)
    }

    @Test fun `«Недавнее» знает, задан ли ключ`() = runTest(dispatcher) {
        val vm = vm()
        vm.loadRecent(); advanceUntilIdle()
        assertFalse("приглашение подключить AI должно быть видно", vm.ui.value.aiKeySet)

        userKeys.stored = com.point.core.flow.UserAiKeys.NONE
            .with(com.point.core.flow.UserAiKey("openrouter", "sk-1"))
        vm.loadRecent(); advanceUntilIdle()
        assertTrue("ключ есть — звать больше некуда", vm.ui.value.aiKeySet)
    }

    private fun cloudVm() = vm(
        caps = mapOf(
            CapabilityId("ai") to setOf(Intent.UNDERSTAND),
            CapabilityId("cloudx") to setOf(Intent.UNDERSTAND),
        ),
        cloud = setOf(CapabilityId("ai"), CapabilityId("cloudx")),
    )

    @Test fun `a cloud action asks for consent before anything leaves the device`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("готово")
        val vm = cloudVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "cloudx")); advanceUntilIdle()

        assertTrue(vm.ui.value.cloudConsent)
        assertNull(vm.ui.value.message)
        assertEquals("__unset__", resolver.lastAmendment)
    }

    /**
     * #1022, решение владельца 21.08.2026. «Дать ссылку» без аккаунта Point вела человека через
     * согласие «файл уедет на сервер Point», грузила файл и отказывала чужими причинами — про
     * связь и про размер. Действие, которое само знает, что сейчас не сработает, говорит это по
     * тапу, и согласия у человека не спрашивают (линза #1003 — не оправдываться, а называть).
     */
    @Test fun `без аккаунта «Дать ссылку» отвечает причиной, а не вопросом согласия`() = runTest(dispatcher) {
        val link = DropLinkCapability { false }
        resolver.result = ActionResult.Done("готово")
        val vm = vm(own = listOf(link))
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = link.id.value, title = link.label(ObjectState(ObjectKind.IMAGE))))
        advanceUntilIdle()

        assertEquals(NEEDS_ACCOUNT_FOR_LINK, vm.ui.value.message)
        assertEquals(Outcome.FAILED, vm.ui.value.messageOutcome)
        assertEquals("согласие спрошено зря", false, vm.ui.value.cloudConsent)
        assertEquals("файл ушёл, хотя выдать ссылку некому", "__unset__", resolver.lastAmendment)
    }

    @Test fun `с аккаунтом «Дать ссылку» спрашивает согласие прежним ходом`() = runTest(dispatcher) {
        val link = DropLinkCapability { true }
        resolver.result = ActionResult.Done("готово")
        val vm = vm(own = listOf(link))
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = link.id.value, title = link.label(ObjectState(ObjectKind.IMAGE))))
        advanceUntilIdle()

        assertTrue("вопрос согласия пропал вместе с починкой", vm.ui.value.cloudConsent)
        assertEquals("файл не должен уйти до «да»", "__unset__", resolver.lastAmendment)
    }

    @Test fun `confirming consent runs the pending cloud action and persists the grant`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("готово")
        val vm = cloudVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "cloudx")); advanceUntilIdle()

        vm.confirmCloud(); advanceUntilIdle()

        assertEquals("готово", vm.ui.value.message)
        assertEquals(false, vm.ui.value.cloudConsent)
        assertTrue(consent.granted)
    }

    @Test fun `declining consent cancels the cloud action and sends nothing`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("готово")
        val vm = cloudVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "cloudx")); advanceUntilIdle()

        vm.declineCloud()

        assertEquals(FlowViewModel.CLOUD_DECLINED, vm.ui.value.message)
        assertEquals(Outcome.NONE, vm.ui.value.messageOutcome)
        assertEquals("__unset__", resolver.lastAmendment)
        assertEquals(false, vm.ui.value.cloudConsent)
        assertEquals(false, consent.granted)
    }

    @Test fun `отказ от отправки говорит и что случилось, и что дальше`() {

        val said = FlowViewModel.CLOUD_DECLINED

        assertTrue(said, "Ничего не отправлено" in said)
        assertTrue(said, "объект остался на телефоне" in said)
        assertTrue("нет выхода — человеку некуда деться", "нажмите ещё раз" in said)
    }

    @Test fun `an already-granted consent lets a cloud action run without asking`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("готово")
        consent.granted = true
        val vm = cloudVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "cloudx")); advanceUntilIdle()

        assertEquals("готово", vm.ui.value.message)
        assertEquals(false, vm.ui.value.cloudConsent)
    }

    @Test fun `местная способность с облачным запасным всё равно спрашивает согласие`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("готово")
        resolver.leavesDevice = true
        val vm = vm(caps = mapOf(CapabilityId("ocr") to setOf(Intent.UNDERSTAND)))
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "ocr")); advanceUntilIdle()

        assertTrue("согласие обязано спрашиваться по факту, а не по объявлению", vm.ui.value.cloudConsent)
        assertNull(vm.ui.value.message)
        assertEquals("__unset__", resolver.lastAmendment)
    }

    @Test fun `полностью местная цепочка не спрашивает ничего`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("готово")
        resolver.leavesDevice = false
        val vm = vm(caps = mapOf(CapabilityId("ocr") to setOf(Intent.UNDERSTAND)))
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "ocr")); advanceUntilIdle()

        assertEquals(false, vm.ui.value.cloudConsent)
        assertEquals("готово", vm.ui.value.message)
    }

    /**
     * Путь человека (#1088): он нажал «На компьютер», чтобы объект оказался на его же второй
     * машине, — и читал «Отправить в облако?» с «Объект уйдёт на чужой сервер». Одно
     * «Разрешить» открывало дорогу заодно всем облачным моделям: согласие берётся областью
     * (`CloudScope.MODELS`), а не действием.
     *
     * Способность здесь настоящая и отвечает о себе сама: сетевой она объявлена потому, что до
     * компьютера дотягивается через сервер (#569), — а объект остаётся в круге устройств
     * человека, и его исполнитель говорит это отдельным признаком. Сеть при этом никуда не
     * делась: экран ожидания считает секунды с первой, как у всякой сетевой работы.
     */
    @Test fun `«На компьютер» не спрашивает про облако — это вторая машина человека`() = runTest(dispatcher) {
        resolver.result = ActionResult.Done("готово")
        resolver.leavesDevice = false
        pcLinks.pc = com.point.core.flow.LinkedPc("d-pc", "Мой ПК", "ключ")
        val pc = com.point.executors.PcCapability(pcLinks)
        val vm = vm(caps = mapOf(pc.id to setOf(Intent.PREPARE)), own = listOf(pc))
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = pc.id.value, title = pc.label(ObjectState(ObjectKind.IMAGE))))

        assertEquals(
            "вместо отправки на свой компьютер встал вопрос про облако",
            pc.label(ObjectState(ObjectKind.IMAGE)),
            vm.ui.value.busy,
        )
        assertTrue("«На компьютер» перестало считаться сетевой работой", vm.ui.value.busyNetwork)
        advanceUntilIdle()
        assertEquals("свой компьютер спросили как чужое облако", false, vm.ui.value.cloudConsent)
        assertTrue("объект так и не поехал на компьютер", pc.id in resolver.performed)
    }

    @Test fun `tapping AI opens the multi-turn chat, not a one-shot action (#4)`() = runTest(dispatcher) {
        consent.granted = true
        val vm = cloudVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()

        assertTrue(vm.ui.value.chat != null)
        assertTrue(vm.ui.value.chatOpen)
        assertEquals("__unset__", resolver.lastAmendment)
    }

    /**
     * Разговор вещей не делает (#804, решение владельца 12.08.2026 «Только в действиях, чат
     * подсказывает»). Прежде одно поле ввода делало две разные вещи, а различал их список
     * слов: «сделай pdf» молча рождало объект, «сделай выжимку» — реплику модели.
     */
    @Test fun `просьба сделать вещь приходит действием, а не объектом из ниоткуда`() = runTest(dispatcher) {
        consent.granted = true
        val vm = vm(
            caps = mapOf(
                CapabilityId("ai") to setOf(Intent.UNDERSTAND),
                CapabilityId("pdf") to setOf(Intent.PREPARE),
            ),
            cloud = setOf(CapabilityId("ai")),
        )
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()

        vm.sendChatMessage("сделай pdf"); advanceUntilIdle()

        val chat = vm.ui.value.chat
        assertNotNull("разговор закрылся сам — объект родился молча", chat)
        assertEquals(CapabilityId("pdf"), chat?.offer?.capabilityId)
        assertTrue("предложение без имени действия", chat?.offer?.title.orEmpty().isNotBlank())
    }

    @Test fun `вопрос остаётся разговором, а не превращается в действие`() = runTest(dispatcher) {
        val vm = chattingVm()

        assertNull("вопрос не должен становиться действием", vm.ui.value.chat?.offer)
        assertTrue("модель не ответила", vm.ui.value.chat?.messages?.size == 2)
    }

    private fun kotlinx.coroutines.test.TestScope.chattingVm(): FlowViewModel {
        consent.granted = true
        val vm = cloudVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()
        vm.sendChatMessage("что тут написано?"); advanceUntilIdle()
        return vm
    }

    // Прежде «назад» лишь сворачивало разговор и сказанное оставалось. Решение владельца
    // 11.08.2026 (#794): «назад -> ai = заново» — уход человека завершает разговор.
    @Test fun `«назад» из разговора завершает разговор`() = runTest(dispatcher) {
        val vm = chattingVm()
        assertEquals(2, vm.ui.value.chat?.messages?.size)

        assertTrue(vm.onBack())

        assertNull("экрана разговора нет", openChatOf(vm.ui.value))
        assertNull("разговор завершён", vm.ui.value.chat)
    }

    // Решение владельца 11.08.2026 (#794), дословно: «назад -> ai = заново». Вместе с прежней
    // перепиской возвращался пустой экран без вариантов вопросов — единственного места, где
    // сказано, о чём вообще можно спросить объект.
    @Test fun `после «назад» разговор начинается заново`() = runTest(dispatcher) {
        val vm = chattingVm()
        vm.onBack()

        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()

        assertEquals(0, openChatOf(vm.ui.value)?.messages?.size)
        assertTrue("варианты вопросов вернулись", openChatOf(vm.ui.value)?.suggestions?.isNotEmpty() == true)
    }

    @Test fun `новый объект начинает разговор заново`() = runTest(dispatcher) {
        val vm = chattingVm()
        vm.onBack()
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/o")))
        vm.onBubble(bubble(id = "cloudx")); advanceUntilIdle()

        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()

        assertEquals(0, openChatOf(vm.ui.value)?.messages?.size)
    }

    @Test fun `идущий вопрос можно остановить, и остановка сказана словами`() = runTest(dispatcher) {
        consent.granted = true
        chatResponder.inFlight = kotlinx.coroutines.CompletableDeferred()
        val vm = cloudVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()
        vm.sendChatMessage("что тут написано?"); advanceUntilIdle()
        assertTrue("вопрос в пути", vm.ui.value.chat?.pending == true)

        vm.cancelChatMessage(); advanceUntilIdle()

        assertEquals(false, vm.ui.value.chat?.pending)
        assertEquals("Ответ остановлен", vm.ui.value.chat?.notice)

        assertEquals(1, vm.ui.value.chat?.messages?.size)
    }

    // Уход из разговора — отказ от работы, а не согласие ждать её в пустоте (#668): вопрос
    // отменяется, и облачный вызов не оплачивается после того, как человек ушёл. Вместе с
    // решением «назад -> ai = заново» (#794) это значит, что ответу некуда и незачем
    // возвращаться.
    @Test fun `уход из разговора отменяет заданный вопрос`() = runTest(dispatcher) {
        consent.granted = true
        val late = kotlinx.coroutines.CompletableDeferred<String>()
        chatResponder.inFlight = late
        val vm = cloudVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()
        vm.sendChatMessage("что тут написано?"); advanceUntilIdle()
        vm.onBack()

        late.complete("ответ издалека"); advanceUntilIdle()

        assertNull(openChatOf(vm.ui.value))
        assertNull("разговор завершён, ответу некуда лечь", vm.ui.value.chat)
    }

    @Test fun `забрать ответ — и разговор кончился объектом`() = runTest(dispatcher) {

        val vm = chattingVm()

        vm.takeChatAnswer(); advanceUntilIdle()

        assertNull("экран разговора закрылся", openChatOf(vm.ui.value))
        val frame = vm.ui.value.frame!!
        assertEquals(ObjectKind.TEXT, frame.obj.state.kind)
        assertEquals("ответ", java.io.File(frame.obj.uri.value).readText())

        assertEquals(com.point.core.model.Provenance.MODEL, frame.obj.provenance)
        assertEquals("Ответ AI", frame.viaTitle)
    }

    // Забранный ответ стал объектом и живёт в «Недавнем» — разговор на этом кончился (#794).
    @Test fun `забирание ответа завершает разговор`() = runTest(dispatcher) {
        val vm = chattingVm()

        vm.takeChatAnswer(); advanceUntilIdle()

        assertNull("разговор завершён", vm.ui.value.chat)
    }

    @Test fun `забирать нечего, пока модель не ответила`() = runTest(dispatcher) {
        consent.granted = true
        chatResponder.inFlight = kotlinx.coroutines.CompletableDeferred()
        val vm = cloudVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()
        vm.sendChatMessage("что тут написано?"); advanceUntilIdle()

        vm.takeChatAnswer(); advanceUntilIdle()

        assertNotNull("экран разговора на месте", openChatOf(vm.ui.value))
        assertEquals(ObjectKind.IMAGE, vm.ui.value.frame?.obj?.state?.kind)
    }

    @Test fun `строка «Забрать ответ» появляется ровно тогда, когда есть что забирать`() {
        val obj = PointObject("o", "image/png", ScratchRef("/o"), ObjectState(ObjectKind.IMAGE))
        val asked = ChatState(obj, listOf(com.point.core.model.ChatMessage(com.point.core.model.ChatRole.USER, "?")))
        val answered = asked.copy(
            messages = asked.messages + com.point.core.model.ChatMessage(com.point.core.model.ChatRole.ASSISTANT, "вот"),
        )

        assertNull("пустой разговор забирать нечем", takeableAnswer(ChatState(obj)))
        assertNull("свой же вопрос объектом не становится", takeableAnswer(asked))
        assertEquals("вот", takeableAnswer(answered))
        assertNull("пока идёт ответ, предыдущий устарел", takeableAnswer(answered.copy(pending = true)))
    }

    @Test fun `вышло не то, что обещала строка, — и Point говорит об этом`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.OFFICE, "application/vnd", ScratchRef("/o")))

        vm.onBubble(
            bubble(id = "a").copy(yields = com.point.core.model.ActionYield.New(ObjectKind.TEXT)),
        )
        advanceUntilIdle()

        assertEquals("Ожидался текст — вышел документ", vm.ui.value.message)
        assertEquals(Outcome.NONE, vm.ui.value.messageOutcome)
    }

    @Test fun `вид совпал, а внутри другое — Point и об этом говорит`() = runTest(dispatcher) {

        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        resolver.result = ActionResult.Success(
            ResultObject(
                ObjectKind.PDF, "application/pdf", ScratchRef("/o"),
                mapOf(com.point.core.flow.META_YIELD_NOUN to "снимок страницы"),
            ),
        )

        vm.onBubble(
            bubble(id = "a").copy(
                yields = com.point.core.model.ActionYield.New(ObjectKind.PDF, "PDF с текстом документа · без оформления"),
            ),
        )
        advanceUntilIdle()

        assertEquals("Обещали PDF с текстом документа — вышло снимок страницы", vm.ui.value.message)
        assertEquals(Outcome.NONE, vm.ui.value.messageOutcome)
    }

    @Test fun `реализатор назвал сделанное теми же словами — без оговорки`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        resolver.result = ActionResult.Success(
            ResultObject(
                ObjectKind.PDF, "application/pdf", ScratchRef("/o"),
                mapOf(com.point.core.flow.META_YIELD_NOUN to "PDF с текстом документа"),
            ),
        )

        vm.onBubble(
            bubble(id = "a").copy(
                yields = com.point.core.model.ActionYield.New(ObjectKind.PDF, "PDF с текстом документа · без оформления"),
            ),
        )
        advanceUntilIdle()

        // Оговорки нет — только что и где готово (P4, P7).
        assertEquals(com.point.core.flow.madeMessage(vm.lastMade()), vm.ui.value.message)
        assertEquals(Outcome.DONE, vm.ui.value.messageOutcome)
    }

    @Test fun `вышло обещанное — лишних слов нет`() = runTest(dispatcher) {
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/o")))

        vm.onBubble(
            bubble(id = "a").copy(yields = com.point.core.model.ActionYield.New(ObjectKind.TEXT)),
        )
        advanceUntilIdle()

        // Сказано только, что и где готово (P4, P7), — без оговорки про обещание.
        assertEquals(com.point.core.flow.madeMessage(vm.lastMade()), vm.ui.value.message)
        assertEquals(Outcome.DONE, vm.ui.value.messageOutcome)
    }

    private fun linkVm() = vm(
        caps = mapOf(
            CapabilityId("ai") to setOf(Intent.UNDERSTAND),
            CapabilityId("drop-link") to setOf(Intent.SEND),
        ),
        cloud = setOf(CapabilityId("ai"), CapabilityId("drop-link")),
    )

    @Test fun `разрешение для моделей не выкладывает файл по открытой ссылке`() = runTest(dispatcher) {
        consent.granted = true
        val vm = linkVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "drop-link", title = "Дать ссылку")); advanceUntilIdle()

        assertTrue("про открытую ссылку спрашивают отдельно", vm.ui.value.cloudConsent)
        assertEquals("файл никуда не уехал", "__unset__", resolver.lastAmendment)
    }

    @Test fun `цена открытой ссылки названа до отправки, а не после`() = runTest(dispatcher) {
        consent.granted = true
        val vm = linkVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "drop-link", title = "Дать ссылку")); advanceUntilIdle()

        val ask = vm.ui.value
        assertTrue("не сказано, что заберёт любой: ${ask.cloudDestination}", ask.cloudDestination.contains("любому"))
        assertTrue("не сказано, сколько живёт: ${ask.cloudDestination}", ask.cloudDestination.contains("сутк"))
        assertTrue("вопрос звучит про ссылку: ${ask.cloudTitle}", ask.cloudTitle.contains("ссылке"))
        assertEquals("Выложить", ask.cloudConfirm)
    }

    @Test fun `второе «Дать ссылку» спрашивает заново`() = runTest(dispatcher) {
        val vm = linkVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "drop-link", title = "Дать ссылку")); advanceUntilIdle()
        vm.confirmCloud(); advanceUntilIdle()
        assertEquals("первый файл выложен", "done", vm.ui.value.message)

        vm.onBubble(bubble(id = "drop-link", title = "Дать ссылку")); advanceUntilIdle()

        assertTrue("следующий файл — следующее решение", vm.ui.value.cloudConsent)
    }

    @Test fun `согласие на модели остаётся однократным`() = runTest(dispatcher) {
        val vm = linkVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()
        vm.confirmCloud(); advanceUntilIdle()

        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()

        assertEquals("второй раз не спрашиваем", false, vm.ui.value.cloudConsent)
    }

    @Test fun `отозванное согласие возвращает вопрос`() = runTest(dispatcher) {
        consent.granted = true
        val vm = linkVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.setCloudAllowed(false); advanceUntilIdle()
        assertEquals(false, vm.ui.value.cloudEnabled)

        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()
        assertTrue("отозвали — значит спрашиваем снова", vm.ui.value.cloudConsent)
    }

    @Test fun `вопрос про облако называет тот сервис, ключ которого задан`() = runTest(dispatcher) {
        val openRouter = AI_PROVIDERS.first()
        userKeys.stored = com.point.core.flow.UserAiKeys.NONE
            .with(com.point.core.flow.UserAiKey(openRouter.id, "sk-1"))
        val vm = linkVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()

        val said = vm.ui.value.cloudDestination
        assertTrue("адресат не назван: $said", said.contains(openRouter.name))
        assertFalse("класс адресатов вместо адресата: $said", said.contains("AI-провайдера"))
    }

    @Test fun `незнакомому адресу имя не выдумывается`() = runTest(dispatcher) {
        userKeys.stored = com.point.core.flow.UserAiKeys.NONE
            .with(com.point.core.flow.UserAiKey(com.point.core.flow.OWN_SERVICE_ID, "sk-1", baseUrl = "https://мой.прокси/v1"))
        val vm = linkVm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "ai")); advanceUntilIdle()

        assertTrue(vm.ui.value.cloudDestination.contains("чужой сервер"))
    }

    @Test fun `open-in shows the device's installed apps`() = runTest(dispatcher) {
        appLauncher.apps = listOf(AppTarget("Chrome", "com.chrome", "A"), AppTarget("Firefox", "org.ff", "B"))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "open-in")); advanceUntilIdle()

        assertEquals(2, vm.ui.value.appPicker?.size)
    }

    @Test fun `picking an app launches it and closes the picker`() = runTest(dispatcher) {
        val chrome = AppTarget("Chrome", "com.chrome", "A")
        appLauncher.apps = listOf(chrome)
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "open-in")); advanceUntilIdle()

        vm.onPickApp(chrome); advanceUntilIdle()

        assertEquals(chrome, appLauncher.launched)
        assertNull(vm.ui.value.appPicker)
    }

    @Test fun `open-in with no handler shows a plain message, not an empty picker`() = runTest(dispatcher) {
        appLauncher.apps = emptyList()
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "open-in")); advanceUntilIdle()

        assertNull(vm.ui.value.appPicker)
        assertTrue(vm.ui.value.message?.contains("Нет приложения") == true)
    }

    @Test fun `open-in also offers apps reachable via one transform`() = runTest(dispatcher) {

        appLauncher.apps = emptyList()
        appLauncher.mimeApps = mapOf("text/plain" to listOf(AppTarget("Notepad", "com.np", "A")))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "open-in")); advanceUntilIdle()

        val picker = vm.ui.value.appPicker
        assertEquals(1, picker?.size)
        assertEquals("a", picker?.first()?.via)
        assertTrue(picker?.first()?.label?.contains("текст") == true)
    }

    @Test fun `picking a bridged app converts first, then launches the produced object`() = runTest(dispatcher) {
        resolver.result = ActionResult.Success(ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef("/converted")))
        appLauncher.mimeApps = mapOf("text/plain" to listOf(AppTarget("Notepad", "com.np", "A")))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.onBubble(bubble(id = "open-in")); advanceUntilIdle()
        val bridged = vm.ui.value.appPicker!!.first()

        vm.onPickApp(bridged); advanceUntilIdle()

        assertEquals("com.np", appLauncher.launched?.packageName)
        assertEquals(ObjectKind.TEXT, appLauncher.launchedObj?.state?.kind)
    }

    @Test fun `offers any new clipboard text, ignores blank and re-dismissed text`() {
        val vm = vm()

        vm.offerClipboard("любой скопированный текст")
        assertEquals("любой скопированный текст", vm.clipboard.value)

        vm.offerClipboard("   ")
        assertNull(vm.clipboard.value)

        vm.offerClipboard("ещё текст")
        assertEquals("ещё текст", vm.clipboard.value)
        vm.dismissClipboard()
        assertNull(vm.clipboard.value)
        vm.offerClipboard("ещё текст")
        assertNull(vm.clipboard.value)
    }

    @Test fun `refreshClipboard offers when idle but stays silent while a flow is active`() = runTest(dispatcher) {
        val vm = vm()

        vm.refreshClipboard { "скопировано до разбора" }
        assertEquals("скопировано до разбора", vm.clipboard.value)
        vm.dismissClipboard()

        vm.onShared("uri", "image/png"); advanceUntilIdle()
        vm.refreshClipboard { "новый текст" }
        assertNull(vm.clipboard.value)

        vm.endFlow()
        vm.refreshClipboard { "новый текст" }
        assertEquals("новый текст", vm.clipboard.value)
    }

    @Test fun `the app picker never lists an app twice — direct and bridged dedup`() = runTest(dispatcher) {
        val files = AppTarget("Files", "com.files", "A")
        appLauncher.apps = listOf(files)
        appLauncher.mimeApps = mapOf("text/plain" to listOf(files))
        val vm = vm()
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "open-in")); advanceUntilIdle()

        assertEquals(1, vm.ui.value.appPicker?.size)
    }

    @Test fun `тап по поиску не выполняет реализатор и называет причину, если искать не в чем`() = runTest(dispatcher) {
        val vm = vm(caps = mapOf(CapabilityId("find") to setOf(Intent.UNDERSTAND)))
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "find", title = "Найти в документе")); advanceUntilIdle()

        assertEquals("__unset__", resolver.lastAmendment)
        assertNull(vm.ui.value.find)
        assertEquals("Страница ещё не прочитана — искать не в чем", vm.ui.value.message)
        assertEquals(com.point.core.ui.Outcome.FAILED, vm.ui.value.messageOutcome)
    }

    /**
     * Прочитанный скан ищется на телефоне (#1014, решение владельца 19.08.2026): «Прочитать
     * документ» положил текст на сам PDF, и тап по «Найти в документе» спрашивает запрос, а
     * ответ человека запускает поиск по тексту — со страницами. Прежде тот же тап уходил в
     * подсветку на снимке и отказывал «страница не прочитана»: слоя слов у PDF нет.
     */
    @Test fun `в прочитанном скане тап по поиску спрашивает запрос и находит по тексту`() = runTest(dispatcher) {
        val read = java.io.File.createTempFile("read", ".txt").apply {
            deleteOnExit()
            writeText("Договір поставки\n\nОдержувач Іванов")
        }
        store.kind = ObjectKind.PDF
        enrichment.updates = listOf(
            EnrichmentUpdate(
                setOf(Feature.IS_IMAGE_PDF, Feature.HAS_TEXT),
                mapOf(
                    com.point.core.flow.META_OCR_TEXT_REF to read.absolutePath,
                    com.point.core.flow.META_OCR_TEXT_PAGES to "1:0,2:18",
                ),
                emptyList(),
            ),
        )
        resolver.realizer = com.point.core.flow.FindRealizer()
        val vm = vm(
            caps = mapOf(com.point.core.flow.FindCapability.ID to setOf(Intent.UNDERSTAND)),

            // Предпросмотр здесь не проверяется: сорвавшаяся попытка не объявляет документ
            // негодным, а пустой ответ подменного отрисовщика объявил бы.
            pdf = object : com.point.core.flow.PdfRasterizer {
                override suspend fun rasterize(obj: PointObject) = com.point.core.flow.RasterizedPages(ScratchRef("/pages"), total = 0)
                override suspend fun rasterizeFirstPage(obj: PointObject): ScratchRef? =
                    throw java.io.IOException("No space left on device")
            },
        ).apply { actionCeilingMs = null }
        vm.onShared("uri", "application/pdf"); advanceUntilIdle()

        // Настоящий исполнитель работает на настоящем Dispatchers.IO: ждём его исхода, чередуя
        // планировщик теста и реальное время, — как в `GraphPipelineIntegrationTest`.
        fun settle(until: () -> Boolean) {
            repeat(200) {
                advanceUntilIdle()
                if (until()) return
                Thread.sleep(10)
            }
            advanceUntilIdle()
        }

        vm.onBubble(bubble(id = "find", title = "Найти в документе"))
        settle { vm.ui.value.inputPrompt != null }

        assertNull("у скана нет слоя слов — подсветке на снимке показывать нечего", vm.ui.value.find)
        assertNotNull("запрос не спрошен — человеку нечем искать", vm.ui.value.inputPrompt)

        val heard = com.point.core.flow.foundInDocumentLabel(1, listOf(2))
        vm.submitAmendment("іванов")
        settle { vm.ui.value.message == heard }

        assertNull(vm.ui.value.inputPrompt)
        assertEquals("найденное названо со страницей, где оно стоит", heard, vm.ui.value.message)
    }

    /** У страницы со слоем слов поиск по-прежнему открывается подсветкой, мимо исполнителя. */
    @Test fun `у страницы со слоем слов тап по поиску открывает подсветку на снимке`() = runTest(dispatcher) {
        val atoms = java.io.File.createTempFile("atoms", ".tsv").apply {
            deleteOnExit()
            writeText(
                com.point.core.flow.AtomCodec.encode(
                    com.point.core.flow.AtomLayer(
                        listOf(com.point.core.flow.Atom("a1", "Іванов", com.point.core.flow.Box(10f, 10f, 80f, 30f))),
                    ),
                ),
            )
        }
        enrichment.updates = listOf(
            EnrichmentUpdate(
                setOf(Feature.HAS_WORD_LAYER),
                mapOf(com.point.core.flow.META_OCR_ATOMS_REF to atoms.absolutePath),
                emptyList(),
            ),
        )
        val vm = vm(caps = mapOf(com.point.core.flow.FindCapability.ID to setOf(Intent.UNDERSTAND)))
        vm.onShared("uri", "image/png"); advanceUntilIdle()

        vm.onBubble(bubble(id = "find", title = "Найти в документе")); advanceUntilIdle()

        assertTrue("поиск ушёл исполнителю, а не на снимок", resolver.performed.isEmpty())
        assertNull(vm.ui.value.inputPrompt)
        assertNotNull("подсветка не попросила снимок страницы", noFrames.askedPath)
    }
}

private class FakeStore : ObjectStore {
    var failIngest = false

    /** Как вещь зовётся у системы: спрашивается до копии (#640). */
    var systemName: String? = null

    var nameAsked = 0

    override suspend fun nameOf(sourceUri: String): String? {
        nameAsked++
        return systemName
    }

    /** Приём отдаёт снимок, пока тест не скажет иначе. Для PDF важен именно вид объекта. */
    var kind = ObjectKind.IMAGE

    /** Где лежит копия. По умолчанию — нигде: тестам с файлом важен путь, который есть. */
    var path = "/in"

    var clearedTimes = 0

    /** Адреса, указывающие внутрь этой же рабочей папки (#1419): своё перед приёмом не стирается. */
    var own: Set<String> = emptySet()
    override fun isOwn(sourceUri: String): Boolean = sourceUri in own

    override suspend fun ingest(sourceUri: String, mime: String): PointObject =
        if (failIngest) error("boom") else PointObject("in", mime, ScratchRef(path), ObjectState(kind))
    override suspend fun ingestMultiple(sources: List<String>): PointObject =
        PointObject("coll", "inode/directory", ScratchRef("/coll"), ObjectState(ObjectKind.COLLECTION))
    /** Родословная — часть самого объекта (#1127): двойник помнит её так же, как настоящий store. */
    override suspend fun put(
            result: ResultObject,
            from: com.point.core.model.PointObject?,
            by: com.point.core.model.CapabilityId?,
        ): PointObject =
        PointObject(
            // Своё имя у каждой сделанной вещи, как у настоящего хранилища: два разных
            // результата подряд — два объекта, а не один под общим именем.
            "out:" + result.uri.value, result.mime, result.uri, ObjectState(result.type), result.metadata,
            sourceObjects = listOfNotNull(from?.id),
            creatorAction = by?.value,
        )

    var content: CollectionContent<PointObject> = CollectionContent.empty()
    override suspend fun children(collection: PointObject, limit: Int) = content
    override suspend fun readText(obj: PointObject, limit: Int): String = ""

    override suspend fun newScratchFile(extension: String): ScratchRef =
        ScratchRef(java.io.File.createTempFile("point-test-", ".$extension").absolutePath)
    override suspend fun clear() { clearedTimes++ }
}

private class FakeChatResponder : com.point.core.flow.AiChatResponder {
    var text = "ответ"
    var inFlight: kotlinx.coroutines.CompletableDeferred<String>? = null
    var calls = 0
    override suspend fun reply(
        obj: PointObject,
        content: String?,
        history: List<com.point.core.model.ChatMessage>,
        message: String,
    ): String {
        calls++
        return inFlight?.await() ?: text
    }
}

private class FakeResolver : Resolver {
    var result: ActionResult = ActionResult.Done("done")

    var leavesDevice = false
    var lastAmendment: String? = "__unset__"
    var previews: Map<CapabilityId, Preview> = emptyMap()

    var throwsOnPerform: Throwable? = null

    var noRealizer = false

    var stage: String? = null

    var holdMs: Long = 0

    var uninterruptible = false

    var lateStage: String? = null
    var lateAfterMs: Long = 100

    val performed = mutableListOf<CapabilityId>()

    var lastInput: PointObject? = null
    override fun leavesDevice(capabilityId: CapabilityId): Boolean = leavesDevice

    /** Настоящий исполнитель вместо подставного — когда важно, КТО сделал шаг (#1073). */
    var realizer: Realizer? = null

    /** Кто берётся за работу: свой или сосед (#1088). Звук ухода спрашивает это (#1334). */
    var realizerKind: com.point.core.flow.RealizerKind = com.point.core.flow.RealizerKind.LOCAL

    override fun realizerFor(capabilityId: CapabilityId): Realizer {
        if (noRealizer) error(com.point.core.flow.NO_WAY_HERE_REASON)
        realizer?.let { return it }
        return object : Realizer {
            override val capabilityId = capabilityId
            override val meta = com.point.core.flow.RealizerMeta(kind = realizerKind)
            override suspend fun perform(input: PointObject, amendment: String?): ActionResult {
                performed += capabilityId
                lastInput = input
                lastAmendment = amendment
                throwsOnPerform?.let { throw it }
                stage?.let { com.point.core.flow.reportStage(it) }
                lateStage?.let { late ->
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        kotlinx.coroutines.delay(lateAfterMs)
                        com.point.core.flow.reportStage(late)
                    }
                }
                if (holdMs > 0) {
                    if (uninterruptible) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            kotlinx.coroutines.delay(holdMs)
                        }
                    } else {
                        kotlinx.coroutines.delay(holdMs)
                    }
                }
                return result
            }
            override suspend fun preview(input: PointObject): Preview? = previews[capabilityId]
        }
    }
}

private class FakeCapability(
    override val id: CapabilityId,
    private val served: Set<Intent>,
    network: Boolean = false,
    slow: Boolean = false,
) : Capability {
    override val icon = "x"
    override val meta = CapabilityMeta(
        latency = if (slow) Latency.SLOW else Latency.INSTANT,
        network = network,
    )
    override fun label(state: ObjectState) = "Action ${id.value}"
    override fun accepts(state: ObjectState) = true
    override fun produces(state: ObjectState) = ObjectState(ObjectKind.TEXT)
    override fun intents(state: ObjectState) = served
}

private class FakeRegistry(
    private val caps: Map<CapabilityId, Set<Intent>>,
    private val cloud: Set<CapabilityId> = emptySet(),
    private val slow: Set<CapabilityId> = emptySet(),

    private val keyNeeding: Set<CapabilityId> = emptySet(),

    /** Настоящие действия Point: отвечают о себе сами, как отвечали бы в приложении. */
    private val own: List<Capability> = emptyList(),

    private val keySet: () -> Boolean = { true },
) : CapabilityRegistry {

    /** Сколько раз спрашивали действия: по нему видно, в каком потоке правится разбор (#1117). */
    var asked = 0
        private set

    override fun bubblesFor(state: ObjectState): List<Bubble> =
        caps.keys.also { asked++ }.map { id ->

            val label = com.point.core.flow.labelNeedingKey(
                "Action ${id.value}",
                keySet = id !in keyNeeding || keySet(),
            )
            Bubble("x", label, id, ObjectState(ObjectKind.TEXT))
        }

    override fun all(): Collection<com.point.core.flow.Capability> = emptyList()

    override fun latentBubblesFor(state: ObjectState) = emptyList<com.point.core.model.LatentBubble>()

    override fun byId(id: CapabilityId): Capability =
        own.firstOrNull { it.id == id }
            ?: caps[id]?.let { FakeCapability(id, it, id in cloud, id in slow) }
            ?: error("No capability registered for id=${id.value}")
}

private class FakeEnrichment(var features: Set<Feature> = emptySet()) : Enrichment {

    var updates: List<EnrichmentUpdate>? = null
    var stepDelayMs: Long = 0

    /** Проход сорвался: часть вопросов успела ответить, разбор до конца не дошёл (#1000). */
    var breaksOff = false

    var understandsOnce = false
    var runs = 0
    val seen = mutableListOf<PointObject>()

    /**
     * Вопросы, о закрытии которых идущему проходу успели сказать (#1242).
     *
     * Настоящий проход по такому вопросу прерывает своё исследование; фальшивому довольно
     * услышать — прерывание доказано там, где оно живёт (`DefaultEnrichmentTest`).
     */
    val toldAnswered = mutableListOf<com.point.core.model.CapabilityId>()

    override fun enrich(
        obj: PointObject,
        answeredElsewhere: kotlinx.coroutines.flow.Flow<com.point.core.model.CapabilityId>,
    ): kotlinx.coroutines.flow.Flow<EnrichmentUpdate> =
        kotlinx.coroutines.flow.flow {
            runs++
            seen += obj
            val script = when {
                understandsOnce && runs > 1 -> listOf(EnrichmentUpdate(emptySet(), emptyMap(), emptyList()))
                else -> updates ?: listOf(EnrichmentUpdate(features, emptyMap(), emptyList()))
            }
            kotlinx.coroutines.coroutineScope {
                val listening = launch { answeredElsewhere.collect { toldAnswered += it } }
                try {
                    for (u in script) {
                        if (stepDelayMs > 0) kotlinx.coroutines.delay(stepDelayMs)
                        emit(u)
                    }
                    if (breaksOff) error("проход сорвался")
                } finally {
                    listening.cancel()
                }
            }
        }
}

private class FakeHistory : HistoryStore {
    val recorded = mutableListOf<PointObject>()
    val updated = mutableListOf<PointObject>()

    /** Что лежит в «Недавнем»: [remove] уносит запись отсюда, как настоящий store — с диска. */
    val entries = mutableListOf<HistoryEntry>()
    val removed = mutableListOf<String>()

    var opened: PointObject? = null
    override suspend fun record(obj: PointObject) { recorded += obj }
    override suspend fun update(obj: PointObject) { updated += obj }
    override suspend fun recent(limit: Int): List<HistoryEntry> = entries.toList()
    override suspend fun open(entryId: String): PointObject? = opened
    override suspend fun remove(entryId: String) {
        removed += entryId
        entries.removeAll { it.id == entryId }
    }
    override suspend fun clearAll() { entries.clear() }
}

private class FakeUsage : CapabilityUsage {
    val recorded = mutableListOf<CapabilityId>()
    var counts: Map<CapabilityId, Int> = emptyMap()
    override fun counts(): Map<CapabilityId, Int> = counts
    override suspend fun record(id: CapabilityId) { recorded += id }
}

private class FakeUserKeys(var stored: com.point.core.flow.UserAiKeys = com.point.core.flow.UserAiKeys.NONE) :
    UserKeyStore {
    var saved: com.point.core.flow.UserAiKey? = null
    var forgotten: String? = null
    override fun keys() = stored
    override suspend fun save(key: com.point.core.flow.UserAiKey) { saved = key; stored = stored.with(key) }
    override suspend fun forget(providerId: String) { forgotten = providerId; stored = stored.without(providerId) }
    override suspend fun clear() { stored = com.point.core.flow.UserAiKeys.NONE }
}

private class FakeAiFacts : com.point.core.flow.AiFacts {
    var facts = mutableMapOf<String, com.point.core.flow.AiFact>()
    var now = 1_000_000L
    override fun all(): Map<String, com.point.core.flow.AiFact> = facts
    override fun remember(providerId: String, outcome: com.point.core.flow.AiOutcome) {
        facts[providerId] = com.point.core.flow.AiFact(outcome, now)
    }
}

private class FakeBuiltInKeys(var ours: Map<String, String> = emptyMap()) : com.point.core.flow.BuiltInAiKeys {
    override fun key(providerId: String) = ours[providerId].orEmpty()
    override fun have(): Set<String> = ours.filterValues { it.isNotBlank() }.keys
}

private class FakePrivacyConsent(var granted: Boolean = false) : PrivacyConsent {
    val asked = mutableListOf<com.point.core.flow.CloudScope>()
    override suspend fun allowed(scope: com.point.core.flow.CloudScope): Boolean {
        asked += scope
        return com.point.core.flow.remembersConsent(scope) && granted
    }
    override suspend fun allow(scope: com.point.core.flow.CloudScope) {
        if (com.point.core.flow.remembersConsent(scope)) granted = true
    }
    override suspend fun revoke(scope: com.point.core.flow.CloudScope) {
        if (com.point.core.flow.remembersConsent(scope)) granted = false
    }
}

private class FakeSensoryFeedback : com.point.core.flow.SensoryFeedback {
    val events = mutableListOf<String>()
    override fun tap() { events += "tap" }
    override fun success() { events += "success" }
    override fun sent() { events += "sent" }
    override fun failure() { events += "failure" }
}


private class FakeCrashLog : com.point.core.flow.CrashLog {
    var report: String? = null
    var clearedTimes = 0
    override fun record(report: String) { this.report = report }
    override suspend fun pending() = report
    override suspend fun clear() { clearedTimes++; report = null }
}

private class FakeFlowSnapshotStore : com.point.core.flow.FlowSnapshotStore {
    var frames: List<com.point.core.model.FlowSnapshotFrame> = emptyList()
    val saved = mutableListOf<List<com.point.core.model.FlowSnapshotFrame>>()
    var cleared = false
    override suspend fun save(frames: List<com.point.core.model.FlowSnapshotFrame>) { saved += frames }
    override suspend fun load() = frames
    override suspend fun clear() { cleared = true; frames = emptyList() }
}

private class FakeSensorySettings : com.point.core.flow.SensorySettings {
    var enabled = true
    override fun isSoundEnabled() = enabled
    override suspend fun setSoundEnabled(enabled: Boolean) { this.enabled = enabled }
}

private class FakePdfRasterizer : com.point.core.flow.PdfRasterizer {
    override suspend fun rasterize(obj: PointObject) = com.point.core.flow.RasterizedPages(ScratchRef("/pages"), total = 0)
    override suspend fun rasterizeFirstPage(obj: PointObject): ScratchRef? = null
}

private class FakeAppLauncher(
    var apps: List<AppTarget> = emptyList(),
    var mimeApps: Map<String, List<AppTarget>> = emptyMap(),
) : AppLauncher {
    var launched: AppTarget? = null
    var launchedObj: PointObject? = null
    override suspend fun handlers(obj: PointObject) = apps
    override suspend fun handlersForMime(mime: String) = mimeApps[mime].orEmpty()
    override suspend fun launch(target: AppTarget, obj: PointObject) { launched = target; launchedObj = obj }
}

internal val TEST_KEYS = com.point.core.flow.DeviceKeys.generate()

internal val TEST_ACCOUNT = com.point.core.flow.PointAccount(
    deviceId = "d1",
    deviceToken = "tok-1",
    email = "me@example.com",
    deviceName = "Pixel",
    kind = com.point.core.flow.DeviceKind.PHONE,
)

internal class FakeAccountStore(private var account: com.point.core.flow.PointAccount?) : com.point.core.flow.AccountStore {
    override fun current() = account
    override suspend fun save(account: com.point.core.flow.PointAccount) { this.account = account }
    override suspend fun clear() { account = null }
}

internal class FakeCircleClient(
    private var circle: List<com.point.core.flow.CircleDevice>? = emptyList(),

    private val gone: Boolean = false,
) : com.point.core.flow.AccountClient {
    var revoked: String? = null
    var signedOut = false
    var enrolledKey: String? = null
    override suspend fun start(deviceName: String, kind: com.point.core.flow.DeviceKind) =
        com.point.core.flow.LoginStart("l1", "claim-1", "K7-42Q", "https://point.example/login?d=l1")
    override suspend fun poll(loginId: String, claimToken: String): com.point.core.flow.LoginPoll =
        com.point.core.flow.LoginPoll.Ready(TEST_ACCOUNT)

    /** Ответ о круге сервер уже собрал, а идёт он долго — человек за это время успевает выйти (#1076). */
    var circleGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun circle(account: com.point.core.flow.PointAccount): com.point.core.flow.CircleAnswer {
        val answer = when {
            gone -> com.point.core.flow.CircleAnswer.Revoked
            circle == null -> com.point.core.flow.CircleAnswer.Unreachable
            else -> com.point.core.flow.CircleAnswer.Circle(circle!!)
        }
        circleGate?.await()
        return answer
    }
    override suspend fun enroll(account: com.point.core.flow.PointAccount, publicKey: String): Boolean {
        enrolledKey = publicKey
        return true
    }
    /** Сервер не отвечает на «Отключить» вовсе — телефон ждёт (#1076). */
    var revokeHangs = false

    /** Отключить сервер успел, а следующий вопрос о круге уже не дошёл (#1076). */
    var unreachableAfterRevoke = false

    /** Ответ на «Отключить» держится, пока его не отпустят — человек за это время уходит с экрана (#1076). */
    var revokeGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun revoke(account: com.point.core.flow.PointAccount, deviceId: String): Boolean {
        if (revokeHangs) kotlinx.coroutines.awaitCancellation()
        revokeGate?.await()
        revoked = deviceId
        circle = if (unreachableAfterRevoke) null else circle?.filterNot { it.id == deviceId }
        return true
    }
    override suspend fun signOut(account: com.point.core.flow.PointAccount): Boolean {
        signedOut = true
        return revoke(account, account.deviceId)
    }

    var deleteFails = false
    var deleted = false
        private set

    override suspend fun deleteAccount(account: com.point.core.flow.PointAccount): Boolean {
        if (deleteFails) return false
        deleted = true
        return true
    }
}

internal class CountingSignInClient(
    private var readyAfter: Int = 1,
    private val startFails: Boolean = false,
) : com.point.core.flow.AccountClient {
    var starts = 0
    var polls = 0

    fun readyNow() { readyAfter = polls + 1 }

    override suspend fun start(deviceName: String, kind: com.point.core.flow.DeviceKind): com.point.core.flow.LoginStart? {
        starts++
        return if (startFails) null
        else com.point.core.flow.LoginStart("l1", "claim-1", "K7-42Q", "https://point.example/login?d=l1")
    }
    override suspend fun poll(loginId: String, claimToken: String): com.point.core.flow.LoginPoll {
        polls++
        return if (polls >= readyAfter) com.point.core.flow.LoginPoll.Ready(TEST_ACCOUNT)
        else com.point.core.flow.LoginPoll.Pending
    }
    override suspend fun circle(account: com.point.core.flow.PointAccount) =
        com.point.core.flow.CircleAnswer.Circle(emptyList())
    override suspend fun enroll(account: com.point.core.flow.PointAccount, publicKey: String) = true
    override suspend fun revoke(account: com.point.core.flow.PointAccount, deviceId: String) = true
    override suspend fun deleteAccount(account: com.point.core.flow.PointAccount) = true
}

/** Память круга, которой нет: у `EncryptedCircleStore` не создались шифрованные prefs (#1076). */
private class ForgetfulCircleStore : com.point.core.flow.CircleStore {
    override fun current(): List<com.point.core.flow.CircleDevice>? = null
    override suspend fun save(devices: List<com.point.core.flow.CircleDevice>) = Unit
    override suspend fun clear() = Unit
}

private class FakePcLinks : com.point.core.flow.PcLinks {
    var pc: com.point.core.flow.LinkedPc? = null
    override fun current() = pc
    override suspend fun save(pc: com.point.core.flow.LinkedPc) { this.pc = pc }
    override suspend fun clear() { pc = null }
}

private class FakePcTransport : com.point.core.flow.PcTransport {
    var outbox: List<com.point.core.flow.PcOutboxEntry> = emptyList()
    var outboxFetches = 0
    var downloadOk = true

    /** Вещи, которые не скачиваются никогда — как письмо больше предела дороги. */
    var failingDownloads: Set<Int> = emptySet()

    var capsDelayMs = 0L
    val acked = mutableListOf<Int>()
    var pushedPhoneCaps: List<com.point.core.flow.PcRemoteAction> = emptyList()
    val sent = mutableListOf<Map<String, String>>()

    /** Судьба письма — обычное значение, а не исключение: выключенный компьютер молчит, не падает. */
    var outcome: com.point.core.flow.PcSendOutcome = com.point.core.flow.PcSendOutcome.Sent()

    /** Что видно на экране, пока письмо ещё в пути (#1269): отправка — сетевой круг. */
    var atSend: ((Map<String, String>) -> Unit)? = null

    /** Что видно на экране в тот миг, когда шаг начался (#1386). */
    var atFetchOutbox: (() -> Unit)? = null
    var atDownload: ((Int) -> Unit)? = null

    override suspend fun send(
        pc: com.point.core.flow.LinkedPc,
        obj: com.point.core.model.PointObject,
        fileName: String,
        meta: Map<String, String>,
        action: String?,
    ): com.point.core.flow.PcSendOutcome {
        atSend?.invoke(meta)
        sent += meta
        return outcome
    }

    /** Два разговора с компьютером шли внахлёст — знание о круге писалось в два голоса (#1076). */
    var capsOverlapped = false
    private var capsInFlight = 0

    override suspend fun fetchCaps(pc: com.point.core.flow.LinkedPc): List<com.point.core.flow.PcRemoteAction>? {
        capsInFlight++
        if (capsInFlight > 1) capsOverlapped = true
        try {
            if (capsDelayMs > 0) kotlinx.coroutines.delay(capsDelayMs)
        } finally {
            capsInFlight--
        }
        return listOf(com.point.core.flow.PcRemoteAction("pc-open", "Открыть на компьютере"))
    }
    /** Разговор с компьютером идёт через сервер и занимает время — ответ отстаёт от вопроса. */
    var fetchDelayMs = 0L
    var ackDelayMs = 0L

    override suspend fun fetchOutbox(pc: com.point.core.flow.LinkedPc): List<com.point.core.flow.PcOutboxEntry>? {
        outboxFetches++
        atFetchOutbox?.invoke()
        val seen = outbox
        if (fetchDelayMs > 0) kotlinx.coroutines.delay(fetchDelayMs)
        return seen
    }
    override suspend fun downloadOutboxFile(pc: com.point.core.flow.LinkedPc, id: Int, targetPath: String): Boolean {
        atDownload?.invoke(id)
        if (!downloadOk || id in failingDownloads) return false
        java.io.File(targetPath).apply { parentFile?.mkdirs(); writeText("pulled-$id") }
        return true
    }
    /** Подтверждённое исчезает из очереди, как на реле: второй раз его телефону не привезут. */
    override suspend fun ackOutbox(pc: com.point.core.flow.LinkedPc, id: Int) {
        if (ackDelayMs > 0) kotlinx.coroutines.delay(ackDelayMs)
        acked += id
        outbox = outbox.filterNot { it.id == id }
    }
    override suspend fun pushPhoneCaps(pc: com.point.core.flow.LinkedPc, caps: List<com.point.core.flow.PcRemoteAction>): Boolean {
        pushedPhoneCaps = caps
        return true
    }

    var sentSecrets: com.point.core.flow.SharedSecrets? = null
        private set
    var secretsReply: com.point.core.flow.SharedSecrets? = null

    override suspend fun exchangeSecrets(
        pc: com.point.core.flow.LinkedPc,
        mine: com.point.core.flow.SharedSecrets,
    ): com.point.core.flow.SharedSecrets? {
        sentSecrets = mine
        return secretsReply
    }
}

private class FakeChosenApps : com.point.core.flow.ChosenApps {
    val recorded = mutableListOf<com.point.core.flow.ChosenApp>()
    override fun all() = recorded.toList()
    override suspend fun record(app: com.point.core.flow.ChosenApp) { recorded += app }
}
