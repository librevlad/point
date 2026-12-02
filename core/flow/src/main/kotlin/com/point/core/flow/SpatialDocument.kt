package com.point.core.flow

import kotlin.math.abs
import kotlin.math.roundToInt

/** Coordinates refer to the unmodified source image. The raster may be downsampled. */
data class DocumentRaster(val rawWidth: Int, val rawHeight: Int, val width: Int, val height: Int, val gray: ByteArray)
fun interface DocumentRasterReader { fun read(path: String): DocumentRaster? }
data class PageRule(val horizontal: Boolean, val at: Float, val from: Float, val to: Float)
data class SpatialTextLine(val box: Box, val text: String, val fontPt: Int)
data class SpatialCell(
    val box: Box, val text: String, val fontPt: Int, val border: Boolean, val uncertain: Boolean,
    val textLines: List<SpatialTextLine> = emptyList(),
)
data class SpatialDocument(val width: Float, val height: Float, val cells: List<SpatialCell>, val detectedCells: Int,
    val graphics:List<OriginalGraphicRegion> = emptyList())

/** Local line detector. A long, dark run is evidence of a rule, never inferred from text. */
fun documentRules(raster: DocumentRaster): List<PageRule> {
    val w = raster.width
    val h = raster.height
    if (w !in 32..4096 || h !in 32..4096 || raster.gray.size != w * h ||
        raster.rawWidth <= 0 || raster.rawHeight <= 0) return emptyList()
    val sx = raster.rawWidth.toFloat() / w
    val sy = raster.rawHeight.toFloat() / h
    fun scan(horizontal: Boolean): List<PageRule> {
        val across = if (horizontal) w else h
        val count = if (horizontal) h else w
        val minimum = if (horizontal) maxOf(22, across / 17) else maxOf(20, across / 55)
        val runs = mutableListOf<PageRule>()
        for (j in 0 until count) {
            var start = -1
            var last = -1
            fun finish() {
                if (start >= 0 && last - start + 1 >= minimum) runs += PageRule(horizontal,j.toFloat(),start.toFloat(),(last+1).toFloat())
                start = -1
                last = -1
            }
            for (i in 0 until across) {
                val pixel = (raster.gray[if (horizontal) j*w+i else i*w+j].toInt() and 255)
                if (pixel < 140) {
                    if (start < 0) start = i
                    last = i
                } else if (start >= 0 && i-last > 3) finish()
            }
            finish()
        }
        // Merge parallel fragments from a thick or slightly tilted line, not distant rules.
        val merged = mutableListOf<PageRule>()
        for (run in runs) {
            val index = merged.indexOfLast { abs(it.at-run.at) <= 3f &&
                minOf(it.to,run.to)-maxOf(it.from,run.from) >= minOf(it.to-it.from,run.to-run.from)*0.25f }
            if (index >= 0) {
                val old = merged[index]
                merged[index] = PageRule(horizontal, (old.at+run.at)/2, minOf(old.from,run.from),maxOf(old.to,run.to))
            } else merged += run
            if (merged.size > 6000) return emptyList()
        }
        return merged.filter { it.to-it.from >= minimum }
            .sortedByDescending { it.to-it.from }.take(180)
            .map { if (horizontal) PageRule(true,it.at*sy,it.from*sx,it.to*sx)
                else PageRule(false,it.at*sx,it.from*sy,it.to*sy) }
    }
    return scan(true)+scan(false)
}

private fun axes(values: List<Float>, extent: Float, tolerance: Float): List<Float> {
    val out = mutableListOf(0f)
    values.filter { it.isFinite() && it > tolerance && it < extent-tolerance }.sorted().forEach {
        if (it-out.last() > tolerance) out += it
    }
    out += extent
    return out
}
private fun List<Float>.nearest(x: Float): Int = indices.minByOrNull { abs(this[it]-x) } ?: 0

/** Find closed rectangular faces by joining elementary grid cells across absent rules.
 * A face with an open perimeter is background; irregular faces are not invented as tables. */
