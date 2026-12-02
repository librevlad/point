package com.point.core.flow

import kotlin.math.roundToInt

/** Native fixed-layout table with gridSpan/vMerge, never an image of the form. */
internal object SpatialWordXml {
    private fun xml(value:String)=value.filter{it.code>=32||it=='\n'||it=='\t'||it=='\r'}
        .replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
    fun table(page:SpatialDocument):String? {
        val grid=nativeReplicaGrid(page)?:return null
        if(grid.recovery.isNotEmpty())return null
        val scale=minOf(11200.0/page.width,15000.0/page.height)
        fun twips(v:Float)=(v*scale).roundToInt().coerceAtLeast(0)
        val widths=grid.x.zipWithNext().map{(a,b)->(twips(b)-twips(a)).coerceAtLeast(1)}
        val heights=grid.y.zipWithNext().map{(a,b)->(twips(b)-twips(a)).coerceAtLeast(1)}
        val owner=Array(grid.rows){arrayOfNulls<NativeGridEntry>(grid.columns)}
        for(e in grid.entries)for(r in e.r..e.endR)for(c in e.c..e.endC)owner[r][c]=e
        return buildString {
            val total=widths.sum()
            append("""<w:tbl><w:tblPr><w:tblW w:w="$total" w:type="dxa"/><w:tblInd w:w="0" w:type="dxa"/><w:tblLayout w:type="fixed"/><w:tblCellMar><w:top w:w="0" w:type="dxa"/><w:left w:w="12" w:type="dxa"/><w:bottom w:w="0" w:type="dxa"/><w:right w:w="12" w:type="dxa"/></w:tblCellMar></w:tblPr><w:tblGrid>""")
            widths.forEach{append("""<w:gridCol w:w="$it"/>""")}
            append("</w:tblGrid>")
            for(r in 0 until grid.rows){
                val ht=heights[r]
                append("""<w:tr><w:trPr><w:cantSplit/><w:trHeight w:val="$ht" w:hRule="atLeast"/></w:trPr>""")
                var c=0
                while(c<grid.columns){
                    val e=owner[r][c]
                    val end=if(e!=null)e.endC else {
                        var last=c
                        while(last+1<grid.columns&&owner[r][last+1]==null)last++
                        last
                    }
                    val span=end-c+1
                    val w=(c..end).sumOf{widths[it]}
                    append("""<w:tc><w:tcPr><w:tcW w:w="$w" w:type="dxa"/>""")
                    if(span>1)append("""<w:gridSpan w:val="$span"/>""")
                    if(e!=null&&e.endR>e.r)append(if(r==e.r)"""<w:vMerge w:val="restart"/>""" else "<w:vMerge/>")
                    if(e?.cell?.border==true){
                        append("<w:tcBorders>")
                        for(edge in listOf("top","left","bottom","right")){
                            val draw=edge!="top"&&edge!="bottom"||edge=="top"&&r==e.r||edge=="bottom"&&r==e.endR
                            append(if(draw)"""<w:$edge w:val="single" w:sz="4"/>""" else """<w:$edge w:val="nil"/>""")
                        }
                        append("</w:tcBorders>")
                    }
                    append("""<w:vAlign w:val="center"/></w:tcPr>""")
                    val cell=e?.cell?.takeIf{r==e.r}
                    if(cell==null||cell.text.isBlank())append("""<w:p><w:pPr><w:spacing w:before="0" w:after="0" w:line="20" w:lineRule="exact"/><w:rPr><w:sz w:val="2"/></w:rPr></w:pPr></w:p>""")
                    else {
                        val half=(cell.fontPt*scale*page.width/595.0/20*2).roundToInt().coerceIn(8,44)
                        val align=measuredAlignment(cell)
                        cell.text.lines().forEach{line->
                            append("""<w:p><w:pPr><w:spacing w:before="0" w:after="0"/><w:jc w:val="$align"/></w:pPr><w:r><w:rPr><w:rFonts w:ascii="Arial" w:hAnsi="Arial" w:cs="Arial"/><w:sz w:val="$half"/>""")
                            if(cell.uncertain)append("""<w:highlight w:val="yellow"/>""")
                            append("""</w:rPr><w:t xml:space="preserve">""").append(xml(line)).append("</w:t></w:r></w:p>")
                        }
                    }
                    append("</w:tc>");c=end+1
                }
                append("</w:tr>")
            }
            append("</w:tbl>")
        }
    }
}
