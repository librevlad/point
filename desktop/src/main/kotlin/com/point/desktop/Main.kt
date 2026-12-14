package com.point.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.point.core.flow.usable
import com.point.core.model.tr
import java.awt.FileDialog
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import com.point.core.ui.drawPointMark

private const val SCREEN_GRAB_DELAY_MS = 220L

/**
 * Окно выходит вперёд на каждый явный зов (#1019, решение владельца 20.08.2026, вариант B):
 * и скрытое, и уже видимое, но погребённое под чужими окнами. Зов, случившийся раньше, чем
 * окно собрано (запуск с файлом), не пропадает — исполняется первым кадром. Сам подъём —
 * дело окна ОС, здесь только «когда».
 */
@Composable
internal fun RaiseOnCall(raise: RaiseSignal, bringToFront: () -> Unit) {
    val calls by raise.calls.collectAsState()
    LaunchedEffect(calls) {
        if (calls > 0) bringToFront()
    }
}

fun main(args: Array<String>) {
    val pointDir = File(System.getProperty("user.home"), ".point-pc")

    val handed = runCatching { SendToRunning.handOff(filesFromArgs(args), pointDir) }.getOrDefault(false)
    if (handed) return

    val instanceLock = SendToRunning.takeLock(pointDir)
    val config = FilePcConfig(pointDir).load()
    val inbox = Inbox(File(System.getProperty("user.home"), "Point"))

    val clipboard = TextClipboard { text ->
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    }
    val opener = SystemOpener { file -> java.awt.Desktop.getDesktop().open(file) }

    // Браузер компьютера — одна дверь на всех, кому он нужен (#1087): «Открыть» со ссылкой,
    // «Открыть в браузере» и вход в аккаунт зовут её же. Отказ дверь не гасит — иначе
    // «Браузер не открылся» никогда не доходит до человека.
    val browse = SystemBrowser()

    val printer = object : Printer {
        override fun name(): String? =
            runCatching { javax.print.PrintServiceLookup.lookupDefaultPrintService()?.name }.getOrNull()

        override fun print(file: File) = java.awt.Desktop.getDesktop().print(file)

        override fun printAsking(file: File): Boolean = runCatching {
            val job = java.awt.print.PrinterJob.getPrinterJob()
            if (!job.printDialog()) return@runCatching false

            java.awt.Desktop.getDesktop().print(file)
            true
        }.getOrDefault(false)
    }
    val revealer = FileRevealer { file ->
        when {
            System.getProperty("os.name").lowercase().contains("win") ->
                ProcessBuilder("explorer.exe", "/select,", file.absolutePath).start()
            System.getProperty("os.name").lowercase().contains("mac") ->
                ProcessBuilder("open", "-R", file.absolutePath).start()
            else -> java.awt.Desktop.getDesktop().open(file.parentFile)
        }
    }

    lateinit var state: DesktopState

    // Окно в две панели и панель у значка трея (макет 19.10.2026). Окно видно с запуска;
    // панель — по щелчку значка.
    val windowVisible = kotlinx.coroutines.flow.MutableStateFlow(true)
    val popoverVisible = kotlinx.coroutines.flow.MutableStateFlow(false)

    // Явный зов из проводника: окно видимо и один раз выходит вперёд (#1019, вариант B).
    // Прежде зов делал ровно «видимо» — скрытое показывалось, но не поднималось, а видимое
    // под чужими окнами не менялось вообще.
    val raise = RaiseSignal()
    fun summon() {
        windowVisible.value = true
        raise.call()
    }

    // Просьба человека «побудь открытым»: без неё окно уходит по потере фокуса и
    // принести в него файл мышью нечем — за файлом человек уходит в проводник (#546).
    val openRequest = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val peek = PeekState { System.currentTimeMillis() }
    val saveTarget = SaveTarget { file ->
        val dialog = FileDialog(null as java.awt.Frame?, tr("Сохранить в…"), FileDialog.SAVE)
        dialog.file = file.name
        dialog.isVisible = true
        val dir = dialog.directory ?: return@SaveTarget null
        val name = dialog.file ?: return@SaveTarget null
        val target = File(dir, name)
        file.copyTo(target, overwrite = true)
        target.absolutePath
    }

    val screenGrab = ScreenGrab(File(System.getProperty("user.home"), "Point/screens"))
    val downloader = YtDlpDownloader(File(System.getProperty("user.home"), "Point/downloads")) { files ->

        // Скачанное приходит в ленту объектом; пусто — честный отказ со следом (PC3/P9).
        if (files.isEmpty()) {
            state.say(tr("Видео не скачалось — подробности в ~/Point/downloads/yt-dlp.log"))
        } else {
            files.forEach { state.onReceived(inbox.addFile(it.absolutePath), ObjectSource.LOCAL) }
        }
    }
    // Запись, ушедшая из очереди, доходит до «ПУТИ» — забрал ли её телефон или убрал срок
    // (#1336, #1344). Журнал рождается ниже очереди, поэтому шов подключается, как только он
    // есть, — тем же приёмом, что и стук (#1079).
    var outboxEntryGoneLate: (Int, Boolean) -> Unit = { _, _ -> }
    val outbox = Outbox(
        File(System.getProperty("user.home"), "Point/outbox"),
        onGone = { id, taken -> outboxEntryGoneLate(id, taken) },
    )

    val officeToPdf = LocalOfficeToPdf()

    val serverUrl = com.point.core.flow.PointServer.base(config.server)
    val accountStore = FileAccountStore(pointDir)

    // Связаны ли устройства — знает аккаунт, а он рождается ниже исполнителей: шов подключается,
    // как только он есть (тот же приём, что у стука, #1079). До того — по тому, что лежит на диске.
    var linked: () -> Boolean = { accountStore.current() != null }

    val deviceKeys = FileDeviceKeys(pointDir)

    val entities = com.point.core.flow.RegexEntityExtractor()

    // Сетевая ли способность — знание живёт у самой способности (#855): исполнители
    // «Понять», «Перевести», «Дать ссылку» называют себя местными, хотя отдают байты наружу.
    var pcCloudReader: PcCloudOcrRealizer? = null
    // «В Excel» — общее действие из :core:flow, у компьютера свои органы (#1369):
    // файлы, кадр для модели, ключи из конфига — те же, что человек вписал на телефоне.
    val excelStore = PcScratchStore(java.io.File(pointDir, "scratch"))

    // Фон отделяется на самом компьютере (#1379): модель малая и исполняется OpenCV.
    val pcRemover = PcBackgroundRemover(excelStore)
    val pcCompositor = PcImageCompositor(excelStore)
    // Одна связка — ключи человека, а за ними проба Point (#477): ею читают «В Excel», «Понять»,
    // «Перевести» и «AI» (#1379: «пк должен все уметь не хуже телефона»). Порядок тот же, что
    // на телефоне: свой ключ первым и мимо сервера, проба — пока ключа нет.
    val aiQuota = com.point.core.flow.MemoryPointAiQuota()
    val pcOwnKeys = com.point.core.flow.UserKeyLlmClient(
        userKeys = PcUserKeys(pointDir),
        http = com.point.core.flow.UrlConnectionHttpJson(),
        store = excelStore,
        facts = PcAiFacts(),
        privacy = PcCloudPrivacy(pointDir),
        frames = PcModelFrames,
    )
    val pcPointAi = com.point.core.flow.PointAiLlmClient(
        account = { accountStore.current() },
        serverUrl = serverUrl,
        http = com.point.core.flow.UrlConnectionHttpJson(),
        store = excelStore,
        quota = aiQuota,
        frames = PcModelFrames,
    )
    val pcLlm = com.point.core.flow.FallbackLlmClient(
        providers = listOf(pcOwnKeys, pcPointAi),
        facts = PcAiFacts(),

        // Спросить о сети у компьютера нечем: сорвавшийся вызов назовёт причину сам.
        network = com.point.core.flow.NetworkAvailability { true },
        privacy = PcCloudPrivacy(pointDir),
    )
    val excelKeys = com.point.core.flow.AiReadiness { pcLlm.configured }
    val pcKnowledge = com.point.core.flow.GraphKnowledge(excelStore, PcPdfTextKnowledge())
    val pcDocx = com.point.core.flow.OoxmlDocxWriter(excelStore, PcEvidenceCrops())
    val pcEyes = object : com.point.core.flow.TextRecognizer {
        override suspend fun recognize(obj: com.point.core.model.PointObject): String =
            runCatching { pcCloudReader!!.readFrame(java.io.File(obj.uri.value), obj.mime) }.getOrDefault("")
    }
    // Речь (#1379): общий клиент Whisper с ключом компьютера; готовность — есть ли ключ.
    val pcSpeech = pcSpeechEngine { speechCall(FilePcConfig(pointDir).load()) }
    val pcSpeechReady = com.point.core.flow.SpeechReadiness { com.point.core.flow.speechKeyNeeds(listOf(pcSpeech)) }
    // Весь реестр умений компьютера собирается в одном месте (#1415): то же множество едет
    // телефону объявлением и снимается тестом — новое умение прибавляется там, а не здесь.
    val capabilities = desktopCapabilities(speechReady = pcSpeechReady, aiKeys = excelKeys) {
        accountStore.current() != null
    }

    // Аккаунт рождается ниже исполнителей; стук подключается, как только он есть (#1079).
    var knockPhoneLate: suspend (com.point.core.model.PointObject) -> Unit = {}
    var resolverLate: com.point.core.flow.Resolver? = null
    val resolver = DesktopResolver(
        realizers = setOf(
            PcOpenRealizer(opener, browse),
            PcCopyRealizer(clipboard, imageClipboard = ::writeSystemClipboard),
            PcRevealRealizer(revealer),
            PcSaveAsRealizer(saveTarget),
            PcDownloadRealizer(downloader),
            PcToPhoneRealizer(outbox, knockPhone = { obj -> knockPhoneLate(obj) }, linked = { linked() }),
            PcPrintRealizer(printer),
            PcOfficePdfRealizer(officeToPdf),
            PcPdfTextRealizer(PdfBoxText()),
            PcEntitiesRealizer(entities),
            PcQrRealizer(outbox),
            // Ссылка — общий исполнитель (#1379): знание объекта на обеих сторонах, а буфер —
            // орган компьютера сверху.
            com.point.core.flow.DropLinkRealizer(
                DesktopDropLink(serverUrl) { accountStore.current()?.deviceToken },
                PcTextInTemp,
                onLink = { clipboard.copy(it) },
                meta = com.point.core.flow.RealizerMeta(kind = com.point.core.flow.RealizerKind.CLOUD),
            ),
            PcUnzipRealizer(revealer),
            com.point.core.flow.OfficeRealizer(com.point.core.flow.OoxmlOfficeTextExtractor(), PcTextBesideDocument),
            PcShrinkImageRealizer(outbox),
            com.point.core.flow.TranscribeRealizer(pcSpeech, pcSpeechReady, JvmAudioLevel(), PcTextInTemp),
            PcCloudOcrRealizer({ FilePcConfig(pointDir).load().ocr }, entities).let { cloudReader ->
                pcCloudReader = cloudReader
                cloudReader
            },
            com.point.core.flow.PagesRealizer(PcPdfRasterizer()),
            com.point.core.flow.SlidesRealizer(excelStore, com.point.core.flow.OoxmlOfficeTextExtractor()),
            com.point.core.flow.RenewPeriodRealizer(
                com.point.core.flow.OoxmlSpreadsheetReader(),
                com.point.core.flow.OoxmlSpreadsheetWriter(excelStore),
            ),
            com.point.core.flow.FindRealizer(),
            com.point.core.flow.ExtractAllRealizer(excelStore, entities),
            com.point.core.flow.CorrectValueRealizer(),
            PcMergePdfRealizer(excelStore),
            PcPhotoHeadRealizer(),
            PcCleanMetadataRealizer(excelStore),
            com.point.core.flow.TakeFragmentRealizer(PcEvidenceCrops(), excelStore, PcUprightAngle),
            com.point.core.flow.HideAreaRealizer(PcImageRedactor(), excelStore),
            com.point.core.flow.SpeakRealizer(excelStore, PcTextToSpeech(), PcCloudPrivacy(pointDir)),
            com.point.core.flow.EmailRealizer(entities, PcUrlOpener()),
            com.point.core.flow.MapRealizer(entities, PcUrlOpener()),
            com.point.core.flow.EventRealizer(PcCalendar()),
            PcPageScanRealizer(com.point.core.flow.ScanCapability.ID, "scan", excelStore),
            com.point.core.flow.PageContourRealizer { path ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { pcHasPageContour(File(path)) }
            },
            PcPageScanRealizer(com.point.core.flow.ScanPlusCapability.ID, "scan-plus", excelStore),
            PcScanPdfRealizer(excelStore),
            PcNeedsOpenCv(com.point.core.flow.CutoutRealizer(pcRemover)),
            PcNeedsOpenCv(com.point.core.flow.BlurBgRealizer(pcRemover, pcCompositor)),
            PcNeedsOpenCv(com.point.core.flow.EnhancePhotoRealizer(PcPhotoEnhancer(excelStore))),
            PcNeedsOpenCv(
                PcPicksImage(com.point.core.flow.ReplaceBgRealizer(excelStore, pcRemover, pcCompositor)) { prompt ->
                    pickPicture(prompt)
                },
            ),
            pcReadDocumentRealizer(readPage = { page -> pcCloudReader!!.readFrame(page, "image/png") }),
            PcOpenLinkRealizer(browse),
            PcExcelRealizer(
                com.point.core.flow.ExcelRealizer(
                    providers = listOf(pcLlm),
                    writer = com.point.core.flow.OoxmlSpreadsheetWriter(excelStore),
                    cropper = PcEvidenceCrops(),
                    store = excelStore,
                    known = pcKnowledge,
                    rasterReader = PcDocumentRaster,
                    pdfRasterizer = PcPdfRasterizer(),
                    cloudPrivacy = PcCloudPrivacy(pointDir),
                ),
            ),
            com.point.core.flow.UnderstandRealizer(pcLlm),
            com.point.core.flow.TranslateRealizer(pcLlm, pcKnowledge),

            // Своего движка чтения у компьютера нет: снимок читает то же облако, что и
            // «Распознать текст», — иначе «В Word» на фото молчал бы (#1379).
            com.point.core.flow.WordRealizer(pcKnowledge, pcDocx, pcEyes),
            com.point.core.flow.WordPlusRealizer(pcLlm, pcKnowledge, pcDocx, pcEyes,
                com.point.core.flow.VisionOfficeReader(listOf(pcLlm),PcDocumentRaster,PcEvidenceCrops(),excelStore,
                    pcKnowledge,PcCloudPrivacy(pointDir))),
            com.point.core.flow.FixErrorsRealizer(pcLlm, pcKnowledge, excelStore),
            com.point.core.flow.FixErrorsStrongerRealizer(pcLlm),
            com.point.core.flow.ShoppingListRealizer(pcLlm),
            com.point.core.flow.JobReplyRealizer(pcLlm),

            // Глаза модели за ocr.space (#1377): у сервиса кончился дневной предел — смотрит
            // связка ключей человека, а не человек читает «попробуйте завтра».
            com.point.core.flow.CloudOcrRealizer(pcLlm, PcCloudPrivacy(pointDir)),
            com.point.core.flow.CloudOcrDirectRealizer(pcLlm, PcCloudPrivacy(pointDir), excelStore),

            // «AI» умеет перенаправить просьбу другому действию — резолвер рождается ниже,
            // поэтому сюда он приходит лениво, как и стук телефона (#1079).
            com.point.core.flow.AiRealizer(pcLlm, lazy { resolverLate!! }),
        ),
        capabilityIsNetwork = { id -> capabilities.any { it.id == id && it.meta.network } },
    )
    resolverLate = resolver
    // Приём файла по ссылке на компьютере (#727): разговор с сервером — общий с телефоном.
    val receiver = ReceiveOnPc(
        inbox = com.point.core.flow.HttpDropInbox(
            { serverUrl },
            { accountStore.current()?.deviceToken },

            // След сорвавшегося вызова — сюда, а не человеку на экран (#1077).
            log = { what, e -> println("[drop] " + what + ": " + e) },
        ),
        scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
        ),
        tmpDir = java.io.File(pointDir, "received").apply { mkdirs() },
        onArrived = { name, mime, path ->
            val item = inbox.receive(name, mime, emptyMap(), java.io.File(path).inputStream())
            state.onReceived(item, ObjectSource.DROPPED)
        },
    )
    receiver.onWaiting = { state.showReceiving(it) }

    val registry = DesktopRegistry(
        capabilities,

        // Дверь видна, только когда за ней есть исполнитель под этот объект (аудит, блок 1.6).
        runnable = resolver::canRun,
    )
    val accountScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
    )
    val account = DesktopAccount(
        scope = accountScope,
        store = accountStore,
        client = com.point.core.flow.HttpAccountClient(serverUrl, deviceKeys.keys().publicKey),

        // Вход в аккаунт браузером не держится: код и адрес человек видит на экране Point,
        // поэтому здесь отказ двери ожидание не обрывает (#1087).
        browser = { url -> runCatching { browse.open(url) } },
        deviceName = config.name,
        keys = deviceKeys,
        mySettings = { FilePcConfig(pointDir).accountSettings() },
        onSettings = { merged -> runCatching { FilePcConfig(pointDir).applyAccountSettings(merged) } },
        aiQuota = aiQuota,
    )
    linked = { account.account.value != null }

    val phoneCapsFile = File(pointDir, "phone-caps")

    val journalStore = FileJournalStore(File(pointDir, "journal"))

    // Настройка спрашивается на каждом звуке, а не запоминается: выключили — замолчал сразу.
    val portalSound = JvmPortalSound { FilePcConfig(pointDir).load().sound }
    state = DesktopState(
        registry, resolver, clipboard, outbox,
        persistPhoneCaps = { caps ->
            runCatching { phoneCapsFile.apply { parentFile?.mkdirs() }.writeText(com.point.core.flow.encodePcCaps(caps)) }
        },
        journalStore = journalStore,
        knockPhone = account::knockPhones,
        linked = { linked() },

        reopenPath = { path -> File(path).takeIf(File::isFile)?.let { inbox.addFile(it.absolutePath) } },

        // Результат действия — файл или набор частей («Страницы», «Слайды»): оба становятся
        // объектом ленты (#1407), набор — тем же манифестом, что и пачка брошенных файлов.
        landResult = inbox::land,
        consent = FileConsent(File(pointDir, "consent")),

        // Своего ключа нет, а проба доступна — вопрос о согласии называет её (#477), как на телефоне.
        aiService = {
            com.point.core.flow.POINT_AI_SERVICE_ID.takeIf {
                FilePcConfig(pointDir).load().aiKeys.mine.isEmpty() && aiQuota.usable(accountStore.current() != null)
            }
        },

        // Режим спрашивается на каждом действии, как и звук: поменяли — подействовало сразу.
        privacyLevel = { FilePcConfig(pointDir).load().privacy },

        // «Скинули с телефона — высветилась часть окна»: своя плашка, не системное
        // уведомление. Готовое здесь (PDF, скачанное) объявляется тем же путём.
        announce = { item, source ->
            peek.arrived(item, windowVisible.value || popoverVisible.value, source)

            // Звучит только прилёт с телефона (#650): пара к свипу ухода на той стороне.
            // Своё, здешнее и принесённое мышью, звука не просит — оно и так на глазах.
            if (source == ObjectSource.PHONE_RELAY) portalSound.arrived()
        },
    )
    // Оба стука — за просьбой и за уехавшим объектом — идут одной дорогой, одинаково
    // досматриваются и одинаково рассказывают: почта письмо взяла, а телефон мог и не
    // проснуться (#1108). Связку держит сторож `KnockIsWatchedTest`: возврат её к голому
    // `account::knockPhones` вернул бы то самое молчание при зелёном прогоне.
    knockPhoneLate = { obj -> state.knockAfterSending(obj) }
    outboxEntryGoneLate = { id, taken -> state.outboxEntryGone(id, taken) }

    val shellMenu = RegistryShellMenu()
    val sendTo = ShortcutSendToMenu()
    val installedExe = { installedExecutable(ProcessHandle.current().info().command().orElse(null)) }
    runCatching {
        val exe = installedExe()
        if (exe != null && FilePcConfig(pointDir).load().rightClick) {
            val wanted = shellCommandFor(exe)
            if (shellMenuNeedsUpdate(shellMenu.registeredCommand(), wanted)) {
                // При старте человек ничего не нажимал: сбой остаётся следом в логе (#1082).
                // Непрочитанный реестр сбоем записи не называется — и в логе тоже.
                when (shellMenu.register(wanted, SHELL_MENU_TITLE)) {
                    false -> println("[shell-menu] пункт меню файла в реестр не встал")
                    null -> println("[shell-menu] реестр не прочитался — про пункт меню файла не известно")
                    true -> Unit
                }
            }

            // «Отправить → Point» — другое меню Windows и живёт своей записью (#255).
            // След тот же, что у реестра выше: молчание Windows про ярлык записано молчанием,
            // а не «не встал», — иначе про ярлык в логе не остаётся ничего (#1082).
            if (shellMenuNeedsUpdate(sendTo.target(), exe.absolutePath)) {
                when (sendTo.register(exe)) {
                    false -> println("[shell-menu] ярлык «Отправить → Point» не встал")
                    null -> println("[shell-menu] Windows не ответила про ярлык «Отправить → Point»")
                    true -> Unit
                }
            }
        }
    }

    // Правда о пункте меню — в реестре и в папке «Отправить», а не в памяти экрана (#1082):
    // настройки читают её при показе, и после перезапуска переключатель говорит то, что есть,
    // а не то, что когда-то нажали. Очередь на реестр и папку «Отправить» живёт здесь, у самого
    // действия: экран настроек уходит и возвращается, а начатая запись — нет.
    val rightClick = RightClickSwitch(shellMenu, sendTo, installedExe)

    // Беда говорит словами, а не именем класса (#822): системное окно `Error` с
    // `CompactAppKt$CompactApp$18$2$11$1$1` человеку не объясняет ничего. След остаётся на
    // диске рядом с настройками, человеку достаётся фраза и совет.
    Thread.setDefaultUncaughtExceptionHandler { _, error ->
        keepTrouble(pointDir, error)
        runCatching { state.say(troubleWords(error)) }
    }

    // Брошенное на компьютере забывается само и по одному сроку (#1317, решение владельца
    // 29.08.2026): и то, что легло в папку, и то, что ждёт телефона в очереди.
    forgetAbandoned(inbox, outbox, System.currentTimeMillis())

    runCatching { com.point.core.flow.decodePcCaps(phoneCapsFile.readText()) }
        .getOrNull()?.let { state.setPhoneCaps(it, persist = false) }

    // Недоступность спрашивается в момент вопроса, а не замораживается при старте (#1092):
    // человек вошёл в аккаунт, включил принтер, вписал ключ — телефон видит это без
    // перезапуска компьютера, потому что объявление собирается на каждый запрос заново.
    fun pcUnavailableNow(): Map<String, String?> = mapOf(
        "pc-download" to if (downloader.available()) null else tr("на компьютере нет yt-dlp"),

        "pc-print" to whyCannotPrint(),
        "pdf" to officeToPdf.whyUnavailable(),

        "transcribe" to speechKeyMissing(pointDir),

        // «Дать ссылку» отсюда ушла (#1022, #1034): правило «без аккаунта выдавать некому»
        // живёт у самой способности и звучит по тапу на том устройстве, где нажали, — а
        // соседом эта способность больше не исполняется, и объявлять телефону нечего.
    )
    val pcBaseActions = phoneFacingActions(registry.all()).map { action ->
        action.copy(leavesCircle = resolver.leavesDevice(com.point.core.model.CapabilityId(action.id)))
    }
    fun pcRemoteActionsNow(): List<com.point.core.flow.PcRemoteAction> {
        val unavailable = pcUnavailableNow()

        // Режим спрашивается тут же, а не помнится копией (#1269): человек закрыл дорогу
        // наружу — телефон видит причину в самом объявлении, до тапа.
        return withWayOutClosed(
            pcBaseActions.map { it.copy(unavailable = unavailable[it.id]) },
            FilePcConfig(pointDir).load().privacy,
        )
    }

    // Запуск с файлом — такой же явный зов (#1019): окно выходит вперёд. Сам объект экран
    // открывает как любое прибытие: принятое до его сборки — не «уже виденное» (DSK-001).
    val fromArgs = filesFromArgs(args)
    fromArgs.forEach { file -> state.onReceived(inbox.addFile(file.absolutePath), ObjectSource.LOCAL) }
    if (fromArgs.isNotEmpty()) summon()

    val requests = RelayRequests(
        remoteActions = { pcRemoteActionsNow() },
        outbox = outbox,
        onPhoneCaps = state::setPhoneCaps,

        onSecrets = { theirs -> FilePcConfig(pointDir).mergeSecrets(theirs) },
        clipboardGet = ::readSystemClipboard,
        clipboardSet = ::writeSystemClipboard,
        onObject = { name, mime, meta, bytes, action, askedAgoMs ->

            // Результат просьбы возвращается ДОМОЙ, к своему объекту, а не приезжает новой
            // вещью (ADR-0001 §7): дом объекта не менялся, телефон был исполнителем.
            val home = meta[com.point.core.flow.PcExecFields.HOME]?.takeIf { it.isNotBlank() }
            if (home != null) {
                val born = if (com.point.core.flow.PcResultFields.hasObject(meta) && bytes.isNotEmpty()) {
                    inbox.receive(name, mime, meta - com.point.core.flow.PC_EXEC_META, bytes.inputStream())
                } else {
                    null
                }
                state.onExecutionResult(home, meta, born)
            } else {
                val item = inbox.receive(name, mime, meta, bytes.inputStream())
                state.onReceived(item, ObjectSource.PHONE_RELAY)
                action?.let { state.runRemoteActionNow(it, item, askedAgoMs = askedAgoMs) }
            }
        },
        log = { line -> println("[mailbox] " + line) },
        seen = SeenLetters(File(pointDir, "seen-letters")),
    )
    // Круг загружается при старте, а не после первого сбоя: пустые peers делали
    // каждое письмо «не открылось» до удачного refreshCircleNow (2026-08-09).
    account.refreshCircle()
    // Вошедшему пробу освежает круг; тому, кто не вошёл, — предложение войти ради неё (#477).
    if (accountStore.current() == null) account.refreshAiTrial()

    val relayPoller = RelayPoller(
        serverUrl = serverUrl,
        account = { accountStore.current() },
        peers = account::peers,
        secrets = com.point.core.flow.KeyStoreSecrets(deviceKeys),
        requests = requests,

        // Скачанное письмо ложится сюда до того, как приём подтверждён серверу, и
        // лежит, пока не разобрано: падение на разборе не стоит человеку объекта (#680).
        letters = com.point.core.flow.KeptLetters(File(pointDir, "letters")),
        onContact = state::heard,
        onUnknownSender = account::refreshCircleNow,
        log = { line -> println("[mailbox] " + line) },

        // Письмо, так и не принятое, называется человеку плашкой, а не строкой в консоль (#1409).
        onLost = state::say,
    ).also { it.start() }

    val handOffs = Thread({
        while (true) {
            // «Открыть в Point» — человек сам позвал: окошко выходит само и вперёд.
            // Вторая копия не живёт: она отдаёт принесённое этой и уходит.
            runCatching {
                SendToRunning.serveHandOffs(
                    pointDir,
                    receive = { file -> state.onReceived(inbox.addFile(file.absolutePath), ObjectSource.LOCAL) },
                    summon = ::summon,
                )
            }
            runCatching { Thread.sleep(1_000) }.getOrElse { return@Thread }
        }
    }, "point-handoff").apply { isDaemon = true }.also { it.start() }

    // Рабочая область (без панели задач) — в координатах интерфейса.
    val workArea = runCatching {
        val b = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        ScreenArea(b.x, b.y, b.width, b.height)
    }.getOrDefault(ScreenArea(0, 0, 1280, 720))

    application {
        val visible by windowVisible.collectAsState()
        val popover by popoverVisible.collectAsState()

        // Point живёт у трея: закрыть окно = спрятать его, выход — из меню трея.
        // Непросмотренное прибытие оставляет след на иконке (PC3): peek легко пропустить.
        val freshIds by state.fresh.collectAsState()
        val icon = androidx.compose.runtime.remember(freshIds.isNotEmpty()) {
            pointGlyph(badge = freshIds.isNotEmpty())
        }
        Tray(
            icon = icon,
            tooltip = if (freshIds.isEmpty()) "Point" else tr("Point — есть новое"),
            onAction = { popoverVisible.value = !popoverVisible.value },
            menu = {
                Item(tr("Открыть Point")) { summon() }
                Item(tr("Панель Point")) { popoverVisible.value = true }

                Item(tr("Выход")) {
                    relayPoller.stop()
                    handOffs.interrupt()
                    runCatching { instanceLock?.release() }
                    exitApplication()
                }
            },
        )

        // Одни на оба окна: файл с диска, брошенное, буфер, снимок, приём по ссылке.
        val pickFile: () -> Unit = {
            val dialog = FileDialog(null as java.awt.Frame?, tr("Выбрать файл"), FileDialog.LOAD)
            dialog.isMultipleMode = true
            dialog.isVisible = true
            val files = dialog.files.orEmpty().map { it.absolutePath }
            if (files.isNotEmpty()) state.receiveFiles(inbox, files, ObjectSource.LOCAL)
        }
        val filesDropped: (List<File>) -> Unit = { files ->
            state.receiveFiles(inbox, files.map { it.absolutePath }, ObjectSource.DROPPED)
        }
        val textDropped: (String) -> Unit = { text -> state.onReceived(inbox.addText(text), ObjectSource.DROPPED) }

        // Картинка со страницы приходит пикселями, а не файлом: чтобы стать объектом, ей
        // нужен свой файл — снимок ложится в ту же папку (#546).
        val imageDropped: (java.awt.image.BufferedImage) -> Unit = { picture ->
            val png = java.io.ByteArrayOutputStream()
            val written = runCatching { javax.imageio.ImageIO.write(picture, "png", png) }.getOrDefault(false)
            if (!written) {
                state.say(tr("Картинку не удалось сохранить — сохраните её на диск и бросьте файлом"))
            } else {
                state.onReceived(
                    inbox.receive(tr("Картинка.png"), "image/png", emptyMap(), png.toByteArray().inputStream()),
                    ObjectSource.DROPPED,
                )
            }
        }
        val clipboardTaken: (com.point.core.flow.ClipboardPayload) -> Unit = { brought ->
            val item = if (brought.isText) {
                inbox.addText(brought.text())
            } else {
                inbox.receive(brought.name, brought.mime, emptyMap(), brought.bytes.inputStream())
            }
            state.onReceived(item, ObjectSource.CLIPBOARD)
        }

        // Снимок ждёт, пока окна Point уйдут с экрана: прежде окно пряталось и показывалось
        // в одном такте интерфейса, и на снимок попадал сам Point.
        val grabScreen: suspend () -> File? = {
            val wasWindow = windowVisible.value
            val wasPopover = popoverVisible.value
            windowVisible.value = false
            popoverVisible.value = false
            kotlinx.coroutines.delay(SCREEN_GRAB_DELAY_MS)
            val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { screenGrab.take() }
            windowVisible.value = wasWindow
            popoverVisible.value = wasPopover

            // Снимок сделан здесь, а не брошен в окно: прежде он приходил дорогой брошенных
            // файлов, и в «Недавнем» снимок экрана был подписан «перетащен».
            file?.also { state.receiveFiles(inbox, listOf(it.absolutePath), ObjectSource.LOCAL) }
        }
        val receiveFile: () -> Unit = { receiver.start { why -> state.say(why) } }
        val cancelReceive: () -> Unit = { receiver.cancel() }

        val place = windowBounds(workArea)
        val windowState = androidx.compose.ui.window.rememberWindowState(
            position = androidx.compose.ui.window.WindowPosition(place.x.dp, place.y.dp),
            size = androidx.compose.ui.unit.DpSize(place.width.dp, place.height.dp),
        )
        Window(
            visible = visible,
            state = windowState,
            onCloseRequest = { windowVisible.value = false },
            undecorated = true,
            transparent = true,
            resizable = true,

            // Обычное окно не висит поверх чужой работы (владелец 12.08.2026: «сделай
            // десктопное окно нормальным»).
            alwaysOnTop = false,
            title = "Point",
            icon = androidx.compose.runtime.remember { pointGlyph() },
        ) {
            // «Поверх всех» не возвращается (#1019); если Windows вместо подъёма мигнёт
            // панелью задач — это принятый системный предел.
            RaiseOnCall(raise) {
                window.toFront()
                window.requestFocus()
            }
            LaunchedEffect(Unit) { window.minimumSize = java.awt.Dimension(COMPACT_WIDTH, WINDOW_MIN_HEIGHT) }
            val maximized = windowState.placement == androidx.compose.ui.window.WindowPlacement.Maximized
            val chrome = com.point.desktop.ui.WindowChrome(
                dragArea = { modifier, content ->
                    WindowDraggableArea(modifier) { content() }
                },
                onMinimize = { windowState.isMinimized = true },
                onToggleMaximize = {
                    windowState.placement = if (maximized) {
                        androidx.compose.ui.window.WindowPlacement.Floating
                    } else {
                        androidx.compose.ui.window.WindowPlacement.Maximized
                    }
                },
                maximized = maximized,
                resizeGrip = { modifier ->
                    com.point.desktop.ui.ResizeGrip(
                        size = { windowState.size },
                        onSize = { wanted ->
                            windowState.size = androidx.compose.ui.unit.DpSize(
                                wanted.width.coerceAtLeast(COMPACT_WIDTH.dp),
                                wanted.height.coerceAtLeast(WINDOW_MIN_HEIGHT.dp),
                            )
                        },
                        modifier = modifier,
                    )
                },
            )
            com.point.desktop.ui.PointDesktopTheme {
                com.point.desktop.ui.PointWindow(
                    state = state,
                    config = config,
                    account = account,
                    openObject = openRequest,
                    onObjectOpened = { openRequest.value = null },
                    chrome = chrome,
                    onFilesDropped = filesDropped,
                    onTextDropped = textDropped,
                    onImageDropped = imageDropped,
                    onClipboardTaken = clipboardTaken,
                    onPickFile = pickFile,
                    onReceiveFile = receiveFile,
                    onCancelReceive = cancelReceive,
                    onWipe = { inbox.wipe() },
                    onSaveSettings = { changed ->
                        runCatching { FilePcConfig(pointDir).save(changed) }

                        // Выбранное человеком уезжает сейчас, а не при следующем обновлении
                        // круга (#1085): иначе экран говорит одно, а сервер и телефон знают
                        // другое.
                        runCatching { account.syncSettings() }
                    },

                    // Меню Windows трогается по тапу его выключателя, а не каждым сохранением
                    // настроек: сюда не приходит буква имени компьютера. Человек нажал сам,
                    // поэтому «встал ли пункт» уезжает ответом в настройки — переключатель не
                    // говорит «Показывается» поверх пустого реестра (#1082). Выключение отвечает
                    // по эффекту тоже — снято ли: константа «снято» была бы тем же молчанием.
                    onRightClick = rightClick::set,
                    rightClickHolds = rightClick::holds,
                    // «Убрать прямо сейчас» убирает всё, что Point помнит здесь, а не только
                    // файлы старше суток (#1081): само по себе старое по-прежнему уходит при
                    // запуске, а кнопка делает то, что на ней написано.
                    onSweepNow = { state.forgetEverything { inbox.wipe() } },
                    onGrabScreen = grabScreen,
                    onOpenUrl = { url -> runCatching { browse.open(url) } },
                    onHide = { windowVisible.value = false },
                )
            }
        }

        // Панель у трея: «Новый объект» и «Недавнее»; выбранное открывается в окне.
        val corner = compactBounds(workArea)
        Window(
            visible = popover,
            state = androidx.compose.ui.window.rememberWindowState(
                position = androidx.compose.ui.window.WindowPosition(corner.x.dp, corner.y.dp),
                size = androidx.compose.ui.unit.DpSize(corner.width.dp, corner.height.dp),
            ),
            onCloseRequest = { popoverVisible.value = false },
            undecorated = true,
            transparent = true,
            resizable = false,
            alwaysOnTop = false,
            title = tr("Point — панель"),
            icon = androidx.compose.runtime.remember { pointGlyph() },
        ) {
            LaunchedEffect(popover) {
                if (popover) {
                    window.toFront()
                    window.requestFocus()
                }
            }
            com.point.desktop.ui.PointDesktopTheme {
                com.point.desktop.ui.PopoverPane(
                    state = state,
                    onOpen = { item ->
                        openRequest.value = item.obj.id
                        popoverVisible.value = false
                        summon()
                    },
                    onOpenWindow = {
                        popoverVisible.value = false
                        summon()
                    },
                    onHide = { popoverVisible.value = false },
                    onPickFile = pickFile,
                    onFilesDropped = filesDropped,
                    onTextDropped = textDropped,
                    onImageDropped = imageDropped,
                    onClipboardTaken = clipboardTaken,
                    onGrabScreen = grabScreen,
                    onReceiveFile = receiveFile,
                    onCancelReceive = cancelReceive,
                    account = account,
                )
            }
        }

        // «Высветилась часть окна»: плашка на месте панели у трея, сама гаснет по сроку.
        val peekTick by peek.pulse.collectAsState()
        val shown = peekTick?.let { peek.current() }
        if (shown != null && !visible && !popover) {
            LaunchedEffect(peekTick) {
                kotlinx.coroutines.delay(PEEK_LIFETIME_MS + 100)
                peek.current()
            }
            val place = peekBounds(workArea)
            Window(
                visible = true,
                state = androidx.compose.ui.window.rememberWindowState(
                    position = androidx.compose.ui.window.WindowPosition(place.x.dp, place.y.dp),
                    size = androidx.compose.ui.unit.DpSize(place.width.dp, place.height.dp),
                ),
                onCloseRequest = { peek.dismiss() },
                undecorated = true,
                transparent = true,
                resizable = false,
                alwaysOnTop = true,
                focusable = false,
                title = tr("Point — пришло"),
            ) {
                com.point.desktop.ui.PointDesktopTheme {
                    com.point.desktop.ui.PeekCard(
                        item = shown,
                        source = peek.sourceOfCurrent() ?: ObjectSource.PHONE_RELAY,
                        onOpen = {
                            peek.take()?.let { arrived ->
                                openRequest.value = arrived.obj.id
                                summon()
                            }
                        },
                        onDismiss = { peek.dismiss() },
                    )
                }
            }
        }
    }
}

