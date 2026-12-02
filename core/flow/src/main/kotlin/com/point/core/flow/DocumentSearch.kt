package com.point.core.flow

import com.point.core.model.tr

/**
 * Где в прочитанном тексте документа начинается страница [page] (#1014): [offset] — номер
 * символа в тексте, с которого идёт её текст. Номер страницы — по документу, с единицы.
 */
data class PageStart(val page: Int, val offset: Int)

/** Границы страниц словами знания — тем видом, каким их хранит [META_OCR_TEXT_PAGES]. */
fun pageStartsWire(starts: List<PageStart>): String = starts.joinToString(",") { "${it.page}:${it.offset}" }

/**
 * Границы страниц прочитанного текста — или пусто, если документ о них не рассказал (#1014).
 *
 * Пусто — обычный случай, а не поломка: текстовый слой PDF достаётся одним куском, а текст,
 * прочитанный до того, как границы стали знанием, их не знает. Испорченная пара пропускается,
 * а не роняет поиск: найденное важнее того, на какой оно странице.
 */
fun pageStartsOf(metadata: Map<String, String>): List<PageStart> =
    metadata[META_OCR_TEXT_PAGES].orEmpty()
        .split(',')
        .mapNotNull { pair ->
            val page = pair.substringBefore(':', "").trim().toIntOrNull()
            val offset = pair.substringAfter(':', "").trim().toIntOrNull()
            if (page == null || offset == null || page < 1 || offset < 0) null else PageStart(page, offset)
        }
        .sortedBy { it.offset }

/**
 * Где в тексте документа стоит [query] — смещения начала каждой находки (#1014).
 *
 * Правила сравнения — те же, что у поиска по странице ([foldForSearch]): регистр, пробелы,
 * тире и кавычки не различаются, а запятая между цифрами равна точке. Одно правило на оба
 * поиска нужно затем, чтобы один и тот же документ, прочитанный страницей или целиком, на
 * один и тот же запрос отвечал одинаково.
 *
 * В отличие от страницы, у текста нет строк-рамок: перенос строки — такой же пробел, и фраза,
 * которую чтение разорвало переносом, находится целиком. Находки не перекрываются.
 */
fun findInText(text: CharSequence, query: String): List<Int> {
    val needle = foldForSearch(query)
    if (needle.isEmpty()) return emptyList()
    val hay = StringBuilder(text.length)
    val owner = IntArray(text.length)
    foldForSearch(text) { ch, at ->
        owner[hay.length] = at
        hay.append(ch)
    }
    val folded = hay.toString()
    val found = mutableListOf<Int>()
    var from = 0
    while (from <= folded.length - needle.length) {
        val at = folded.indexOf(needle, from)
        if (at < 0) break
        found += owner[at]
        from = at + needle.length
    }
    return found
}

/** Search within each known page; a phrase cannot span two separate pages. */
fun findInDocumentText(text: CharSequence, query: String, starts: List<PageStart>): List<Int> {
    if (starts.isEmpty()) return findInText(text, query)
    val boundaries = starts.map { it.offset }.filter { it in 0 until text.length }.distinct().sorted()
    if (boundaries.isEmpty()) return findInText(text, query)
    val offsets = (listOf(0) + boundaries).distinct() + text.length
    return offsets.zipWithNext().flatMap { (from, to) ->
        findInText(text.subSequence(from, to), query).map { it + from }
    }
}

/**
 * На каких страницах стоят находки [hits] — номера по возрастанию, без повторов, или `null`,
 * если хотя бы одну находку к странице не привязать (#1014).
 *
 * Находка принадлежит той странице, на которой она начинается. Частичный ответ («на
 * страницах 2 и 5», когда третья находка неизвестно где) звучал бы как полный, поэтому
 * тогда страницы не называются вовсе.
 */
fun pagesOf(hits: List<Int>, starts: List<PageStart>): List<Int>? {
    if (starts.isEmpty()) return null
    val pages = hits.map { hit -> starts.lastOrNull { it.offset <= hit }?.page ?: return null }
    return pages.distinct().sorted()
}

/**
 * Что человек слышит после поиска по документу (#1014): сколько мест и на каких страницах.
 *
 * Страницы неизвестны — те же слова, что у поиска по странице: сказать «где» нечем, а
 * выдумывать нельзя.
 */
fun foundInDocumentLabel(hits: Int, pages: List<Int>?): String = when {
    hits == 0 || pages.isNullOrEmpty() -> foundOnPageLabel(hits)
    pages.size == 1 -> tr("Нашлось {0} {1} — на странице {2}", hits, placesWord(hits), pages.single())
    else -> tr("Нашлось {0} {1} — на страницах {2}", hits, placesWord(hits), pageList(pages))
}

