package com.point.core.flow

import com.point.core.model.PointObject
import com.point.core.model.ScratchRef

import com.point.core.model.tr
interface Sharer {
    suspend fun share(obj: PointObject)

    suspend fun shareAll(objs: List<PointObject>)
}

interface Viewer {
    suspend fun view(obj: PointObject)
}

data class AppTarget(
    val label: String,
    val packageName: String,
    val activity: String,
    val via: String? = null,
)

interface AppLauncher {

    suspend fun handlers(obj: PointObject): List<AppTarget>

    suspend fun handlersForMime(mime: String): List<AppTarget>

    suspend fun launch(target: AppTarget, obj: PointObject)

    /**
     * Кто на этом телефоне умеет работать с номером (#466).
     *
     * Владелец: «мне часто надо взять номер и пробить, кто это… звоню я как правило по
     * WhatsApp». Список даёт система, а не мы: ни одного имени стороннего сервиса в коде
     * Point нет и быть не должно — сегодня это один сервис, завтра другой.
     */
    suspend fun handlersForPhone(phone: String): List<AppTarget> = emptyList()

    /** Открыть найденное приложение с этим номером. */
    suspend fun launchWithPhone(target: AppTarget, phone: String) = Unit
}

interface Exporter {

    suspend fun export(obj: PointObject): String
}

interface UrlOpener {
    suspend fun open(url: String)
}

interface Clipboard {
    suspend fun copy(text: String, label: String)
}

interface CalendarInserter {

    /**
     * Событие ставится на найденный день, а не на сегодня (#1035).
     *
     * Дата уже лежит в знании объекта — Point находил её, показывал человеку и ею же
     * открывал дверь события. В сам календарь она не доезжала: событие ложилось на текущий
     * день, а найденный оставался словами внутри названия. `null` — дня в знании нет.
     */
    suspend fun insertEvent(title: String, day: java.time.LocalDate? = null)
}

interface ContactInserter {
    suspend fun insertContact(contact: NewContact)
}

/**
 * Всё знание, которое Point уже прочитал о человеке, едет в карточку контакта
 * (#673/#679): имя с визитки терялось, и человек дописывал руками то, что Point знал.
 */
data class NewContact(
    val name: String? = null,
    val phone: String? = null,
    val email: String? = null,
    val address: String? = null,
    val company: String? = null,
)

interface PdfTextExtractor {

    /**
     * Текст документа — не больше, чем спросили (#1241).
     *
     * [atMost] — сколько знаков нужно спросившему; `null` — нужен весь документ. Длинный PDF
     * разбирался целиком при каждом входе в объект, после каждого действия с находками и на
     * каждую реплику разговора — секунды мёртвого времени ради шестнадцати тысяч знаков,
     * которые всё равно уйдут в вопрос. Норма проекта: не запускать дорогую полную цепочку
     * для каждого объекта.
     *
     * Предел мягкий: читается по странице, пока знаков не хватит, и последняя страница
     * приходит целиком. Резать слово посреди было бы враньём о том, что на странице.
     */
    suspend fun extractText(obj: PointObject, atMost: Int? = null): String

    suspend fun extractPages(obj: PointObject): PdfLayerPages = PdfLayerPages(listOf(extractText(obj)))
}

interface SpreadsheetWriter {

    suspend fun write(
        rows: List<List<String>>,
        candidates: Map<Pair<Int, Int>, List<String>> = emptyMap(),
    ): ScratchRef

    suspend fun write(plan: SheetPlan): ScratchRef = write(plan.rows, plan.candidates)
}

interface SpreadsheetReader {

    /** Одна таблица документа — первый лист книги (#995): в неё не подмешиваются другие листы. */
    suspend fun readRows(obj: PointObject): List<List<String>>

    /**
     * Все листы книги порознь, в порядке вкладок и с именами (#1417).
     *
     * Период ищется на каждом листе, а не только на первом: у книг владельца первый лист часто
     * шапка или шаблон, и «периода нет» по нему было ответом за листы, которых не открывали.
     * Читатель, знающий один лист, отдаёт его безымянным.
     */
    suspend fun readSheets(obj: PointObject): List<NamedSheet> = listOf(NamedSheet("", readRows(obj)))
}

