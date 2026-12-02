package com.point.core.flow

import kotlin.math.abs

/** Native editable worksheet geometry. Kept separate from the reconciled data sheet. */
internal object SpatialSheetXml {
    private val sizes = listOf(6,7,8,9,10,11,12,14,16,18,22)
    private const val BASE_STYLES=11
    fun styles(base:String):String {
        val fonts=sizes.joinToString("") { """<font><sz val="$it"/><name val="Arial"/></font>""" }
        val xfs=buildString {
            for (i in sizes.indices) for (border in 0..1) for (flag in 0..1) for (alignment in listOf("left","center","right")) {
                val fill=if (flag==1) 4 else 0
                append("""<xf numFmtId="49" fontId="${i+3}" fillId="$fill" borderId="$border" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyNumberFormat="1" applyAlignment="1"><alignment vertical="center" horizontal="$alignment" wrapText="1"/></xf>""")
            }
        }
        return base.replace("<fonts count=\"3\">","<fonts count=\"${3+sizes.size}\">")
            .replace("</fonts>",fonts+"</fonts>")
            .replace("<cellXfs count=\"11\">","<cellXfs count=\"${BASE_STYLES+sizes.size*12}\">")
            .replace("</cellXfs>",xfs+"</cellXfs>")
    }
    private fun style(cell:SpatialCell):Int {
        val size=sizes.indices.minByOrNull { abs(sizes[it]-cell.fontPt) } ?: 5
        return BASE_STYLES+size*12+(if (cell.border) 6 else 0)+(if (cell.uncertain) 3 else 0)+
            listOf("left","center","right").indexOf(measuredAlignment(cell)).coerceAtLeast(0)
    }
    private fun escape(text:String) = text.filter { it.code>=32 || it=='\n' || it=='\t' || it=='\r' }
        .replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
    private fun col(index:Int):String {
        var i=index; val s=StringBuilder()
        while(i>=0){s.insert(0,'A'+i%26); i=i/26-1}
        return s.toString()
    }
    private fun coordinates(points:List<Float>,extent:Float):List<Float> {
        val result=mutableListOf(0f)
        val tolerance=maxOf(extent/900f,0.5f)
        points.filter { it.isFinite() && it>tolerance && it<extent-tolerance }.sorted().forEach {
            if(it-result.last()>tolerance) result+=it
        }
        result+=extent
        return result
    }
    private fun List<Float>.near(v:Float)=indices.minByOrNull { abs(this[it]-v) } ?: 0

