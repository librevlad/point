package com.point.core.flow

/**
 * Position text and observed table borders directly in EMUs, independently of Excel column
 * rounding. The native cell layout remains on its own sheet; this page uses editable Office
 * shapes. No photograph, seal or signature is painted behind editable text.
 */
internal object PageReplicaDrawing {
    private fun xml(value:String)=value.filter { it.code>=32 || it=='\n' || it=='\t' || it=='\r' }
        .replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;")
    private const val WIDTH_EMU=7_560_000L // A4 width, approximately 595 pt
    private const val NS="http://schemas.openxmlformats.org/drawingml/2006/"
    fun drawing(page:SpatialDocument):String=buildString {
        val scale=WIDTH_EMU/page.width.toDouble()
        fun emu(v:Float)=(v*scale).toLong().coerceAtLeast(0)
        var id=0
        append("""<?xml version="1.0" encoding="UTF-8"?><xdr:wsDr xmlns:xdr="${NS}spreadsheetDrawing" xmlns:a="${NS}main">""")
        fun shape(box:Box,body:String,border:Boolean,name:String) {
            if(box.width<=0 || box.height<=0)return
            val x=emu(box.left);val y=emu(box.top);val w=emu(box.width).coerceAtLeast(1);val h=emu(box.height).coerceAtLeast(1)
            id++
            append("""<xdr:absoluteAnchor><xdr:pos x="$x" y="$y"/><xdr:ext cx="$w" cy="$h"/><xdr:sp><xdr:nvSpPr><xdr:cNvPr id="$id" name="$name $id"/><xdr:cNvSpPr txBox="${if(border)0 else 1}"/></xdr:nvSpPr><xdr:spPr><a:xfrm><a:off x="$x" y="$y"/><a:ext cx="$w" cy="$h"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/>""")
            if(border)append("""<a:ln w="6350"><a:solidFill><a:srgbClr val="000000"/></a:solidFill></a:ln>""")
            else append("<a:ln><a:noFill/></a:ln>")
            append("</xdr:spPr>").append(body).append("</xdr:sp><xdr:clientData/></xdr:absoluteAnchor>")
        }
        // Shared edges overlap exactly; drawing does not infer any text or fabricate missing lines.
        page.cells.filter { it.border }.forEach { shape(it.box,"",true,"Table cell") }
        for(cell in page.cells) {
            if(cell.text.isBlank())continue
            val lines=cell.textLines.ifEmpty { listOf(SpatialTextLine(cell.box,cell.text,cell.fontPt)) }
            for(line in lines) {
                val b=line.box
                val pad=maxOf(0.5f,b.height*0.12f)
                val textBox=Box(b.left,(b.top-pad).coerceAtLeast(0f),
                    (b.right+maxOf(b.height*0.5f,b.width*0.12f)).coerceAtMost(page.width),
                    (b.bottom+b.height*0.35f).coerceAtMost(page.height))
                val estimated=line.text.sumOf { ch ->
                    when { ch.isWhitespace()->0.30; ch in "ilI|.,:;!1'"->0.30; ch in "MWЖШЩЮФ"->0.80; else->0.56 }
                }.coerceAtLeast(1.0)
                val fit=((textBox.width*595.0/page.width)/estimated).coerceAtLeast(3.0)
                val font=(minOf(line.fontPt.toDouble(),fit,22.0)*100).toInt().coerceAtLeast(300)
                val body=buildString {
                    append("""<xdr:txBody><a:bodyPr wrap="none" lIns="0" tIns="0" rIns="0" bIns="0" anchor="t" vertOverflow="overflow" horzOverflow="overflow"><a:noAutofit/></a:bodyPr><a:lstStyle/>""")
                    line.text.split('\n').forEach { text ->
                        append("""<a:p><a:pPr algn="l"><a:lnSpc><a:spcPct val="100000"/></a:lnSpc><a:spcBef><a:spcPts val="0"/></a:spcBef><a:spcAft><a:spcPts val="0"/></a:spcAft></a:pPr><a:r><a:rPr lang="uk-UA" sz="$font"><a:solidFill><a:srgbClr val="000000"/></a:solidFill><a:latin typeface="Arial"/><a:ea typeface="Arial"/><a:cs typeface="Arial"/></a:rPr><a:t>${xml(text)}</a:t></a:r><a:endParaRPr lang="uk-UA" sz="$font"/></a:p>""")
                    }
                    append("</xdr:txBody>")
                }
                shape(textBox,body,false,"Editable text")
            }
        }
        append("</xdr:wsDr>")
    }
    fun worksheet(page:SpatialDocument):String {
        // Fixed-width columns/rows provide a single printed page, independent of text-box geometry.
        val rows=kotlin.math.ceil(page.height*595.0/page.width/15).toInt().coerceIn(1,250)
        return """<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheetPr><pageSetUpPr fitToPage="1"/></sheetPr><dimension ref="A1:J$rows"/><sheetViews><sheetView workbookViewId="0" tabSelected="1" showGridLines="0" showRowColHeaders="0"/></sheetViews><sheetFormatPr defaultRowHeight="15"/><cols><col min="1" max="10" width="11.34" customWidth="1"/></cols><sheetData><row r="$rows"><c r="J$rows"/></row></sheetData><pageMargins left="0" right="0" top="0" bottom="0" header="0" footer="0"/><pageSetup paperSize="9" orientation="portrait" fitToWidth="1" fitToHeight="1"/><drawing r:id="rId1"/></worksheet>"""
    }
    const val RELS="""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/drawing" Target="../drawings/drawing2.xml"/></Relationships>"""
}