/** Ниже окно не сжимается: шапка, кнопка «Новый объект» и пара строк списка обязаны уместиться. */
private const val WINDOW_MIN_HEIGHT = 520

/**
 * Знак Point на ПК — тот же, что лончер-иконка телефона (решение владельца:
 * все иконки — портал-кольцо из дизайна): тёмная плашка, светящееся кольцо
 * светлым кверху и синим книзу. Рисуется кодом — фон прозрачен, читается в 16 px.
 */
private fun pointGlyph(badge: Boolean = false): androidx.compose.ui.graphics.painter.Painter =
    object : androidx.compose.ui.graphics.painter.Painter() {
        override val intrinsicSize = androidx.compose.ui.geometry.Size(64f, 64f)
        override fun androidx.compose.ui.graphics.drawscope.DrawScope.onDraw() {
            drawPointMark(badge = badge)
        }
    }

private fun speechKeyMissing(pointDir: java.io.File): String? =
    if (FilePcConfig(pointDir).load().speech.key.isNotBlank()) {
        null
    } else {
        tr("на компьютере не задан ключ расшифровки")
    }

private fun whyCannotPrint(): String? {
    val systemPrints = runCatching {
        java.awt.Desktop.isDesktopSupported() &&
            java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.PRINT)
    }.getOrDefault(false)
    if (!systemPrints) return tr("этот компьютер не умеет печатать")

    val printer = runCatching { javax.print.PrintServiceLookup.lookupDefaultPrintService() }.getOrNull()
    return if (printer == null) tr("на компьютере нет принтера") else null
}