/**
 * Лежащий здесь текст длиной [length] — лишь начало прочитанного: дальше он сюда не доехал
 * (#1014).
 *
 * Узнаётся двумя уликами. Первая — пометка, с которой обрезок уехал в дорогу
 * ([META_OCR_TEXT_CUT]); она говорит только о тексте той длины, что доехала. Вторая — граница
 * страницы за концом текста: страница, которая начинается там, где текста уже нет, в нём не
 * лежит. Вторая не зависит от того, как текст ехал, и потому ловит обрезок, даже если пометки
 * при нём нет.
 */
fun textCutShort(metadata: Map<String, String>, length: Int): Boolean =
    metadata[META_OCR_TEXT_CUT]?.trim()?.toIntOrNull() == length ||
        pageStartsOf(metadata).any { it.offset >= length }

/**
 * Страница, на которой обрывается текст длиной [length], — по границам страниц; `null`, если
 * они неизвестны (#1014).
 */
fun pageCutAt(starts: List<PageStart>, length: Int): Int? = starts.lastOrNull { it.offset < length }?.page

/**
 * Что человек слышит после поиска по тексту, доехавшему сюда не целиком (#1014).
 *
 * Ответ говорит, где искали. «Ничего не нашлось» про документ, большую часть которого поиск
 * не видел, — ложь о документе, а «нашлось 1 место — на странице 3» звучит как «во всём
 * документе одно», когда второе стоит на странице 45, которая сюда не доехала.
 *
 * [cutPage] — страница, на которой текст обрывается ([pageCutAt]); `null` — границы страниц
 * неизвестны, и тогда сказать можно только «в начале документа». Обрыв на первой же странице
 * назван так же: «до страницы 1» не говорит человеку ничего.
 */
fun foundInPartLabel(hits: Int, pages: List<Int>?, cutPage: Int?): String {
    val upTo = cutPage?.takeIf { it > 1 }
    return when {
        hits == 0 && upTo != null -> tr("До страницы {0} ничего не нашлось: дальше текст сюда не доехал", upTo)
        hits == 0 -> tr("В начале документа ничего не нашлось: дальше текст сюда не доехал")
        upTo != null -> tr("{0}. Текст сюда доехал только до страницы {1}", foundInDocumentLabel(hits, pages), upTo)
        else -> tr("{0}. Сюда доехало только начало текста", foundInDocumentLabel(hits, pages))
    }
}

/**
 * Ответ поиска по документу, прочитанному не целиком, — о прочитанной части (карточка «Не
 * отвечать «Ничего не нашлось» по скану, прочитанному не целиком», 28.11.2026).
 *
 * Скан на 110 страниц телефон прочитал на сотню, честно сказал «100 из 110», а «Найти в
 * документе» на слово со 107-й страницы ответило «Ничего не нашлось» — ответ обо всём
 * документе, хвост которого никто не видел. Тот же класс, что текст, доехавший обрезком
 * ([foundInPartLabel]): там не доехало прочитанное, здесь не прочитано само.
 *
 * [said] — ответ по тому тексту, что здесь лежит, вместе с оговоркой об обрезке, если [cut].
 * Оговорки складываются, а не спорят: обрезок говорит, докуда сюда доехал текст, счёт — сколько
 * страниц прочитано вообще. «Ничего не нашлось» без обрезка заменяется целиком — оно и есть
 * ложь, которую надо убрать; с обрезком оно уже названо частью.
 *
 * Прочтение, легшее до того, как счёт страниц стал знанием, счёта не знает, но о недочитанном
 * говорит состояние вопроса чтения; тогда оговорка — без чисел, а не никакая.
 */
fun foundInReadPagesLabel(said: String, hits: Int, cut: Boolean, metadata: Map<String, String>): String {
    val coverage = pageCoverageOf(metadata)
    val partly = coverage?.let { !it.complete }
        ?: (investigationStateOf(metadata, KnownCapabilities.IMAGE_TEXT) == InvestigationState.INSUFFICIENTLY_INVESTIGATED)
    if (!partly) return said
    return when {
        hits == 0 && !cut && coverage != null ->
            tr("На прочитанных страницах ничего не нашлось: прочитано {0} из {1}", coverage.count, coverage.total)
        hits == 0 && !cut -> tr("На прочитанных страницах ничего не нашлось: документ прочитан не целиком")
        coverage != null -> said + tr(" · прочитано страниц: {0} из {1}", coverage.count, coverage.total)
        else -> said + tr(" · документ прочитан не целиком")
    }
}

/**
 * Номера страниц словами: «2 и 5», «2, 3 и 5». Длинный список не читается, поэтому после
 * [PAGES_NAMED] номеров называется только, сколько страниц ещё.
 */
private fun pageList(pages: List<Int>): String {
    if (pages.size > PAGES_NAMED + 1) {
        return tr("{0} и ещё {1}", pages.take(PAGES_NAMED).joinToString(", "), pages.size - PAGES_NAMED)
    }
    return tr("{0} и {1}", pages.dropLast(1).joinToString(", "), pages.last())
}

/** Сколько номеров страниц называется словами, прежде чем сказать «и ещё». */
private const val PAGES_NAMED = 5
