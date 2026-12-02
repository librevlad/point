package com.point.core.flow

import com.point.core.model.ActionResult
import com.point.core.model.ActionYield
import com.point.core.model.CapabilityId
import com.point.core.model.ObjectKind
import com.point.core.model.ObjectState
import com.point.core.model.PointObject
import com.point.core.model.ResultObject
import com.point.core.model.tr
import com.point.core.model.trPlural
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

class ExcelCapability(
    private val keys: AiReadiness,
) : Capability {
    override val id = ID
    override val icon = "excel"
    override val meta = CapabilityMeta(cost = Cost.PAID, latency = Latency.SLOW, network = true, auth = true)
    override fun label(state: ObjectState) = labelNeedingKey(tr("В Excel"), keys.keySet())
    // Набор страниц — тоже источник таблицы (#1207): несколько фото одной накладной сшиваются
    // в один файл по порядку страниц. Страница набора — то же, что читается и поодиночке.
    override fun accepts(state: ObjectState) =
        state.kind in PAGE_KINDS || state.kind == ObjectKind.COLLECTION
    override fun produces(state: ObjectState) = ObjectState(ObjectKind.OFFICE)

    override fun yields(state: ObjectState) = ActionYield.New(ObjectKind.OFFICE, tr("таблицу"))

    companion object { val ID = CapabilityId("excel") }
}

