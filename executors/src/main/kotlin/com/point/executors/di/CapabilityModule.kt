package com.point.executors.di

import com.point.executors.CorrectValueCapabilityOnPhone
import com.point.executors.CorrectValueRealizerOnPhone
import com.point.core.flow.ActionAvailability
import com.point.core.flow.BubblePolicy
import com.point.core.flow.AppLauncher
import com.point.core.flow.Capability
import com.point.core.flow.ChosenApps
import com.point.core.flow.CapabilityRegistry
import com.point.core.flow.Realizer
import com.point.core.flow.AiChatResponder
import com.point.core.flow.Resolver
import com.point.executors.ExtractAllCapabilityOnPhone
import com.point.executors.AppCapability
import com.point.executors.PcCapability
import com.point.executors.PcRealizer
import com.point.executors.AppOpenRealizer
import com.point.executors.remotePcCapabilities
import com.point.executors.remotePcRealizers
import com.point.executors.CallCapability
import com.point.executors.CallRealizer
import com.point.executors.EmailCapabilityOnPhone
import com.point.executors.EventCapabilityOnPhone
import com.point.executors.MapCapabilityOnPhone
import com.point.executors.OpenInCapability
import com.point.executors.OpenInRealizer
import com.point.executors.PhoneAppsCapability
import com.point.executors.PhoneAppsRealizer
import com.point.executors.SmsCapability
import com.point.executors.SmsRealizer
import com.point.executors.ArchiveRealizer
import com.point.executors.BlurBgCapabilityOnPhone
import com.point.executors.HideAreaCapabilityOnPhone
import com.point.executors.TakeFragmentCapabilityOnPhone
import com.point.executors.DefaultBubblePolicy
import com.point.executors.DefaultCapabilityRegistry
import com.point.executors.DefaultResolver
import com.point.executors.ExcelCapabilityOnPhone
import com.point.executors.DeviceOcrRealizerOnPhone
import com.point.executors.CloudOcrCapabilityOnPhone
import com.point.executors.ExternalEyeOcrRealizerOnPhone
import com.point.executors.CloudOcrRealizerOnPhone
import com.point.executors.ExternalEyeCloudOcrRealizerOnPhone
import com.point.executors.CloudOcrDirectRealizerOnPhone
import com.point.executors.WordCapabilityOnPhone
import com.point.executors.WordRealizerOnPhone
import com.point.executors.WordPlusCapabilityOnPhone
import com.point.executors.FixErrorsCapabilityOnPhone
import com.point.executors.FixErrorsStrongerCapabilityOnPhone
import com.point.executors.FixErrorsRealizerOnPhone
import com.point.executors.FixErrorsStrongerRealizerOnPhone
import com.point.executors.ShoppingListCapabilityOnPhone
import com.point.executors.ShoppingListRealizerOnPhone
import com.point.executors.JobReplyCapabilityOnPhone
import com.point.executors.JobReplyRealizerOnPhone
import com.point.executors.AiCapabilityOnPhone
import com.point.executors.AiRealizerOnPhone
import com.point.executors.TranslateCapabilityOnPhone
import com.point.executors.TranslateRealizerOnPhone
import com.point.executors.OnDeviceTranslateRealizerOnPhone
import com.point.executors.UnderstandCapabilityOnPhone
import com.point.executors.UnderstandRealizerOnPhone
import com.point.executors.ExcelRealizerOnPhone
import com.point.executors.ExtractAllRealizerOnPhone
import com.point.executors.FindCapabilityOnPhone
import com.point.executors.FindRealizerOnPhone
import com.point.executors.LearningBubblePolicy
import com.point.executors.ImageRealizer
import com.point.executors.MergePdfCapabilityOnPhone
import com.point.executors.MergePdfRealizer
import com.point.executors.CopyCapability
import com.point.executors.CopyCardCapability
import com.point.executors.CopyCardRealizer
import com.point.executors.CopyRealizer
import com.point.executors.CutoutCapabilityOnPhone
import com.point.executors.EnhancePhotoCapabilityOnPhone
import com.point.executors.OpenCvPhotoEnhancer
import com.point.executors.OpenCvScan
import com.point.executors.OfficeRealizerOnPhone
import com.point.executors.OpenCapability
import com.point.executors.OpenRealizer
import com.point.executors.OpenUrlCapability
import com.point.executors.OpenUrlRealizer
import com.point.executors.PagesCapabilityOnPhone
import com.point.executors.ReadDocumentCapabilityOnPhone
import com.point.executors.ReadDocumentRealizerOnPhone
import com.point.executors.PagesRealizerOnPhone
import com.point.executors.SlidesCapabilityOnPhone
import com.point.executors.SlidesRealizerOnPhone
import com.point.executors.PdfRealizer
import com.point.executors.ReplaceBgCapabilityOnPhone
import com.point.executors.QrRealizer
import com.point.executors.ReadQrCapability
import com.point.executors.ReadQrRealizer
import com.point.executors.RenewPeriodCapabilityOnPhone
import com.point.executors.RenewPeriodRealizerOnPhone
import com.point.executors.ScanCapabilityOnPhone
import com.point.executors.ScanRealizer
import com.point.executors.ScanPlusCapabilityOnPhone
import com.point.executors.PageScanRealizer
import com.point.executors.ScanPdfCapabilityOnPhone
import com.point.executors.ScanPdfRealizer
import com.point.executors.ShootMoreCapability
import com.point.executors.ShootMoreRealizer
import com.point.executors.SaveAllCapability
import com.point.executors.SaveAllRealizer
import com.point.executors.SaveCapability
import com.point.executors.SaveRealizer
import com.point.executors.ShareAllCapability
import com.point.executors.ShareAllRealizer
import com.point.executors.ShareCapability
import com.point.executors.ShareRealizer
import com.point.executors.TranscribeCapabilityOnPhone
import com.point.executors.TranscribeRealizerOnPhone
import com.point.executors.SaveContactCapability
import com.point.executors.SaveContactRealizer
import com.point.executors.VCardCapability
import com.point.executors.VCardRealizer
import com.point.core.flow.ObjectClassifier
import com.point.core.flow.ObjectStore
import com.point.executors.OpenCvPaperWhitener
import com.point.executors.OpenCvStraightFrame
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.ElementsIntoSet
import dagger.multibindings.IntoSet