/** Лист книги: имя вкладки и его строки. */
data class NamedSheet(val name: String, val rows: List<List<String>>)

enum class DocStyle { TITLE, HEADING, BULLET, NORMAL }

data class DocBlock(
    val text: String,
    val style: DocStyle,

    val uncertain: Boolean = false,

    val evidence: CropEvidence? = null,
)

fun uncertainInExport(text: String, mode: ReadingMode): Boolean =
    text.contains('⚠') || text.contains(STRIKE_FENCE) ||
        (mode == ReadingMode.HANDWRITTEN && text.any(Char::isDigit))

const val STRIKE_FENCE = "~~"

fun List<DocBlock>.withReadingNote(mode: ReadingMode): List<DocBlock> {
    if (mode != ReadingMode.HANDWRITTEN || isEmpty()) return this
    val note = if (any { it.uncertain }) "$HANDWRITTEN_NOTE $HANDWRITTEN_MARKS" else HANDWRITTEN_NOTE
    return listOf(DocBlock(note, DocStyle.NORMAL)) + this
}

val HANDWRITTEN_NOTE: String get() =
    tr("Это рукопись: текст ниже прочитан по снимку, а не взят из файла, — ошибка чтения возможна " +
        "в любом слове. Сверьте с оригиналом.")

val HANDWRITTEN_MARKS: String get() = tr("Жёлтым отмечено то, что стоит проверить в первую очередь.")

interface DocxWriter {

    suspend fun write(paragraphs: List<String>): ScratchRef

    suspend fun writeStyled(blocks: List<DocBlock>): ScratchRef = write(blocks.map { it.text })

    suspend fun writeReplica(blocks: List<ReplicaBlock>, original: OriginalPage?): ScratchRef =
        write(blocks.flatMap { it.lines }.map { it.text })

    suspend fun writeSpatial(page:SpatialDocument,original:OriginalPage?,review:List<PrintReview>):ScratchRef =
        writeReplica(page.cells.filter{it.text.isNotBlank()}.sortedBy{it.box.top}.map{
            ReplicaBlock(listOf(ReplicaLine(it.text,fontHalfPoints=it.fontPt*2,uncertain=it.uncertain)))
        },original)
}

interface QrEncoder {

    suspend fun encode(text: String): ScratchRef
}

/**
 * Отделение объекта от фона: одним движком живут три действия — «Убрать фон», «Размыть фон»
 * и «Заменить фон».
 *
 * Шов общий, поэтому и слова о сбое общие (#992): наружу выходят либо слова Point — например
 * [ENGINE_PREPARING], пока движок ещё качается, — либо ничего вовсе, и тогда отказ называет
 * само действие, которое нажал человек. Технический текст движка остаётся в журнале: он
 * по-английски, он про байты и смещения и про действие человека не говорит ничего.
 */
interface BackgroundRemover {
    suspend fun cutout(imagePath: String): ScratchRef
}

/** Что за код прочитан: от этого зависят слова на экране, и только они. */
enum class CodeKind {

    QR,

    /** Товарный или книжный код под полосками: EAN, UPC, ISBN. */
    PRODUCT,
}

data class ScannedCode(val text: String, val kind: CodeKind)

interface QrReader {

    /**
     * `null` означает ровно одно: изображение открыли и посмотрели, QR в нём нет.
     *
     * Нечитаемый файл или неоткрывшийся bitmap — исключение: «не смогли посмотреть»
     * не равно «кода нет» (ADR-0001 §9).
     */
    suspend fun decode(imagePath: String): String?

    /**
     * Тот же взгляд, но с ответом «что это за код» (#445).
     *
     * Штрихкод на упаковке — не QR, и называть его QR значит соврать человеку о том, что
     * Point увидел. Вид кода нужен именно для этого, а не для рассказа о товаре: про сам
     * товар Point не утверждает ничего.
     */
    suspend fun scan(imagePath: String): ScannedCode? =
        decode(imagePath)?.let { ScannedCode(it, CodeKind.QR) }
}