class ExcelRealizer(
    private val providers: List<@JvmSuppressWildcards LlmClient>,
    private val writer: SpreadsheetWriter,
    private val cropper: EvidenceCropper,
    private val store: ObjectStore,
    private val known: CurrentKnowledge,
    private val recropTimeoutMs: Long,

    /** Сколько времени заход читает страницы набора и когда он их читает (#1243). */
    private val pagesBudgetMs: Long = TABLE_READ_BUDGET_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val rasterReader: DocumentRasterReader? = null,
    private val atomReader: AtomRecognizer? = null,
    private val montageEncoder: RegionMontageEncoder? = null,
    private val pdfRasterizer: PdfRasterizer? = null,
    private val cloudPrivacy: CloudPrivacySettings? = null,
) : Realizer {

    constructor(
        providers: List<@JvmSuppressWildcards LlmClient>,
        writer: SpreadsheetWriter,
        cropper: EvidenceCropper,
        store: ObjectStore,
        known: CurrentKnowledge,
        rasterReader: DocumentRasterReader? = null,
        atomReader: AtomRecognizer? = null,
        montageEncoder: RegionMontageEncoder? = null,
        pdfRasterizer: PdfRasterizer? = null,
        cloudPrivacy: CloudPrivacySettings? = null,
    ) : this(providers, writer, cropper, store, known, RECROP_TIMEOUT_MS, rasterReader = rasterReader,
        atomReader = atomReader, montageEncoder = montageEncoder, pdfRasterizer = pdfRasterizer, cloudPrivacy=cloudPrivacy)

    override val capabilityId = ExcelCapability.ID

    override suspend fun perform(input: PointObject, amendment: String?): ActionResult =
        withContext(Dispatchers.IO) {
            runCatching {
                if(cloudPrivacy?.level()==PrivacyLevel.DEVICE_ONLY)
                    return@runCatching ActionResult.Failure(chainClosedBy(PrivacyLevel.DEVICE_ONLY),recoverable=true)
                if (input.state.kind == ObjectKind.COLLECTION) pagesToSheet(input)
                else if (input.state.kind == ObjectKind.PDF && pdfRasterizer != null) {
                    val image = pdfRasterizer.rasterizeSinglePage(input)
                    if (image == null) pageToSheet(input) else try {
                        val mime=if(File(image.value).extension.equals("png",true))"image/png" else "image/jpeg"
                        pageToSheet(PointObject(input.id, mime, image, ObjectState(ObjectKind.IMAGE)))
                    } finally { File(image.value).delete() }
                } else pageToSheet(input)
            }.getOrElse {
                if (it is CancellationException) throw it
                ActionResult.Failure(it.message ?: tr("Ошибка разбора в Excel"), recoverable = true)
            }
        }

    private suspend fun pageToSheet(input: PointObject): ActionResult {
        if(input.state.kind==ObjectKind.IMAGE) {
            visionFirstSheet(input)?.let { return it }
        }
        val read = when (val page = readPage(input)) {
            is PageRead.Refused -> return ActionResult.Failure(page.reason, recoverable = true)
            is PageRead.Table -> page
        }
        val document = read.document
        val plan = read.plan
        val mode = read.mode

        reportStage(tr("Собираю файл"))
        val original = if (input.state.kind == ObjectKind.IMAGE) originalPage(input.uri.value) else null
        val spatial = if (input.state.kind == ObjectKind.IMAGE) {
            read.layer?.takeIf { it.atoms.isNotEmpty() }?.let { layer ->
                val raster = rasterReader?.read(input.uri.value)
                val width = raster?.rawWidth ?: original?.width
                val height = raster?.rawHeight ?: original?.height
                if (raster != null) reconstructedSpatialDocument(layer, raster)
                else if (width != null && height != null) spatialDocument(layer, width, height)
                else null
            }
        } else null
        val ref = writer.write(plan.copy(original = original, spatial = spatial,
            printReview = read.printReview, printChecked = read.printChecked))
        val flagged = plan.rows.sumOf { row -> row.count { styleCell(it).flagged } }
        val grid = document.grid?.takeIf { it.rows.isNotEmpty() }
        return ActionResult.Success(
            ResultObject(
                ObjectKind.OFFICE,
                XLSX_MIME,
                ref,
                buildMap {
                    put("op", "excel")
                    put("name", tr("таблица.xlsx"))
                    if (input.state.kind == ObjectKind.IMAGE) {
                        put("document.reconstruction", "draft")
                        put("document.original", if (original != null) "attached" else "unavailable")
                        put("document.geometry", if (spatial != null) "spatial-sheet" else "unavailable")
                        if(read.printChecked) {
                            put("document.print.checked", "true")
                            put("document.print.admitted", read.layer?.atoms?.size?.toString() ?: "0")
                            put("document.print.review", read.printReview.size.toString())
                        }
                    }

                    grid?.let {
                        put(META_TABLE_GRID, "${it.rows.size}×${it.rows.maxOf { r -> r.size }}")
                        put(
                            META_TABLE_HEADER,
                            headerLabel(minOf(document.gridHeaderRows, it.rows.size)),
                        )
                    }
                    document.scope?.let { put(META_TABLE_SCOPE, scopeLabel(it)) }

                    document.unreadWords.takeIf { it > 0 }
                        ?.let { put(META_TABLE_UNREAD, it.toString()) }

                    document.chromeWords.takeIf { it > 0 }
                        ?.let { put(META_TABLE_CHROME, it.toString()) }

                    if (coveredClaim(document, plan, mode) == true) put(META_TABLE_COVERED, "да")
                    put(META_TABLE_FLAGGED, flagged.toString())

                    if (mode != ReadingMode.UNKNOWN) put(META_READING_MODE, mode.name)
                    put("models", read.models.toString())

                    put("confirmedBy", read.sources.toString())
                },
            ),
        )
    }

    private suspend fun visionFirstSheet(input:PointObject):ActionResult? {
        val raster=rasterReader?.read(input.uri.value) ?: return null
        val reader=VisionPageReader(providers,cropper,store,cloudPrivacy)
        val raw=known.layerOf(input)?.takeIf { it.transform?.rotationDegrees in listOf(null,0) }
        reportStage(tr("Читаю документ по областям"))
        val result=reader.read(input,raster.rawWidth,raster.rawHeight,raw)
            ?: return if(cloudPrivacy?.level()==PrivacyLevel.NO_TRAINING)
                ActionResult.Failure(chainClosedBy(PrivacyLevel.NO_TRAINING),recoverable=true) else null
        if(result.layer.atoms.isEmpty())return ActionResult.Failure(
            tr("Модель не смогла прочитать документ по областям"),recoverable=true)
        val spatial=reconstructedSpatialDocument(result.layer,raster)
            ?:return ActionResult.Failure(tr("Не удалось восстановить расположение текста"),recoverable=true)
        reportStage(tr("Собираю файл"))
        val original=originalPage(input.uri.value)
        val rows=result.layer.lines().map { line->line.map{it.text} }
        val ref=writer.write(SheetPlan(rows,emptySet(),original=original,spatial=spatial,
            printReview=result.review,printChecked=true,visionRead=true))
        return ActionResult.Success(ResultObject(ObjectKind.OFFICE,XLSX_MIME,ref,buildMap {
            put("op","excel")
            put("name",tr("таблица.xlsx"))
            put("document.reconstruction","draft")
            put("document.reading","vision-regions")
            put("document.geometry","spatial-sheet")
            put("document.original",if(original!=null)"attached" else "unavailable")
            put("document.vision.regions","${result.read}/${result.total}")
            put("document.vision.corroborated",result.corroborated.toString())
            put("document.vision.lines",result.layer.atoms.size.toString())
            put("document.vision.review",result.review.size.toString())
            put("document.vision.calls",result.calls.toString())
        }))
    }

    /**
     * Набор снимков — одна таблица по порядку страниц (#1207).
     *
     * Несколько фото одной накладной — это одна накладная: каждая страница читается тем же
     * путём, что и одиночный снимок (несколько моделей, сверка расхождений), а строки
     * складываются в порядке набора — в том, какой задал человек на экране набора, иначе по
     * имени файла. Файл один. Страница, которую прочитать не вышло, не выбрасывается молча:
     * на её месте в таблице стоит помеченная строка. Не прочиталась ни одна — отказ, а не
     * пустой файл. Страницы набора — снимки, PDF и тексты: то же, что «В Excel» читает и
     * поодиночке.
     *
     * Заход кончается сам — по числу страниц или по своему времени (#1243), — а не тем, что
     * его отменяет потолок действия: отменённое действие не отдаёт ничего, и набор пропадал
     * целиком вместе с уже оплаченной квотой. Сколько минут уйдёт на страницу, решают чужие
     * бесплатные провайдеры, поэтому предела страниц мало: время считается тоже — и считается
     * пределом, а не прикидкой. Страница, зависшая у чужого провайдера, обрывается вместе со
     * временем захода, а прочитанные до неё доходят до человека файлом.
     */
    private suspend fun pagesToSheet(input: PointObject): ActionResult {
        val pages = inCollectionOrder(
            store.children(input).shown.filter { it.state.kind in PAGE_KINDS },
            collectionOrder(input.metadata),
        ) { it.metadata["name"].orEmpty() }
        if (pages.isEmpty()) {
            return ActionResult.Failure(
                tr("В наборе нет страниц для таблицы — ни снимка, ни PDF, ни текста"),
                recoverable = true,
            )
        }

        // Сколько страниц будет прочитано — говорится до первого облачного вызова (#1243):
        // за чтение платит ожиданием и квотой человек, и узнавать цену он вправе заранее.
        val read = pages.take(MAX_TABLE_PAGES)
        reportStage(pagesAheadStage(read.size, pages.size))

        // Своё время захода — предел, а не прикидка (#1243): чтение кончается по нему в любом
        // случае, и уже прочитанные страницы остаются на руках. Иначе одна страница, зависшая
        // у чужого провайдера, уносила с собой весь заход: потолок действия отменяет работу
        // целиком, файла из-под себя не отдаёт, и человек оставался и без таблицы, и без
        // бесплатной квоты, потраченной на прочитанное.
        //
        // Оценка по уже прочитанным — не второй предел, а бережливость: страницу, которая по
        // ним не успевает, незачем и начинать — её облачные чтения потратят квоту на результат,
        // который всё равно не доедет. Первая читается всегда: без неё отдавать нечего.
        val reads = mutableListOf<PageRead>()
        withTimeoutOrNull(pagesBudgetMs) {
            val startedMs = clock()
            for ((i, page) in read.withIndex()) {
                val spentMs = clock() - startedMs
                if (i > 0 && spentMs + spentMs / i > pagesBudgetMs) break
                reads += onPage(i + 1, pages.size) { readPage(page) }
            }
        }

        // Не успела даже первая страница — честный отказ, а не пустой файл: тем же правилом,
        // что и у набора, где не прочиталась ни одна.
        if (reads.isEmpty()) {
            return ActionResult.Failure(
                tr("Первая страница не прочиталась за {0} минут — попробуйте её отдельно", pagesBudgetMs / 60_000),
                recoverable = true,
            )
        }
        val refused = reads.filterIsInstance<PageRead.Refused>()
        if (refused.size == reads.size) {
            val reason = refused.first().reason
            return ActionResult.Failure(
                if (reads.size == 1) reason else tr("Ни одна из {0} страниц не прочиталась — {1}", reads.size, reason),
                recoverable = true,
            )
        }

        reportStage(tr("Собираю файл"))
        val beyond = pages.size - reads.size
        val plan = stitchSheets(
            reads.mapIndexed { i, page ->
                when (page) {
                    is PageRead.Table -> page.plan
                    is PageRead.Refused -> pageGap(i + 1, pages.size)
                }
            } + listOfNotNull(
                pagesNotRead(reads.size + 1, pages.size, ranOutOfTime = reads.size < read.size).takeIf { beyond > 0 },
            ),
        )
        val unread = refused.size + beyond
        val ref = writer.write(plan)
        val flagged = plan.rows.sumOf { row -> row.count { styleCell(it).flagged } }
        return ActionResult.Success(
            ResultObject(
                ObjectKind.OFFICE,
                XLSX_MIME,
                ref,
                buildMap {
                    put("op", "excel")
                    put("name", tr("таблица.xlsx"))
                    put(META_TABLE_PAGES, pages.size.toString())
                    if (unread > 0) put(META_TABLE_PAGES_UNREAD, unread.toString())
                    put(META_TABLE_FLAGGED, flagged.toString())
                },
            ),
        )
    }

    /**
     * Место непрочитанной страницы в общей таблице — помеченная строка. Причина отказа в файл
     * человека не кладётся: это слова модели или транспорта, а не документа. Причина уходит
     * на экран только когда не прочиталась ни одна страница — тем же отказом, что и у
     * одиночного снимка.
     */
    private fun pageGap(n: Int, total: Int) = SheetPlan(
        rows = listOf(listOf(tr("⚠ Страница {0} из {1} не прочиталась — проверьте её отдельно", n, total))),
        headerRows = emptySet(),
    )

    /**
     * Хвост, до которого заход не дошёл (#1243): эти страницы не читали, и файл говорит об
     * этом сам — вместе с тем, почему.
     *
     * Раньше набор, не уложившийся в потолок действия, пропадал целиком — вместе с уже
     * оплаченными облачными чтениями. Теперь прочитанное доходит до человека файлом, а
     * непрочитанное названо одной строкой: у набора в пятьсот снимков четыре сотни
     * одинаковых предупреждений — не забота, а мусор в его таблице. Остаток он запустит
     * отдельным набором — и по этой строке видит, что делать: ждать меньше страниц или
     * повторить те же, когда провайдеры отвечают быстрее.
     */
    private fun pagesNotRead(from: Int, total: Int, ranOutOfTime: Boolean): SheetPlan {
        val why = if (ranOutOfTime) {
            tr("за один заход чтение идёт не дольше {0} минут", pagesBudgetMs / 60_000)
        } else {
            tr("за один заход читается не больше {0}", MAX_TABLE_PAGES)
        }
        return SheetPlan(
            rows = listOf(
                listOf(
                    if (from == total) {
                        tr("⚠ Страница {0} не читалась — {1}", total, why)
                    } else {
                        tr("⚠ Страницы {0}–{1} не читались — {2}", from, total, why)
                    },
                ),
            ),
            headerRows = emptySet(),
        )
    }

    /** Стадии чтения страницы называют её номер: «Страница 2 из 3 · Читаю таблицу». */
    private suspend fun <T> onPage(n: Int, total: Int, read: suspend () -> T): T {
        val outer = coroutineContext[ActionProgress]
        val page = tr("Страница {0} из {1}", n, total)
        outer?.report(page)
        return withContext(ActionProgress { stage -> outer?.report("$page · $stage") }) { read() }
    }

    private sealed interface PageRead {
        class Table(
            val plan: SheetPlan,
            val document: DocumentLayout,
            val mode: ReadingMode,
            val models: Int,
            val sources: Int,
            val layer: AtomLayer?,
            val printReview: List<PrintReview> = emptyList(),
            val printChecked: Boolean = false,
        ) : PageRead

        class Refused(val reason: String) : PageRead
    }

    /** Одна страница — до листа: чтение несколькими моделями, сверка, пригодность. */
    private suspend fun readPage(input: PointObject): PageRead {

        val extra = if (input.state.kind == ObjectKind.TEXT) {
            "\n\nТекст:\n" + File(input.uri.value).readText().take(MAX_TEXT)
        } else {
            ""
        }

        reportStage(if (input.state.kind == ObjectKind.IMAGE) tr("Читаю страницу") else tr("Готовлю текст"))
        val rawLayer = atomLayer(input)
        // The semantic table pipeline stays available, but its raw text must not silently
        // re-enter the clean physical draft. Only the print admission layer feeds that view.
        val printed = rawLayer?.let { readPrinted(input,it) }
        val layer = rawLayer?.let { if(printed==null) refineRegions(input,it) else it }
        val index = layer?.promptIndex()
        val prompt = if (index != null) PROMPT + ADDRESSED + index + extra else PROMPT + extra

        val ordered = providers
            .filter { it.configured && it.canHandle(input) }
            .filter { client ->
                val level=cloudPrivacy?.level() ?: PrivacyLevel.DEFAULT
                level!=PrivacyLevel.DEVICE_ONLY && (client is FallbackLlmClient || client is UserKeyLlmClient ||
                    allowedAt(level,promiseOfService(client.serviceId)))
            }
            .sortedByDescending { it.strongVision }

        val layouts = mutableListOf<DocumentLayout>()
        val acceptedAnswers = mutableListOf<LayoutAnswer>()
        val tables = mutableListOf<List<List<String>>>()

        val cellCandidates = mutableListOf<Map<Pair<Int, Int>, List<String>>>()
        val errors = mutableListOf<String>()
        var next = 0
        while (layouts.size < CONSENSUS_N && next < ordered.size) {

            val reads = readTogether(ordered, next, CONSENSUS_N - layouts.size, input, prompt, next == 0)
            next = reads.next

            for (read in reads.answers) {
                val raw = read.getOrNull()
                if (raw == null) {
                    val e = read.exceptionOrNull()!!
                    errors += e.message ?: e.javaClass.simpleName
                    continue
                }
                try {

                    val answer = parseLayout(raw)
                    if (answer == null) {

                        // Ответ пришёл, а таблицы в нём нет: это не сорвавшаяся попытка, и
                        // молчать об этом нельзя (#1320) — иначе человек прочтёт общее «не
                        // удалось» там, где случилось понятное и называемое.
                        errors += NOT_A_TABLE
                        continue
                    }
                    val addressable = layer != null && index != null
                    val layout =
                        if (addressable) layer.resolveLayout(answer) else literalLayout(answer)
                    val gridRows = layout.grid?.rows.orEmpty()

                    val cells = gridRows.flatten()
                    if (addressable && cells.all { it.isBlank() || it == "⚠" } && "⚠" in cells) {
                        errors += tr("Не вышло показать, где эти слова на странице")
                        continue
                    }
                    layouts += layout
                    acceptedAnswers += answer
                    if (gridRows.isNotEmpty()) {
                        tables += gridRows
                        cellCandidates += layout.grid?.candidates.orEmpty()
                    }
                } catch (e: Exception) {
                    errors += e.message ?: e.javaClass.simpleName
                }
            }
        }
        if (layouts.isEmpty()) return PageRead.Refused(refusalOf(errors, ordered.isEmpty()))

        reportStage(if (tables.size > 1) tr("Свожу расхождения чтений") else tr("Собираю таблицу"))
        val consensus = reconcile(tables)

        val candidates = (
            consensus.candidates.asSequence().map { it.key to it.value } +
                cellCandidates.asSequence().flatMap { perModel ->
                    perModel.asSequence().mapNotNull { (key, cand) ->
                        anchorCandidates(key, cand, consensus.rows)?.let { it to cand }
                    }
                }
            )
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, lists) ->
                lists.flatten().distinct()
                    .groupBy(::normConsensus).values
                    .map { g -> g.firstOrNull { !it.contains('⚠') } ?: g.first() }
            }

        val eyes = ordered.filter { it.strongVision }
        val settled = if (input.state.kind == ObjectKind.IMAGE && layer != null && eyes.isNotEmpty()) {
            recropDisputed(
                Consensus(consensus.rows, candidates, consensus.sources),
                layer,
                recropTimeoutMs,
            ) { question -> reread(input, layer, question, eyes) }
        } else {
            Consensus(consensus.rows, candidates, consensus.sources)
        }

        val suspect = validateTable(settled.rows)
        val rows = settled.rows.mapIndexed { r, row ->
            row.mapIndexed { c, v ->
                val flagged = (r to c) in suspect || (r to c) in settled.candidates
                if (flagged && !v.contains('⚠')) "$v⚠" else v
            }
        }

        val read = layouts.first()

        val structural = if (tables.size == 1) read.grid?.structural.orEmpty() else emptySet()

        val headerRows = survivedHeaderRows(
            read.grid?.rows.orEmpty(),
            rows,
            read.gridHeaderRows,
        )
        val document = read.withGrid(
            GroundedTable(rows, settled.candidates, structural),
            headerRows,
        )

        val gridCells = rows.sumOf { row -> row.count { it.isNotBlank() } }
        val disputed = (settled.candidates.keys + suspect).count { (r, c) ->
            rows.getOrNull(r)?.getOrNull(c)?.isNotBlank() == true
        }
        unfitTable(document, disputed, gridCells)?.let { return PageRead.Refused(it) }

        val mode = readingModeOf(input.metadata).takeIf { it != ReadingMode.UNKNOWN }
            ?: readingModeOf(layer)
        val plan = layoutSheet(document, mode)

        if (plan.rows.isEmpty()) {
            return PageRead.Refused(tr("На странице не нашлось ничего, что можно положить в таблицу"))
        }

        return PageRead.Table(plan, document, mode, layouts.size, consensus.sources,
            if(printed!=null) printed.layer else layer?.let { groundedReplicaLayer(it, acceptedAnswers) },
            printed?.review.orEmpty(), printed!=null)
    }

    private class Reads(val answers: List<Result<String>>, val next: Int)

    private suspend fun readTogether(
        ordered: List<LlmClient>,
        from: Int,
        need: Int,
        input: PointObject,
        prompt: String,
        firstRound: Boolean,
    ): Reads = coroutineScope {
        val slots = minOf(need, ordered.size - from)
        reportStage(readingStage(slots, firstRound))
        val cursor = AtomicInteger(from)
        val collected = ConcurrentHashMap<Int, Result<String>>()

        val heard = Mutex()
        var done = 0
        (0 until slots).map {
            async {
                var retry = false
                while (true) {
                    val i = cursor.getAndIncrement()
                    if (i >= ordered.size) break

                    if (retry) heard.withLock { reportStage(tr("Не вышло — пробую другим путём")) }
                    val read = try {
                        Result.success(File(ordered[i].run(input, prompt).uri.value).readText())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                    collected[i] = read
                    if (read.isFailure) {
                        retry = true
                        continue
                    }
                    heard.withLock {
                        done++
                        if (done < slots) reportStage(tr("Готово {0} из {1} чтений — жду остальные", done, slots))
                    }
                    break
                }
            }
        }.awaitAll()
        Reads(collected.toSortedMap().values.toList(), minOf(cursor.get(), ordered.size))
    }

    private fun readingStage(n: Int, firstRound: Boolean): String = when {
        !firstRound && n > 1 -> tr("Перечитываю другими путями")
        !firstRound -> tr("Перечитываю другим путём")
        n > 1 -> tr("Таблицу читают {0} {1} одновременно", n, modelsWord(n))
        else -> tr("Читаю таблицу")
    }

    private fun modelsWord(n: Int): String = trPlural(n, "модель", "модели", "моделей")

    private suspend fun readPrinted(input:PointObject,raw:AtomLayer):PrintedReading? {
        if(input.state.kind!=ObjectKind.IMAGE)return null
        val reader=atomReader ?: return null
        val encoder=montageEncoder ?: return null
        val raster=(rasterReader as? PrintRasterReader)?.readPrint(input.uri.value)
            ?: rasterReader?.read(input.uri.value)?.let{PrintRaster(it)}
            ?: return null
        // Frame coordinates are raw. Do not compare an independently turned proxy with an
        // uncertain orientation; require review rather than falling back to unverified words.
        if(raw.transform?.rotationDegrees !in listOf(null,0) || raw.atoms.map{it.page}.distinct().size>1)
            return verifyPrintedReadings(raw,emptyList())
        val sources=mutableListOf<AtomLayer>()
        for(removeRules in listOf(true,false)) {
            val ref=store.newScratchFile("png")
            try {
                val proxy=printProxy(raster,removeRules)
                if(!encoder.write(proxy,ref.value))continue
                val second=withTimeoutOrNull(20_000L){
                    reader.read(PointObject("printed-proxy","image/png",ref,ObjectState(ObjectKind.IMAGE)))
                } ?: continue
                if(second.transform?.rotationDegrees !in listOf(null,0))continue
                val sx=proxy.rawWidth.toFloat()/proxy.width
                val sy=proxy.rawHeight.toFloat()/proxy.height
                val page=raw.atoms.firstOrNull()?.page ?: 0
                val mapped=second.atoms.map{a->
                    val b=a.box
                    a.copy(box=Box(b.left*sx,b.top*sy,b.right*sx,b.bottom*sy),page=page)
                }
                if(mapped.isNotEmpty())sources+=AtomLayer(mapped)
            } catch(cancelled:CancellationException) { throw cancelled }
            catch(_:Exception) { /* A failed corroborating pass does not admit raw text. */ }
            finally { File(ref.value).delete() }
        }
        return verifyPrintedReadings(raw,sources)
    }

    private suspend fun refineRegions(input:PointObject,layer:AtomLayer):AtomLayer {
        val encoder=montageEncoder ?: return layer
        val reader=atomReader ?: return layer
        if(input.state.kind!=ObjectKind.IMAGE)return layer
        return try {
            val raster=rasterReader?.read(input.uri.value) ?: return layer
            val montage=regionMontage(layer,raster) ?: return layer
            val ref=store.newScratchFile("png")
            try {
                if(!encoder.write(montage.raster,ref.value))return layer
                val result=withTimeoutOrNull(30_000L) {
                    reader.read(PointObject("region-montage","image/png",ref,ObjectState(ObjectKind.IMAGE)))
                } ?: return layer
                reconcileRegionReading(layer,montage,result)
            } finally { File(ref.value).delete() }
        } catch(cancelled:CancellationException) { throw cancelled }
        catch(_:Exception) { layer }
    }

    private suspend fun atomLayer(input: PointObject): AtomLayer? {
        known.layerOf(input)?.takeIf { it.atoms.isNotEmpty() }?.let { return it }
        if (input.state.kind != ObjectKind.IMAGE) return null
        val reader=atomReader ?: return null
        return try {
            reader.read(input).takeIf { it.atoms.isNotEmpty() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun reread(
        input: PointObject,
        layer: AtomLayer,
        question: RecropQuestion,
        eyes: List<LlmClient>,
    ): String? {
        val cut = cropper.crop(
            CropEvidence(
                imagePath = input.uri.value,
                region = question.region,
                uprightDegrees = layer.transform?.rotationDegrees ?: 0,
                purpose = CropPurpose.READING,
            ),
        ) ?: return null
        val ref = store.newScratchFile(cut.extension)
        File(ref.value).writeBytes(cut.bytes)
        val crop = PointObject(
            id = "recrop-${question.cell.first}-${question.cell.second}",
            mime = if (cut.extension == "jpg") "image/jpeg" else "image/${cut.extension}",
            uri = ref,
            state = ObjectState(ObjectKind.IMAGE),
        )
        val prompt = RECROP_PROMPT +
            question.readings.joinToString(" / ") { "«${it.replace("⚠", "").trim()}»" }
        for (eye in eyes) {
            if (!eye.canHandle(crop)) continue
            try {
                return File(eye.run(crop, prompt).uri.value).readText()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {

            }
        }
        return null
    }

    private companion object {
        const val XLSX_MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        const val MAX_TEXT = 20_000

        const val CONSENSUS_N = 2

        const val STRUCTURE =
            "Верни ТОЛЬКО JSON-объект: {\"scope\":…,\"blocks\":[…]}, без пояснений. " +
                "blocks — части документа сверху вниз, у каждой есть \"role\": " +
                "\"title\" — заголовок документа; " +
                "\"field\" — реквизит (у него ещё \"label\" с названием: \"Клиент\", \"Дата\"); " +
                "\"table\" — сетка; \"totals\" — итоги; \"note\" — примечание или сноска; " +
                "\"sign\" — подписи; " +
                "\"chrome\" — то, что видно, но документом НЕ является: строка состояния телефона, " +
                "панель приложения, полосы прокрутки, соседнее окно, чужая карточка; " +
                "\"unread\" — слова видно, а отнести их не к чему. " +
                "Часть-сетка несёт \"rows\": [[ячейка,…],…] и \"header\" — сколько СТРОК сетки заняты " +
                "заголовками: 0 (заголовков нет вовсе), 1 (одна строка) или 2 (двухуровневая шапка). " +

                "Заголовок колонки, напечатанный в несколько строк («Військове\\nзвання»), — ОДНА " +
                "ячейка: верни его одной строкой, а не двумя ячейками. В строке заголовков ровно " +
                "столько ячеек, сколько в строках данных: не дроби заголовок и не склеивай в одну " +
                "ячейку заголовки соседних колонок. " +
                "Остальные части несут \"text\" со своим текстом. " +
                "\"scope\": \"full\" — документ попал в кадр целиком, \"viewport\" — виден только экран, " +
                "за краем есть ещё, \"cropped\" — часть документа обрезана краем кадра. " +
                "Пример: {\"scope\":\"full\",\"blocks\":[" +
                "{\"role\":\"title\",\"text\":\"Рахунок №7\"}," +
                "{\"role\":\"field\",\"label\":\"Клієнт\",\"text\":\"Термінал\"}," +
                "{\"role\":\"table\",\"header\":1,\"rows\":[[\"Товар\",\"Кіль-ть\"],[\"Гречка\",\"2\"]]}," +
                "{\"role\":\"note\",\"text\":\"Відпуск без довіреності заборонено\"}]}. "

        const val PROMPT =
            "Прочитай документ ЦЕЛИКОМ и верни всё, что на нём видно, — не только табличную сетку, " +
                "но и заголовок, реквизиты, итоги, примечания и подписи. Это может быть фото " +
                "рукописной таблицы, возможно под углом или повёрнутое — читай внимательно в любой " +
                "ориентации. " +
                STRUCTURE +
                "ВАЖНО: в каждой строке сетки ровно столько столбцов, сколько их в источнике — не " +
                "добавляй, не повторяй и не дублируй столбцы. " +

                "ВАЖНО: в ячейке бывает ДВА значения — напечатанное и дописанное от руки рядом с ним " +
                "(не зачёркнутое). Верни ОБА через пробел, в том порядке, в каком они стоят в ячейке: " +
                "\"0,72 0,883\", \"2,04 1,994\", \"1,0 0,882\", \"3,0 2,990\". Дописанное от руки НЕ " +
                "заменяет напечатанное и не отменяет его: вернуть только рукописное, отбросив " +
                "печатное (или наоборот), — ошибка. " +
                "Зачёркнутое/исправленное помечай так: \"~~53~~ 40\" (было 53, стало 40) или \"~~52~~\" " +
                "(просто зачёркнуто). " +
                "Если ячейку видно, но ты НЕ уверен в прочтении — добавь символ ⚠ в конец её текста " +
                "(например \"Гречка⚠\"): её подсветят для проверки. " +
                "Не выдумывай данные: если ячейку не разобрать совсем — оставь её пустой (\"\"), НЕ ставь " +
                "\"?\". " +

                "Ничего не выбрасывай: строку или надпись, которую разобрать не удалось, положи в " +
                "часть \"unread\", а не пропускай. " +
                "Без пояснений, без markdown, без ограждений ```."

        const val RECROP_PROMPT =
            "На снимке — одна строка таблицы, вырезанная из фото документа. " +
                "В этой строке есть ячейка, которую прочитали по-разному; варианты чтения — в конце. " +
                "Найди эту ячейку и прочитай её заново по снимку. " +
                "Верни ТОЛЬКО содержимое ячейки, одной строкой, без пояснений, без markdown. " +
                "Не выбирай вариант вслепую: верни то, что видишь на снимке. " +
                "Если разобрать нельзя — верни ровно ⚠. " +
                "Варианты чтения: "

        const val ADDRESSED =
            "\n\nНиже — слова, уже прочитанные с этой страницы, построчно, каждое с меткой: [метка]слово. " +
                "Список прочитан телефоном и содержит ошибки: перепутанные буквы, лишние скобки, " +
                "подчёркивания и запятые по краям слов. Не повторяй их — читай снимок сам. " +
                "Если слова ячейки есть в списке — верни ячейку НЕ текстом, а объектом " +
                "{\"ids\":[\"w1\",\"w2\"],\"text\":\"как ты читаешь эту ячейку\"}: метки говорят, ГДЕ на " +
                "странице стоит ячейка, \"text\" — ЧТО в ней написано. Оба поля обязательны, и " +
                "\"text\" ставь ВСЕГДА, а не только когда заметил ошибку. " +
                "Так же отвечают и части документа вне сетки: " +
                "{\"role\":\"title\",\"ids\":[\"w3\",\"w4\"],\"text\":\"Заголовок\"}, " +
                "{\"role\":\"field\",\"label\":{\"ids\":[\"w10\"]},\"ids\":[\"w11\"],\"text\":\"значение\"}. " +
                "Строки списка — это полосы страницы, а не строки таблицы: заголовок или ячейка, " +
                "напечатанные в две строки, стоят в списке на разных строках, но остаются ОДНОЙ " +
                "ячейкой — соберите её метки вместе. " +
                "Каждое слово списка должно попасть хоть куда-нибудь — в ячейку, в часть документа, " +
                "в \"chrome\" или в \"unread\". " +
                "Ячейку-текст без меток используй только когда её слов в списке нет совсем. " +
                "Не выдумывай метки: несуществующие будут отброшены. " +
                "Атрибут rule= у метки — подсказка офлайн-правила о форме слова " +
                "(например rule=track-shaped: похоже на номер отправления); подсказка может " +
                "ошибаться и ничего не решает — решаешь ты по контексту страницы.\n\nСлова страницы:\n"
    }
}

/** Глагол этой цепочки для общей сводки отказов (#1237). Своё слово этой дороги — не пакета. */
private val WHAT_FAILED: String get() = tr("дочитать таблицу")

/** Ответ был, таблицы в нём не было (#1320): человеку это говорится, а не подменяется файлом. */
internal val NOT_A_TABLE: String get() = tr("модель ответила текстом, а не таблицей")

internal fun refusalOf(errors: List<String>, noReaders: Boolean): String {
    if (noReaders) return tr("Читать таблицу некем — {0}", KEY_SETTINGS_CALL)
    val substantive = errors.firstOrNull { !refusalNeedsKey(it) }
    val chosen = substantive ?: errors.firstOrNull() ?: return tr("Не удалось распознать таблицу")

    // «Software caused connection abort» уходил исходом на экран (живая находка
    // владельца, 2026-08-09): транспортная ошибка — не слова для человека. Признаки разбирает
    // общая сводка (#1237) — своя ветка здесь рассказывала человеку про ту же оборвавшуюся
    // связь отдельную историю, а до глагола этой дороги очередь не доходила никогда.
    return summariseCloudErrors(listOf(chosen), WHAT_FAILED)
}

internal fun parseTable(raw: String): List<List<String>> {
    val cleaned = stripFence(raw)

    parseJsonTable(cleaned)?.let { return it }

    if (cleaned.startsWith("[") || cleaned.startsWith("{")) return emptyList()

    // Строка без разделителя — не строка сетки, а строка прозы (#1320). Пока разбор резал по
    // табам любую непустую строку, таблицей становился любой текст: извинение модели, отказ,
    // ход мысли вслух — всё уезжало человеку строками в лист Excel. Разделителя нет нигде —
    // значит таблицы в ответе нет вовсе, и честнее сказать это, чем отдать файл с чужим
    // текстом.
    return cleaned.lineSequence()
        .filter { it.isNotBlank() && '\t' in it }
        .map { line -> line.split('\t').map { it.trim() } }
        .toList()
}

internal fun parseLayout(raw: String): LayoutAnswer? {
    val cleaned = stripFence(raw)
    if (cleaned.startsWith("{")) parseLayoutObject(cleaned)?.let { return it }
    parseLayoutArray(cleaned)?.let { return it }
    parseAddressedCells(cleaned)?.let { return tableOnly(it) }
    return parseTable(cleaned).takeIf { it.isNotEmpty() }
        ?.let { rows -> tableOnly(rows.map { row -> row.map { CellAnswer.Literal(it) } }) }
}

private fun parseLayoutArray(s: String): LayoutAnswer? {
    if (!s.startsWith("[")) return null
    return runCatching {
        val arr = JSONArray(s)
        val elems = (0 until arr.length()).map { arr.opt(it) }
        val blocks = elems.filterIsInstance<JSONObject>()
        if (elems.isEmpty() || blocks.size != elems.size) return@runCatching null
        if (blocks.none { it.has("role") || it.has("rows") }) return@runCatching null
        elems.mapNotNull(::blockAnswer).takeIf { it.isNotEmpty() }?.let { LayoutAnswer(it) }
    }.getOrNull()
}

private fun tableOnly(cells: List<List<CellAnswer>>) = LayoutAnswer(
    listOf(BlockAnswer(BlockRole.TABLE, null, BlockContent.Grid(cells, DEFAULT_HEADER_ROWS))),
)

private fun parseLayoutObject(s: String): LayoutAnswer? = runCatching {
    val root = JSONObject(s)
    val scope = docScope(root.optString("scope"))
    val blocks = root.optJSONArray("blocks")
    if (blocks != null) {
        val parsed = (0 until blocks.length()).mapNotNull { blockAnswer(blocks.opt(it)) }
        return@runCatching parsed.takeIf { it.isNotEmpty() }?.let { LayoutAnswer(it, scope) }
    }

    blockAnswer(root)?.let { LayoutAnswer(listOf(it), scope) }
}.getOrNull()

private fun blockAnswer(raw: Any?): BlockAnswer? {
    val obj = raw as? JSONObject ?: return null
    val role = blockRole(obj.optString("role"))
    val label = obj.opt("label")?.takeIf { it != JSONObject.NULL }?.let(::cellAnswer)
    val rows = obj.optJSONArray("rows")
    if (rows != null) {
        val cells = (0 until rows.length()).map { i ->
            when (val row = rows.opt(i)) {
                is JSONArray -> (0 until row.length()).map { j -> cellAnswer(row.opt(j)) }
                else -> listOf(cellAnswer(row))
            }
        }
        return BlockAnswer(role, label, BlockContent.Grid(cells, headerRowsOf(obj.opt("header"))))
    }

    val cell = cellAnswer(obj)
    if (label == null && cell is CellAnswer.Literal && cell.text.isEmpty()) return null
    return BlockAnswer(role, label, BlockContent.Text(cell))
}

private fun headerRowsOf(raw: Any?): Int = when (raw) {
    null, JSONObject.NULL -> DEFAULT_HEADER_ROWS
    is Boolean -> if (raw) 1 else 0
    is Number -> raw.toInt().coerceAtLeast(0)
    else -> raw.toString().trim().toIntOrNull()?.coerceAtLeast(0) ?: DEFAULT_HEADER_ROWS
}

private fun blockRole(raw: String?): BlockRole = when (raw?.trim()?.lowercase()) {
    "title", "heading" -> BlockRole.TITLE
    "field", "fields", "requisite" -> BlockRole.FIELD
    "table", "grid" -> BlockRole.TABLE
    "totals", "total", "summary" -> BlockRole.TOTALS
    "sign", "signature", "signatures" -> BlockRole.SIGN
    "chrome", "ui" -> BlockRole.CHROME
    "unread", "unknown", "unreadable" -> BlockRole.UNREAD
    else -> BlockRole.NOTE
}

private fun docScope(raw: String?): DocScope? = when (raw?.trim()?.lowercase()) {
    "full", "whole" -> DocScope.FULL
    "viewport", "screen" -> DocScope.VIEWPORT
    "cropped", "crop", "partial" -> DocScope.CROPPED
    else -> null
}

private const val DEFAULT_HEADER_ROWS = 1

private fun stripFence(raw: String): String = raw.trim()
    .removePrefix("```json").removePrefix("```tsv").removePrefix("```")
    .removeSuffix("```")
    .trim()

internal fun parseAddressedCells(raw: String): List<List<CellAnswer>>? {
    val cleaned = stripFence(raw)
    if (!cleaned.startsWith("[")) return null
    return runCatching {
        val arr = JSONArray(cleaned)
        val elems = (0 until arr.length()).map { arr.opt(it) }
        when {
            elems.isEmpty() -> emptyList()

            elems.none { it is JSONArray } -> listOf(elems.map(::cellAnswer))

            else -> elems.map { e ->
                if (e is JSONArray) (0 until e.length()).map { j -> cellAnswer(e.opt(j)) }
                else listOf(cellAnswer(e))
            }
        }
    }.getOrNull()?.takeIf { it.isNotEmpty() }
}

/**
 * Слово до старта: сколько страниц набора будет прочитано (#1243).
 *
 * «Пределы, которые человек чувствует» обязаны быть сказаны вслух: за чтение он платит
 * ожиданием и бесплатной квотой сервисов, а узнавал цену задним числом — по пропавшему файлу.
 */
internal fun pagesAheadStage(reading: Int, total: Int): String =
    if (reading < total) {
        tr("Читаю страницы — {0} из {1}, дальше за один заход не выйдет", reading, total)
    } else {
        tr("Читаю страницы — {0}", total)
    }

internal fun anchorCandidates(
    key: Pair<Int, Int>,
    candidates: List<String>,
    grid: List<List<String>>,
): Pair<Int, Int>? {
    val anchor = normConsensus(candidates.first())
    fun matches(r: Int, c: Int) = grid.getOrNull(r)?.getOrNull(c)?.let { normConsensus(it) == anchor } == true

    return grid.indices.filter { matches(it, key.second) }.singleOrNull()?.let { it to key.second }
}

private fun cellAnswer(cell: Any?): CellAnswer = when {
    cell is JSONObject -> {
        val ids = idList(cell.opt("ids"))

        val text = if (cell.isNull("text")) null else cell.optString("text").takeIf { it.isNotEmpty() }

        if (ids.isEmpty()) CellAnswer.Literal(text ?: "") else CellAnswer.Ids(ids, text)
    }

    cell is JSONArray -> CellAnswer.Ids(idList(cell))
    cell == null || cell == JSONObject.NULL -> CellAnswer.Literal("")
    else -> CellAnswer.Literal(cell.toString())
}

private fun idList(ids: Any?): List<String> = when {
    ids is JSONArray -> (0 until ids.length()).mapNotNull { i ->
        ids.opt(i)?.takeIf { it != JSONObject.NULL }?.toString()?.let(::bareId)
    }
    ids == null || ids == JSONObject.NULL -> emptyList()
    else -> listOf(bareId(ids.toString()))
}

private fun bareId(id: String): String = bareIndexId(id)

private fun parseJsonTable(s: String): List<List<String>>? {
    if (!s.startsWith("[")) return null
    return runCatching {
        val arr = JSONArray(s)
        (0 until arr.length()).mapNotNull { i ->
            (arr.opt(i) as? JSONArray)?.let { row ->
                (0 until row.length()).map { j -> row.get(j).toString() }
            }
        }
    }.getOrNull()?.takeIf { it.isNotEmpty() }
}