@Module
@InstallIn(SingletonComponent::class)
abstract class CapabilityModule {

    @Binds abstract fun registry(impl: DefaultCapabilityRegistry): CapabilityRegistry
    @Binds abstract fun resolver(impl: DefaultResolver): Resolver

    @Binds abstract fun actionAvailability(impl: com.point.executors.RealizerAvailability): ActionAvailability
    @Binds abstract fun bubblePolicy(impl: LearningBubblePolicy): BubblePolicy

    @Binds @IntoSet abstract fun dropLinkReal(r: com.point.executors.DropLinkRealizerOnPhone): Realizer

    @Binds @IntoSet @OwnCapabilities abstract fun correctValueCap(c: CorrectValueCapabilityOnPhone): Capability
    @Binds @IntoSet abstract fun correctValueReal(r: CorrectValueRealizerOnPhone): Realizer

    @Binds @IntoSet @OwnCapabilities abstract fun pcCap(c: PcCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun shareCap(c: ShareCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun saveCap(c: SaveCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun saveAllCap(c: SaveAllCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun shareAllCap(c: ShareAllCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun mergePdfCap(c: MergePdfCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun scanPdfCap(c: ScanPdfCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun shootMoreCap(c: ShootMoreCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun openCap(c: OpenCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun extractAllCap(c: ExtractAllCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun openInCap(c: OpenInCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun openUrlCap(c: OpenUrlCapability): Capability

    @Binds @IntoSet @OwnCapabilities abstract fun callCap(c: CallCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun smsCap(c: SmsCapability): Capability

    // Действие приехало 10.08.2026 (#466), но в реестр не попало — и для человека его не
    // существовало: «не могу отправить в гетконтакт» (живой прогон 12.08.2026). Регистрация
    // и есть вся починка.
    @Binds @IntoSet @OwnCapabilities abstract fun phoneAppsCap(c: PhoneAppsCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun emailCap(c: EmailCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun mapCap(c: MapCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun eventCap(c: EventCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun copyCardCap(c: CopyCardCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun vcardCap(c: VCardCapability): Capability

    @Binds @IntoSet @OwnCapabilities abstract fun saveContactCap(c: SaveContactCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun copyCap(c: CopyCapability): Capability

    @Binds @IntoSet @OwnCapabilities abstract fun findCap(c: FindCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun pagesCap(c: PagesCapabilityOnPhone): Capability

    // «Слайды» раскладывают презентацию так же, как «Страницы» — PDF (#1105).
    @Binds @IntoSet @OwnCapabilities abstract fun slidesCap(c: SlidesCapabilityOnPhone): Capability

    // Сканированный PDF читается одним действием (#1014): страницы → чтение → знание на PDF.
    @Binds @IntoSet @OwnCapabilities abstract fun readDocumentCap(c: ReadDocumentCapabilityOnPhone): Capability
    @Binds @IntoSet abstract fun readDocumentReal(r: ReadDocumentRealizerOnPhone): Realizer
    @Binds @IntoSet @OwnCapabilities abstract fun translateCap(c: TranslateCapabilityOnPhone): Capability

    @Binds @IntoSet @OwnCapabilities abstract fun transcribeCap(c: TranscribeCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun speakCap(c: com.point.executors.SpeakCapabilityOnPhone): Capability

    @Binds @IntoSet @OwnCapabilities abstract fun excelCap(c: ExcelCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun renewPeriodCap(c: RenewPeriodCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun wordCap(c: WordCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun readQrCap(c: ReadQrCapability): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun scanCap(c: ScanCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun scanPlusCap(c: ScanPlusCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun cutoutCap(c: CutoutCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun blurBgCap(c: BlurBgCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun enhancePhotoCap(c: EnhancePhotoCapabilityOnPhone): Capability

    @Binds @IntoSet @OwnCapabilities abstract fun takeFragmentCap(c: TakeFragmentCapabilityOnPhone): Capability

    @Binds @IntoSet @OwnCapabilities abstract fun hideAreaCap(c: HideAreaCapabilityOnPhone): Capability

    @Binds @IntoSet @OwnCapabilities abstract fun replaceBgCap(c: ReplaceBgCapabilityOnPhone): Capability

    @Binds @IntoSet @OwnCapabilities abstract fun cloudOcrCap(c: CloudOcrCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun aiCap(c: AiCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun shoppingListCap(c: ShoppingListCapabilityOnPhone): Capability

    @Binds @IntoSet @OwnCapabilities abstract fun understandCap(c: UnderstandCapabilityOnPhone): Capability

    @Binds @IntoSet @OwnCapabilities abstract fun fixErrorsCap(c: FixErrorsCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun fixErrorsStrongerCap(c: FixErrorsStrongerCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun wordPlusCap(c: WordPlusCapabilityOnPhone): Capability
    @Binds @IntoSet @OwnCapabilities abstract fun jobReplyCap(c: JobReplyCapabilityOnPhone): Capability

    // «Очистить метаданные» — такое же своё умение, как остальные (#1256): без квалификатора
    // оно не попадало в набор для сверки с компьютером, и в день, когда компьютер объявит
    // `clean-metadata`, телефон счёл бы своё же умение чужим и показал вторую строку на то же
    // действие. Способность графики Android не трогает — её тут держит @Binds, в отличие от
    // реализатора ниже.
    @Binds @IntoSet @OwnCapabilities
    abstract fun cleanMetadataCap(c: com.point.executors.CleanMetadataCapabilityOnPhone): Capability

    @Binds @IntoSet abstract fun shareR(r: ShareRealizer): Realizer
    @Binds @IntoSet abstract fun saveR(r: SaveRealizer): Realizer
    @Binds @IntoSet abstract fun saveAllR(r: SaveAllRealizer): Realizer
    @Binds @IntoSet abstract fun shareAllR(r: ShareAllRealizer): Realizer
    @Binds @IntoSet abstract fun mergePdfR(r: MergePdfRealizer): Realizer
    @Binds @IntoSet abstract fun scanPdfR(r: ScanPdfRealizer): Realizer
    @Binds @IntoSet abstract fun shootMoreR(r: ShootMoreRealizer): Realizer
    @Binds @IntoSet abstract fun openR(r: OpenRealizer): Realizer
    @Binds @IntoSet abstract fun openInR(r: OpenInRealizer): Realizer
    @Binds @IntoSet abstract fun openUrlR(r: OpenUrlRealizer): Realizer
    @Binds @IntoSet abstract fun callR(r: CallRealizer): Realizer
    @Binds @IntoSet abstract fun smsR(r: SmsRealizer): Realizer
    @Binds @IntoSet abstract fun copyCardR(r: CopyCardRealizer): Realizer
    @Binds @IntoSet abstract fun vcardR(r: VCardRealizer): Realizer
    @Binds @IntoSet abstract fun saveContactR(r: SaveContactRealizer): Realizer
    @Binds @IntoSet abstract fun copyR(r: CopyRealizer): Realizer
    @Binds @IntoSet abstract fun extractAllR(r: ExtractAllRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun findR(r: FindRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun imageR(r: ImageRealizer): Realizer
    @Binds @IntoSet abstract fun pdfR(r: PdfRealizer): Realizer
    @Binds @IntoSet abstract fun pagesR(r: PagesRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun slidesR(r: SlidesRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun officeR(r: OfficeRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun archiveR(r: ArchiveRealizer): Realizer
    @Binds @IntoSet abstract fun translateR(r: TranslateRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun translateOnDeviceR(r: OnDeviceTranslateRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun transcribeR(r: TranscribeRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun speakR(r: com.point.executors.SpeakRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun excelR(r: ExcelRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun renewPeriodR(r: RenewPeriodRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun wordR(r: WordRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun qrR(r: QrRealizer): Realizer
    @Binds @IntoSet abstract fun readQrR(r: ReadQrRealizer): Realizer
    @Binds @IntoSet abstract fun scanR(r: ScanRealizer): Realizer



    @Binds @IntoSet abstract fun deviceOcrR(r: DeviceOcrRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun cloudOcrR(r: CloudOcrRealizerOnPhone): Realizer

    @Binds @IntoSet abstract fun externalEyeOcrR(r: ExternalEyeOcrRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun externalEyeCloudOcrR(r: ExternalEyeCloudOcrRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun cloudOcrDirectR(r: CloudOcrDirectRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun aiR(r: AiRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun shoppingListR(r: ShoppingListRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun understandR(r: UnderstandRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun phoneAppsR(r: PhoneAppsRealizer): Realizer

    @Binds @IntoSet abstract fun fixErrorsR(r: FixErrorsRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun fixErrorsStrongerR(r: FixErrorsStrongerRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun jobReplyR(r: JobReplyRealizerOnPhone): Realizer
    @Binds @IntoSet abstract fun pcR(r: PcRealizer): Realizer

    companion object {
        @Provides @IntoSet
        fun wordPlusR(
            llm:com.point.core.flow.LlmClient,
            providers:List<@JvmSuppressWildcards com.point.core.flow.LlmClient>,
            known:com.point.core.flow.CurrentKnowledge,
            docx:com.point.core.flow.DocxWriter,
            recognizer:com.point.core.flow.TextRecognizer,
            cropper:com.point.core.flow.EvidenceCropper,
            store:ObjectStore,
            privacy:com.point.core.flow.CloudPrivacySettings,
        ):Realizer=com.point.core.flow.WordPlusRealizer(llm,known,docx,recognizer,
            com.point.core.flow.VisionOfficeReader(providers,com.point.executors.PhoneDocumentRaster,cropper,store,known,privacy))


        @Provides
        fun executionPolicy(
            yolo: com.point.core.flow.YoloMode,
        ): com.point.core.flow.ExecutionPolicy =
            com.point.core.flow.DefaultExecutionPolicy(yolo)

        /**
         * Кого Resolver позовёт первым — для слова о цене на кнопке (#1413). Через Provider:
         * Resolver сам спрашивает реестр, и прямая зависимость замкнула бы круг. Берётся один
         * раз на реестр: исполнители (и объявление компьютера) собраны тогда же, когда и он.
         */
        @Provides
        fun chosenExecutor(resolver: javax.inject.Provider<Resolver>): com.point.core.flow.ChosenExecutor {
            val once by lazy { resolver.get() }
            return com.point.core.flow.ChosenExecutor { id, state -> once.chosenFor(id, state) }
        }

        /**
         * Орган «офис → PDF» живёт на компьютере (#403): телефон его не имеет и пересказом
         * не подменяет. Способность видит орган и сама решает, действие это или причина.
         */
        @Provides
        fun officeOrgan(
            caps: com.point.core.flow.PcCapsStore,
            links: com.point.core.flow.PcLinks,
        ): com.point.core.flow.OfficeOrgan = com.point.core.flow.PcOfficeOrgan(caps, links)

        // Дорогу чтения снимка называет телефон сам (#1021): словарь общий, слово — исполнителя.
        @Provides @ElementsIntoSet @OwnCapabilities
        fun sharedCaps(
            office: com.point.core.flow.OfficeOrgan,

            // Аккаунт спрашивается в момент вопроса (#1022): человек входит и выходит,
            // не перезапуская Point, и «Дать ссылку» обязана видеть нынешнее положение.
            account: com.point.core.flow.AccountStore,
        ): Set<Capability> =
            com.point.core.flow.capabilities.sharedCapabilities(
                office,
                ocrPromise = com.point.core.flow.OCR_ON_PHONE_PROMISE,
            ) { account.current() != null }.toSet()

        /**
         * «Скан» и «Скан с цветом» выравнивает один исполнитель (#1333): они отличались
         * только именем способности и пометкой `op`, а делали одно и то же.
         */
        @Provides @IntoSet @OwnCapabilities
        fun pageContourCapability(): Capability = com.point.core.flow.PageContourCapability()

        @Provides @IntoSet
        fun pageContourRealizer(): Realizer = com.point.core.flow.PageContourRealizer { path ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (!OpenCvScan.available) return@withContext false
                val bitmap = com.point.executors.Bitmaps.workFrame(path, 720)?.bitmap
                    ?: return@withContext false
                try {
                    OpenCvScan.hasPageContour(bitmap)
                } finally {
                    bitmap.recycle()
                }
            }
        }

        @Provides @ElementsIntoSet
        fun pageScanRealizers(store: ObjectStore): Set<Realizer> = setOf(
            PageScanRealizer(com.point.core.flow.ScanCapability.ID, "scan", store),
            PageScanRealizer(com.point.core.flow.ScanPlusCapability.ID, "scan-plus", store),
        )

        /** Фон отделяют, размывают и меняют одни исполнители на телефоне и компьютере (#1379). */
        @Provides @ElementsIntoSet
        fun backgroundRealizers(
            store: ObjectStore,
            remover: com.point.core.flow.BackgroundRemover,
            compositor: com.point.core.flow.ImageCompositor,
        ): Set<Realizer> = setOf(
            com.point.core.flow.CutoutRealizer(remover),
            com.point.core.flow.BlurBgRealizer(remover, compositor),
            com.point.core.flow.ReplaceBgRealizer(store, remover, compositor),
        )

        /** «Улучшить фото» — общим зрением OpenCV на самом телефоне (#433). */
        @Provides @IntoSet
        fun enhancePhotoRealizer(store: ObjectStore): Realizer =
            com.point.core.flow.EnhancePhotoRealizer(OpenCvPhotoEnhancer(store)) { OpenCvScan.available }

        /**
         * Кадр для второго захода чтения (#1041): обработка снимков живёт здесь, а понимание
         * кадра — в исследовании, и встречаются они на шве. @Provides, а не @Binds: тот же
         * урок, что с остальным, что трогает OpenCV.
         */
        @Provides
        fun straightFrame(store: ObjectStore): com.point.core.flow.StraightFrame =
            OpenCvStraightFrame(store)

        /**
         * Первая ступень того же второго захода — ровный свет без правки геометрии (#1046).
         * Живёт рядом со «Сканом» по той же причине, что и выпрямление: обработка снимков
         * здесь, а понимание кадра — в исследовании.
         *
         * @Provides, а не @Binds: класс трогает OpenCV, и @Binds роняет разрешение типов во
         * всём модуле KSP.
         */
        @Provides
        fun paperWhitener(store: ObjectStore): com.point.core.flow.PaperWhitener =
            OpenCvPaperWhitener(store)

        @Provides
        fun aiChatResponder(llm: com.point.core.flow.LlmClient): AiChatResponder = com.point.core.flow.AiChatResponderImpl(llm)

        @Provides @ElementsIntoSet @OwnCapabilities
        fun appCapabilities(chosen: ChosenApps): Set<Capability> =
            chosen.all().map { AppCapability(it) }.toSet()

        // @Provides, а не @Binds: у реализатора, который трогает графику Android, @Binds
        // роняет разрешение типов во всём модуле KSP — тот же урок, что с OpenCV.
        // Правило вырезки и замазывания живёт в `:core:flow` (#1379): у компьютера те же
        // исполнители со своими органами.
        @Provides @IntoSet
        fun takeFragmentR(
            cropper: com.point.core.flow.EvidenceCropper,
            store: ObjectStore,
            angle: com.point.core.flow.UprightAngle,
        ): Realizer = com.point.core.flow.TakeFragmentRealizer(cropper, store, angle)

        @Provides @IntoSet
        fun hideAreaR(redactor: com.point.core.flow.ImageRedactor, store: ObjectStore): Realizer =
            com.point.core.flow.HideAreaRealizer(redactor, store)

        // Письмо, карта и событие живут в `:core:flow` (#1379): у компьютера те же исполнители
        // со своими органами.
        @Provides @IntoSet
        fun emailR(extractor: com.point.core.flow.EntityExtractor, opener: com.point.core.flow.UrlOpener): Realizer =
            com.point.core.flow.EmailRealizer(extractor, opener)

        @Provides @IntoSet
        fun mapR(extractor: com.point.core.flow.EntityExtractor, opener: com.point.core.flow.UrlOpener): Realizer =
            com.point.core.flow.MapRealizer(extractor, opener)

        @Provides @IntoSet
        fun eventR(calendar: com.point.core.flow.CalendarInserter): Realizer =
            com.point.core.flow.EventRealizer(calendar)

        @Provides @IntoSet
        fun cleanMetadataR(store: ObjectStore): Realizer = com.point.executors.CleanMetadataRealizer(store)

        @Provides @ElementsIntoSet
        fun appRealizers(chosen: ChosenApps, launcher: AppLauncher): Set<Realizer> =
            chosen.all().map { AppOpenRealizer(it, launcher) }.toSet()

        /** Свои способности — часть общего набора- отдельный набор нужен только для сверки с чужими. */
        @Provides @ElementsIntoSet
        fun ownCaps(@OwnCapabilities own: Set<@JvmSuppressWildcards Capability>): Set<Capability> = own

        @Provides @ElementsIntoSet
        fun pcRemoteCapabilities(
            @OwnCapabilities own: Set<@JvmSuppressWildcards Capability>,
            caps: com.point.core.flow.PcCapsStore,
            links: com.point.core.flow.PcLinks,
        ): Set<Capability> = remotePcCapabilities(own, caps.all(), links) {
            com.point.core.flow.capsFresh(caps.savedAt(), System.currentTimeMillis())
        }

        @Provides @ElementsIntoSet
        fun pcRemoteRealizers(
            @OwnCapabilities own: Set<@JvmSuppressWildcards Capability>,
            caps: com.point.core.flow.PcCapsStore,
            links: com.point.core.flow.PcLinks,
            transport: com.point.core.flow.PcTransport,
            store: ObjectStore,
            classifier: ObjectClassifier,
        ): Set<Realizer> = remotePcRealizers(own, caps.all(), links, transport, store, classifier)
    }
}
