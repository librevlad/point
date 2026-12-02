package com.point.core.flow

import com.point.core.model.tr
import com.point.core.model.trPlural

data class PageMatch(

    val atoms: List<Atom>,

    val region: Box,
) {

    val ids: List<String> get() = atoms.map { it.id }

    val text: String get() = atoms.joinToString(" ") { it.text }
}

fun AtomLayer.findOnPage(query: String, page: Int = 0): List<PageMatch> {
    val needle = foldForSearch(query)
    if (needle.isEmpty()) return emptyList()
    return lines(atoms.filter { it.page == page })
        .flatMap { line -> matchesInLine(line, needle) }

        .distinctBy { it.ids }
}

private fun matchesInLine(line: List<Atom>, needle: String): List<PageMatch> {
    val raw = StringBuilder()
    val rawOwner = ArrayList<Int>()
    line.forEachIndexed { index, atom ->
        raw.append(atom.text)
        repeat(atom.text.length) { rawOwner.add(index) }
    }
    val hay = StringBuilder()
    val owner = ArrayList<Int>()
    foldForSearch(raw) { ch, at ->
        hay.append(ch)
        owner.add(rawOwner[at])
    }
    val text = hay.toString()
    val found = mutableListOf<PageMatch>()
    var from = 0
    while (from <= text.length - needle.length) {
        val at = text.indexOf(needle, from)
        if (at < 0) break
        val hit = (at until at + needle.length).map { owner[it] }.distinct().map { line[it] }
        found += PageMatch(hit, hit.map { it.box }.reduce(Box::union))

        from = at + needle.length
    }
    return found
}

fun isSearchable(query: String): Boolean = foldForSearch(query).isNotEmpty()

internal fun foldForSearch(raw: CharSequence, onKeep: (Char, Int) -> Unit) {
    var prevKept: Char? = null
    for (i in raw.indices) {
        val c = raw[i].lowercaseChar().let { if (it == 'ё') 'е' else it }
        val kept: Char? = when {
            c.isWhitespace() || c in SEARCH_NOISE -> null
            c == '.' || c == ',' ->
                if (prevKept?.isDigit() == true && nextNonSpaceIsDigit(raw, i) && !isThousandsSeparator(raw,i)) '.' else null
            else -> c
        }
        if (kept != null) {
            onKeep(kept, i)
            prevKept = kept
        }
    }
}

// A group of three digits followed by a decimal separator and one or two decimal
// digits is an unambiguous grouped amount. Preserve dotted dates and item numbers.
private fun isThousandsSeparator(raw:CharSequence, at:Int):Boolean {
    if(at==0 || !raw[at-1].isDigit())return false
    var i=at+1
    while(i<raw.length && raw[i].isDigit())i++
    if(i-at!=4 || i>=raw.length || raw[i] !in ".,")return false
    if(raw[i]==raw[at])return false
    val start=++i
    while(i<raw.length && raw[i].isDigit())i++
    return i-start in 1..2 && (i==raw.length || raw[i] !in ".,")
}

private fun nextNonSpaceIsDigit(raw: CharSequence, at: Int): Boolean {
    var j = at + 1
    while (j < raw.length && raw[j].isWhitespace()) j++
    return j < raw.length && raw[j].isDigit()
}

internal fun foldForSearch(raw: CharSequence): String =
    buildString { foldForSearch(raw) { ch, _ -> append(ch) } }

private const val SEARCH_NOISE = "-–—«»„“”\"'‘’ʼ⚠"

fun foundOnPageLabel(matches: Int): String =
    if (matches == 0) tr("Ничего не нашлось") else tr("Нашлось {0} {1}", matches, placesWord(matches))

internal fun placesWord(n: Int): String = trPlural(n, "место", "места", "мест")