interface ImageCompositor {

    suspend fun composite(subjectPath: String, backgroundPath: String): ScratchRef

    suspend fun blur(imagePath: String): ScratchRef
}

interface PdfRasterizer {
    /** Render only if the source actually has exactly one page. Never silently drop later pages. */
    suspend fun rasterizeSinglePage(obj:PointObject):ScratchRef? = null


    /**
     * Страницы документа картинками — и сколько страниц в нём на самом деле.
     *
     * Растеризатор вправе нарисовать не все страницы: телефон бережёт память и время и рисует
     * первые сто. Но сколько их в документе, обязан сказать он же — больше этого никто не знает.
     * Пока ответом была одна папка, срезанный хвост был неотличим от конца документа: скан на
     * 150 страниц читался как «Прочитано страниц: 100 из 100», вопрос чтения закрывался «найдено»,
     * а текст пятидесяти страниц пропадал молча. Тот же класс, что #1255: непрочитанное выдано
     * за прочитанное.
     */
    suspend fun rasterize(obj: PointObject): RasterizedPages

    /**
     * Страницы документа, кроме [except] — номера по документу, с единицы (карточка «Не отвечать
     * «Ничего не нашлось» по скану, прочитанному не целиком»).
     *
     * Нужно чтению, которое продолжает прежнее: телефон рисовал только первые сто страниц, и
     * хвост длинного скана не читался никогда — каждое новое чтение начиналось бы с первой
     * страницы и в ту же сотню упиралось. Растеризатор вправе нарисовать меньше просимого
     * (телефон — не больше ста за раз) и вправе больше: читатель берёт из нарисованного только
     * то, что ещё не прочитано. Поэтому по умолчанию рисуется весь документ — растеризатору,
     * который не умеет рисовать часть, честнее нарисовать лишнее, чем выдать начало за просимое.
     *
     * Просьба — «всё, кроме прочитанного», а не отрезок «от первой непрочитанной до последней»:
     * страница, на которой читатель срывается каждый раз, держала бы начало отрезка на месте, и
     * сотня телефона рисовалась бы с неё снова и снова — хвост за сотней не читался бы никогда,
     * хотя слова чтения обещали, что его дочитает «Дочитать документ».
     */
    suspend fun rasterize(obj: PointObject, except: Set<Int>): RasterizedPages = rasterize(obj)

    suspend fun rasterizeFirstPage(obj: PointObject): ScratchRef?
}

/**
 * Нарисованные страницы и счёт страниц документа.
 *
 * @param dir папка с картинками страниц; имена по номеру, чтобы порядок файлов был порядком чтения
 * @param total сколько страниц в самом документе — не сколько нарисовано в [dir]
 * @param numbers номера по документу нарисованных страниц — в порядке файлов в [dir]; пусто —
 * нарисован документ с первой страницы подряд. Нарисованное не обязано начинаться с первой
 * страницы и идти подряд: продолжение чтения рисует сорвавшуюся третью и хвост со 101-й, и
 * считать их первой, второй, третьей значило бы положить их текст под чужими номерами.
 */
data class RasterizedPages(val dir: ScratchRef, val total: Int, val numbers: List<Int> = emptyList())

interface OfficeTextExtractor {
    suspend fun extractText(obj: PointObject): String

    /**
     * Части, из которых документ состоит: слайды презентации по порядку (#1105).
     *
     * Каждая часть приходит со своим номером — номер слайда принадлежит самому слайду, а не
     * его месту в списке; слайдов, которых в файле нет, нет и здесь. Тот же орган, что и
     * чтение текста, — читатель офисного файла один. Ответ обязателен, а не подразумевается
     * пустотой: молчаливое «слайдов нет» у читателя, который просто не умеет их доставать,
     * человек прочитал бы как «в презентации ничего нет».
     */
    suspend fun slides(obj: PointObject): List<Pair<Int, String>>
}

interface ArchiveExtractor {

    suspend fun extract(obj: PointObject): ScratchRef
}