    /** Cells are inserted into a common page grid, with actual empty gaps and native merges.
     * A collision goes to an explicit recovery row, never silently replaces another value. */
    fun sheet(page:SpatialDocument):String {
        val x=coordinates(page.cells.flatMap { listOf(it.box.left,it.box.right) },page.width)
        val y=coordinates(page.cells.flatMap { listOf(it.box.top,it.box.bottom) },page.height)
            .zipWithNext().flatMap { (a,b) ->
                // Excel caps row height at 409 points. Split large whitespace rather than crop it.
                val count=kotlin.math.ceil((b-a)*595.0/page.width/400).toInt().coerceAtLeast(1)
                (0 until count).map { a+(b-a)*it/count }
            }+page.height
        data class Entry(val r:Int,val c:Int,val endR:Int,val endC:Int,val cell:SpatialCell)
        val entries=mutableListOf<Entry>()
        val recovery=mutableListOf<SpatialCell>()
        val occupied=HashSet<Long>()
        fun key(r:Int,c:Int)=r.toLong()*16384+c
        for(cell in page.cells.sortedWith(compareByDescending<SpatialCell>{it.border}.thenBy { it.box.top }.thenBy { it.box.left })) {
            val c=x.near(cell.box.left).coerceAtMost(x.size-2)
            val r=y.near(cell.box.top).coerceAtMost(y.size-2)
            val eC=x.near(cell.box.right).coerceIn(c+1,x.size-1)-1
            val eR=y.near(cell.box.bottom).coerceIn(r+1,y.size-1)-1
            if ((eC-c+1).toLong()*(eR-r+1)>200000 || (r..eR).any { rr -> (c..eC).any { cc -> key(rr,cc) in occupied } }) {
                if (cell.text.isNotEmpty()) recovery+=cell.copy(uncertain=true,border=false)
                continue
            }
            for(rr in r..eR) for(cc in c..eC) occupied+=key(rr,cc)
            entries+=Entry(r,c,eR,eC,cell)
        }
        val scale=794.0/page.width
        val emitted=java.util.TreeMap<Int,MutableList<Pair<Int,String>>>()
        fun add(r:Int,c:Int,xml:String){emitted.getOrPut(r){mutableListOf()}.add(c to xml)}
        for(e in entries) {
            val s=style(e.cell); val ref="${col(e.c)}${e.r+1}"
            add(e.r,e.c,"""<c r="$ref" s="$s" t="inlineStr"><is><t xml:space="preserve">${escape(e.cell.text)}</t></is></c>""")
            if(e.cell.border) for(r in e.r..e.endR) for(c in e.c..e.endC)
                if ((r!=e.r || c!=e.c) && (r==e.r || r==e.endR || c==e.c || c==e.endC))
                    add(r,c,"""<c r="${col(c)}${r+1}" s="$s"/>""")
        }
        recovery.forEachIndexed { i,cell ->
            val r=y.size+i
            add(r,0,"""<c r="A${r+1}" s="${style(cell)}" t="inlineStr"><is><t xml:space="preserve">${escape(cell.text)}</t></is></c>""")
        }
        return buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetPr><pageSetUpPr fitToPage="1"/></sheetPr><sheetViews><sheetView showGridLines="0" showRowColHeaders="0" workbookViewId="0"/></sheetViews><sheetFormatPr defaultRowHeight="15"/><cols>""")
            for(c in 0 until x.size-1) {
                val px=(x[c+1]-x[c])*scale
                // Stored OOXML width already includes the glyph advance and cell padding.
                // Subtracting five pixels from EVERY boundary shrinks a complex form.
                val cw=(px/7.0).coerceIn(0.08,255.0)
                append("""<col min="${c+1}" max="${c+1}" width="$cw" customWidth="1"/>""")
            }
            append("</cols><sheetData>")
            for(r in 0..maxOf(y.size-2,emitted.lastKeyOrNull() ?: 0)) {
                val ht=if(r<y.size-1) ((y[r+1]-y[r])*scale*0.75).coerceIn(1.0,409.0) else 20.0
                append("""<row r="${r+1}" ht="$ht" customHeight="1">""")
                emitted[r]?.sortedBy { it.first }?.forEach { append(it.second) }
                append("</row>")
            }
            append("</sheetData>")
            val merges=entries.filter { it.r!=it.endR || it.c!=it.endC }
            val recoveryMerges=if(x.size>2) recovery.size else 0
            if(merges.isNotEmpty() || recoveryMerges>0) {
                append("""<mergeCells count="${merges.size+recoveryMerges}">""")
                merges.forEach { append("""<mergeCell ref="${col(it.c)}${it.r+1}:${col(it.endC)}${it.endR+1}"/>""") }
                recovery.indices.forEach { i ->
                    if(x.size>2) append("""<mergeCell ref="A${y.size+i+1}:${col(x.size-2)}${y.size+i+1}"/>""")
                }
                append("</mergeCells>")
            }
            append("""<pageMargins left="0" right="0" top="0" bottom="0" header="0" footer="0"/><pageSetup paperSize="9" orientation="portrait" fitToWidth="1" fitToHeight="1"/></worksheet>""")
        }
    }
    private fun <K,V> java.util.TreeMap<K,V>.lastKeyOrNull():K?=if(isEmpty())null else lastKey()
}