internal fun ruledCells(width: Float, height: Float, rules: List<PageRule>): List<Box> {
    val tx = maxOf(2f,width/350f)
    val ty = maxOf(2f,height/400f)
    val xs = axes(rules.filter { !it.horizontal }.map { it.at },width,tx)
    val ys = axes(rules.filter { it.horizontal }.map { it.at },height,ty)
    val nx = xs.size-1
    val ny = ys.size-1
    if (nx*ny > 30000 || nx < 3 || ny < 3) return emptyList()
    fun wall(horizontal: Boolean, at: Float, from: Float, to: Float): Boolean {
        val tolerance = if (horizontal) ty else tx
        val pieces = rules.filter { it.horizontal == horizontal && abs(it.at-at) <= tolerance*1.5f &&
            it.to >= from && it.from <= to }.sortedBy { it.from }
        val slack = maxOf(tolerance*2, (to-from)*0.08f)
        var reached = from
        for (p in pieces) {
            if (p.from > reached+slack) break
            reached = maxOf(reached,p.to)
            if (reached >= to-slack) return true
        }
        return false
    }
    val horizontal = Array(ny+1) { r -> BooleanArray(nx) { c -> wall(true,ys[r],xs[c],xs[c+1]) } }
    val vertical = Array(ny) { r -> BooleanArray(nx+1) { c -> wall(false,xs[c],ys[r],ys[r+1]) } }
    val seen = BooleanArray(nx*ny)
    val out = mutableListOf<Box>()
    for (start in seen.indices) {
        if (seen[start]) continue
        val queue = ArrayDeque<Int>()
        queue.add(start); seen[start] = true
        var c0=nx; var c1=0; var r0=ny; var r1=0; var n=0; var open=false
        fun add(r:Int,c:Int) {
            if (r !in 0 until ny || c !in 0 until nx) { open=true; return }
            val k=r*nx+c
            if (!seen[k]) { seen[k]=true; queue.add(k) }
        }
        while (queue.isNotEmpty()) {
            val k=queue.removeFirst(); val r=k/nx; val c=k%nx
            n++; c0=minOf(c0,c); c1=maxOf(c1,c); r0=minOf(r0,r); r1=maxOf(r1,r)
            if (!horizontal[r][c]) add(r-1,c)
            if (!horizontal[r+1][c]) add(r+1,c)
            if (!vertical[r][c]) add(r,c-1)
            if (!vertical[r][c+1]) add(r,c+1)
        }
        if (!open && n==(c1-c0+1)*(r1-r0+1) && xs[c1+1]-xs[c0] >= tx*2 && ys[r1+1]-ys[r0] >= ty*2)
            out += Box(xs[c0],ys[r0],xs[c1+1],ys[r1+1])
    }
    return out
}

private data class SpatialWord(val text:String,val box:Box,val uncertain:Boolean,val modelLine:Boolean)

