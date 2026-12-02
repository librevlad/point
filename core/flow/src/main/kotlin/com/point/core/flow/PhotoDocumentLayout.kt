package com.point.core.flow

import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/** An observed, editable layout; geometry never licenses inventing missing characters. */
data class ReplicaLine(
    val text: String,
    val indentTwips: Int = 0,
    val beforeTwips: Int = 0,
    val fontHalfPoints: Int = 22,
    val uncertain: Boolean = false,
)

data class ReplicaBlock(val lines: List<ReplicaLine>, val table: List<List<String>> = emptyList())

/** Full original page, kept separately from the editable reconstruction as evidence. */
data class OriginalPage(val bytes: ByteArray, val extension: String, val width: Int, val height: Int) {
    val contentType: String get() = if (extension == "png") "image/png" else "image/jpeg"
}

/** Read only recognized, bounded image formats. Never treat a PDF or arbitrary file as an image. */
internal fun originalPage(path: String): OriginalPage? {
    val file = File(path)
    if (!file.isFile || file.length() !in 24L..(20L * 1024 * 1024)) return null
    val bytes = runCatching {
        file.inputStream().use { stream ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                if (out.size() + n > 20 * 1024 * 1024) return null
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
    }.getOrNull()?.takeIf { it.size >= 24 } ?: return null
    fun b(i: Int) = bytes[i].toInt() and 255
    fun u16(i: Int) = b(i) * 256 + b(i + 1)
    fun u32(i: Int) = (0..3).fold(0L) { n, j -> n * 256 + b(i + j) }
    val pngMagic = listOf(137,80,78,71,13,10,26,10)
    if (bytes.size >= 33 && pngMagic.indices.all { b(it) == pngMagic[it] } &&
        bytes.copyOfRange(12,16).decodeToString() == "IHDR") {
        val w = u32(16); val h = u32(20)
        if (w in 1L..20000L && h in 1L..20000L && w * h <= 100_000_000L)
            return OriginalPage(bytes, "png", w.toInt(), h.toInt())
        return null
    }
    if (b(0) != 255 || b(1) != 216) return null
    var i = 2
    while (i + 4 < bytes.size) {
        if (b(i++) != 255) return null
        while (i < bytes.size && b(i) == 255) i++
        if (i >= bytes.size) return null
        val marker = b(i++)
        if (marker == 0xd9 || marker == 0xda) break
        if (marker in 0xd0..0xd7 || marker == 1) continue
        if (i + 2 > bytes.size) return null
        val n = u16(i)
        if (n < 2 || i + n > bytes.size) return null
        if (marker in setOf(0xc0,0xc1,0xc2,0xc3,0xc5,0xc6,0xc7,0xc9,0xca,0xcb,0xcd,0xce,0xcf) && n >= 8) {
            val h = u16(i + 3); val w = u16(i + 5)
            if (w in 1..20000 && h in 1..20000 && w.toLong() * h <= 100_000_000L)
                return OriginalPage(bytes, "jpg", w, h)
            return null
        }
        i += n
    }
    return null
}

/** Rows are grouped geometrically, not by semantic reading order (which can traverse columns). */
fun reconstructPhotoLayout(layer: AtomLayer): List<ReplicaBlock> {
    data class Word(val atom: Atom, val box: Box)
    val words = layer.atoms.map { Word(it, layer.transform?.toUpright(it.box) ?: it.box) }
        .filter { it.atom.text.isNotBlank() && listOf(it.box.left,it.box.top,it.box.right,it.box.bottom).all(Float::isFinite) &&
            it.box.width > 0 && it.box.height > 0 }
    if (words.isEmpty()) return emptyList()
    val heights = words.map { it.box.height }.sorted()
    val height = heights[heights.size / 2].coerceAtLeast(1f)
    val left = words.minOf { it.box.left }
    val width = (words.maxOf { it.box.right } - left).coerceAtLeast(1f)
    val rows = mutableListOf<MutableList<Word>>()
    words.sortedBy { it.box.centerY }.forEach { word ->
        val row = rows.lastOrNull()
        if (row != null && abs(row.map { it.box.centerY }.average() - word.box.centerY) <= height * 0.45)
            row.add(word)
        else rows.add(mutableListOf(word))
    }
    data class Row(val groups: List<List<Word>>, val line: ReplicaLine)
    var priorBottom = rows.first().minOf { it.box.top }
    val observed = rows.map { raw ->
        val sorted = raw.sortedBy { it.box.left }
        val groups = mutableListOf<MutableList<Word>>()
        sorted.forEach { word ->
            val group = groups.lastOrNull()
            if (group != null && word.box.left - group.last().box.right <= 1.5f * height) group.add(word)
            else groups.add(mutableListOf(word))
        }
        val top = sorted.minOf { it.box.top }
        val gap = ((top - priorBottom).coerceAtLeast(0f) * 9000 / width).roundToInt().coerceIn(0, 1800)
        priorBottom = sorted.maxOf { it.box.bottom }
        Row(groups, ReplicaLine(
            text = sorted.joinToString(" ") { it.atom.text },
            indentTwips = ((sorted.first().box.left - left) * 9000 / width).roundToInt().coerceIn(0, 8000),
            beforeTwips = gap,
            fontHalfPoints = (22 * sorted.map { it.box.height }.average() / height).roundToInt().coerceIn(12, 56),
            uncertain = layer.incomplete != null || sorted.any { it.atom.confidence < 0.75f },
        ))
    }
    val blocks = mutableListOf<ReplicaBlock>()
    var i = 0
    while (i < observed.size) {
        val first = observed[i]
        val cols = first.groups.size
        var end = i + 1
        if (cols in 2..16) {
            while (end < observed.size) {
                val row = observed[end]
                if (row.groups.size != cols || row.line.beforeTwips > 400 ||
                    (0 until cols).any { c -> abs(row.groups[c].first().box.left - first.groups[c].first().box.left) > height * 1.5f }) break
                end++
            }
        }
        // Require three aligned rows; isolated gaps are not evidence of a table.
        if (end - i >= 3) {
            val band = observed.subList(i, end)
            blocks += ReplicaBlock(band.map { it.line }, band.map { row ->
                row.groups.map { group -> group.joinToString(" ") { it.atom.text } }
            })
            i = end
        } else {
            blocks += ReplicaBlock(listOf(first.line))
            i++
        }
    }
    return blocks
}

internal fun trReplicaNotice(): String = com.point.core.model.tr("Редактируемая реконструкция — сверьте с оригиналом; подписи и печати подтверждаются только оригиналом.")

/** Retain the recognized text if positional OCR omits or duplicates any token. */
internal fun replicaCoversText(blocks: List<ReplicaBlock>, text: String): Boolean {
    fun tokens(s: String) = s.split(Regex("\\s+")).filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
    val reconstructed = blocks.flatMap { block ->
        if (block.table.isEmpty()) block.lines.map { it.text } else block.table.flatten()
    }.joinToString(" ")
    return tokens(reconstructed) == tokens(text)
}