fun spatialDocument(layer: AtomLayer, rawWidth:Int, rawHeight:Int, rawRules:List<PageRule> = emptyList()): SpatialDocument? {
    if (rawWidth <= 0 || rawHeight <= 0 || layer.atoms.isEmpty()) return null
    // Never combine different pages into the coordinate system of one page.
    if (layer.atoms.map { it.page }.distinct().size != 1 || layer.atoms.size > 20000) return null
    fun transform(box:Box) = layer.transform?.toUpright(box) ?: box
    val extent = transform(Box(0f,0f,rawWidth.toFloat(),rawHeight.toFloat()))
    val width = extent.width; val height=extent.height
    if (!width.isFinite() || !height.isFinite() || width <= 0 || height <= 0) return null
    fun placed(box:Box):Box {
        val b=transform(box)
        return Box(b.left-extent.left,b.top-extent.top,b.right-extent.left,b.bottom-extent.top)
    }
    val rules = rawRules.mapNotNull { rule ->
        val box = placed(if (rule.horizontal) Box(rule.from,rule.at,rule.to,rule.at)
            else Box(rule.at,rule.from,rule.at,rule.to))
        if (!box.left.isFinite() || !box.top.isFinite()) null
        else if (box.width > box.height) PageRule(true,box.top,box.left,box.right)
        else PageRule(false,box.left,box.top,box.bottom)
    }
    val words = layer.atoms.mapNotNull { atom ->
        val b=placed(atom.box)
        if (atom.text.isBlank() || !listOf(b.left,b.top,b.right,b.bottom).all { it.isFinite() } ||
            b.width <= 0 || b.height <= 0 || b.left < -width/50 || b.top < -height/50 ||
            b.right > width*1.02f || b.bottom > height*1.02f) null
        else SpatialWord(atom.text,Box(b.left.coerceIn(0f,width),b.top.coerceIn(0f,height),
            b.right.coerceIn(0f,width),b.bottom.coerceIn(0f,height)),
            (layer.incomplete != null && atom.reader!="vision-region") || atom.confidence < 0.75f,atom.reader=="vision-region")
    }
    // A partial geometry sheet must not silently drop valid text from the positional layer.
    if (words.isEmpty() || words.size != layer.atoms.count { it.text.isNotBlank() }) return null
    val med = words.map { it.box.height }.sorted().let { it[it.size/2] }.coerceAtLeast(1f)
    val faces = ruledCells(width,height,rules)
    val byFace = Array(faces.size) { mutableListOf<SpatialWord>() }
    val free=mutableListOf<SpatialWord>()
    words.forEach { word ->
        val i=faces.indexOfFirst { it.contains(word.box.centerX,word.box.centerY) }
        val face=faces.getOrNull(i)
        val share=if(face==null)0f else (minOf(face.right,word.box.right)-maxOf(face.left,word.box.left)).coerceAtLeast(0f)*
            (minOf(face.bottom,word.box.bottom)-maxOf(face.top,word.box.top)).coerceAtLeast(0f)/maxOf(1f,word.box.width*word.box.height)
        if (i<0 || (word.modelLine && share<0.65f)) free+=word else byFace[i]+=word
    }
    fun lines(words:List<SpatialWord>):List<List<SpatialWord>> {
        val rows=mutableListOf<MutableList<SpatialWord>>()
        words.sortedBy { it.box.centerY }.forEach { word ->
            val r=rows.lastOrNull()
            if (r!=null && !word.modelLine && r.none{it.modelLine} && abs(r.map { it.box.centerY }.average()-word.box.centerY) <= med*0.55) r+=word
            else rows+=mutableListOf(word)
        }
        return rows.map { it.sortedBy { word -> word.box.left } }
    }
    fun cell(box:Box,words:List<SpatialWord>,border:Boolean):SpatialCell {
        val textLines=lines(words).map { row ->
            val b=row.map { it.box }.reduce(Box::union)
            val glyph=row.map { it.box.height }.sorted().let { it[it.size/2] }
            val pt=(glyph*595f/width/0.78f).roundToInt().coerceIn(4,22)
            SpatialTextLine(b,row.joinToString(" ") { it.text },pt)
        }
        val text=textLines.joinToString("\n") { it.text }
        val glyph = words.map { it.box.height }.sorted().let { if (it.isEmpty()) med else it[it.size/2] }
        val pt=(glyph*595f/width/0.78f).roundToInt().coerceIn(6,22)
        return SpatialCell(box,text,pt,border,words.any { it.uncertain },textLines)
    }
    val cells=faces.mapIndexed { i,box -> cell(box,byFace[i],true) }.toMutableList()
    for (line in lines(free)) {
        val groups=mutableListOf<MutableList<SpatialWord>>()
        line.forEach { word ->
            val g=groups.lastOrNull()
            if (g!=null && word.box.left-g.last().box.right <= med*2.5f) g+=word
            else groups+=mutableListOf(word)
        }
        for (g in groups) {
            val b=g.map { it.box }.reduce(Box::union)
            val padded=Box(b.left,(b.top-med*0.13f).coerceAtLeast(0f),
                (b.right+med*0.45f).coerceAtMost(width),(b.bottom+med*0.3f).coerceAtMost(height))
            // A free fragment near a rule is still text. Do not hide it under a merged cell.
            val collision=cells.any { it.box.left < padded.right && it.box.right > padded.left &&
                it.box.top < padded.bottom && it.box.bottom > padded.top }
            cells+=cell(if (collision) b else padded,g,false)
        }
    }
    return SpatialDocument(width,height,cells,faces.size)
}
