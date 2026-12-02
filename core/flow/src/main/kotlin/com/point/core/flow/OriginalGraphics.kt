package com.point.core.flow

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Observed source coordinates, not synthesized or authenticated marks. */
data class OriginalGraphicRegion(val box:Box)
internal data class GraphicSourceRect(val left:Int,val top:Int,val right:Int,val bottom:Int,val box:Box)

/** Join repeated observations and partial regions crossing overlapping band seams. */
internal fun originalGraphicRegions(boxes:List<Box>,width:Float,height:Float):List<OriginalGraphicRegion> {
    if(!width.isFinite()||!height.isFinite()||width<=0||height<=0)return emptyList()
    val valid=boxes.take(1500).mapNotNull{b->
        if(!listOf(b.left,b.top,b.right,b.bottom).all{it.isFinite()})null
        else Box(b.left.coerceIn(0f,width),b.top.coerceIn(0f,height),b.right.coerceIn(0f,width),b.bottom.coerceIn(0f,height))
            .takeIf{it.width>=1f&&it.height>=1f}
    }
    fun match(a:Box,b:Box):Boolean {
        val x=(minOf(a.right,b.right)-maxOf(a.left,b.left)).coerceAtLeast(0f)
        val y=(minOf(a.bottom,b.bottom)-maxOf(a.top,b.top)).coerceAtLeast(0f)
        val share=x*y/minOf(a.width*a.height,b.width*b.height)
        val gap=maxOf(a.top-b.bottom,b.top-a.bottom,0f)
        return share>=0.30f || (x>=minOf(a.width,b.width)*0.75f &&
            abs(a.centerX-b.centerX)<=maxOf(a.width,b.width)*0.2f &&
            gap<=height*0.003f && y==0f)
    }
    val out=mutableListOf<Box>()
    for(b in valid){
        var region=b
        var i=0
        while(i<out.size){
            if(match(region,out[i])){region=region.union(out.removeAt(i));i=0}else i++
        }
        out+=region
    }
    return out.sortedWith(compareBy<Box>{it.top}.thenBy{it.left}).take(64).map(::OriginalGraphicRegion)
}

/** Contextual source window; never extract a cleaned, reusable authorization mark.
 * The whole original image stays in the package and is referenced by every object. */
internal fun graphicSourceRect(region:OriginalGraphicRegion,source:OriginalPage):GraphicSourceRect? {
    val w=source.width.toFloat();val h=source.height.toFloat();val b=region.box
    if(w<=0||h<=0||!listOf(b.left,b.top,b.right,b.bottom).all{it.isFinite()}||b.width<=0||b.height<=0)return null
    val pad=maxOf(8f,minOf(w,h)*0.018f,maxOf(b.width,b.height)*0.08f)
    val box=Box(floor((b.left-pad).coerceIn(0f,w)),floor((b.top-pad).coerceIn(0f,h)),
        ceil((b.right+pad).coerceIn(0f,w)),ceil((b.bottom+pad).coerceIn(0f,h)))
    if(box.width<1||box.height<1)return null
    fun percent(v:Float,extent:Float)=(v/extent*100000).roundToInt().coerceIn(0,100000)
    return GraphicSourceRect(percent(box.left,w),percent(box.top,h),percent(w-box.right,w),
        percent(h-box.bottom,h),box)
}
internal object GraphicReferenceSheet {
    private const val REL="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val PKG="http://schemas.openxmlformats.org/package/2006/relationships"
    private fun xml(v:String)=v.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;")
    fun worksheet():String {
        val label=xml(com.point.core.model.tr("Графика исходной страницы, только для сверки"))
        val notice=xml(trReplicaNotice())
        return """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="$REL"><sheetViews><sheetView workbookViewId="0" showGridLines="0"/></sheetViews><sheetFormatPr defaultRowHeight="15"/><cols><col min="1" max="12" width="12" customWidth="1"/></cols><sheetData><row r="1" ht="22" customHeight="1"><c r="A1" t="inlineStr"><is><t>$label</t></is></c></row><row r="2"><c r="A2" t="inlineStr"><is><t>$notice</t></is></c></row></sheetData><drawing r:id="rId1"/></worksheet>"""
    }
    const val SHEET_RELS="""<Relationships xmlns="$PKG"><Relationship Id="rId1" Type="$REL/drawing" Target="../drawings/drawing3.xml"/></Relationships>"""
    fun drawingRels(source:OriginalPage):String {
        val extension=source.extension
        return """<Relationships xmlns="$PKG"><Relationship Id="rId1" Type="$REL/image" Target="../media/original.$extension"/></Relationships>"""
    }
    fun drawing(source:OriginalPage,regions:List<OriginalGraphicRegion>):String=buildString {
        append("""<xdr:wsDr xmlns:xdr="http://schemas.openxmlformats.org/drawingml/2006/spreadsheetDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="$REL">""")
        val scale=7_560_000.0/source.width
        val offset=850_000L
        regions.take(64).forEachIndexed{i,region->
            val rect=graphicSourceRect(region,source)?:return@forEachIndexed
            val b=rect.box
            val x=(b.left*scale).toLong();val y=(b.top*scale).toLong()+offset
            val w=(b.width*scale).toLong().coerceAtLeast(1);val h=(b.height*scale).toLong().coerceAtLeast(1)
            val id=i+1; val l=rect.left;val t=rect.top;val r=rect.right;val bottom=rect.bottom
            val name="Source reference "+id
            val desc="Original page pixels; not authentication of edited content; x="+b.left.toInt()+" y="+b.top.toInt()
            append("""<xdr:absoluteAnchor><xdr:pos x="$x" y="$y"/><xdr:ext cx="$w" cy="$h"/><xdr:pic><xdr:nvPicPr><xdr:cNvPr id="$id" name="$name" descr="$desc"/><xdr:cNvPicPr><a:picLocks noChangeAspect="1"/></xdr:cNvPicPr></xdr:nvPicPr><xdr:blipFill><a:blip r:embed="rId1"/><a:srcRect l="$l" t="$t" r="$r" b="$bottom"/><a:stretch><a:fillRect/></a:stretch></xdr:blipFill><xdr:spPr><a:xfrm><a:off x="$x" y="$y"/><a:ext cx="$w" cy="$h"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:ln w="6350"><a:solidFill><a:srgbClr val="808080"/></a:solidFill></a:ln></xdr:spPr></xdr:pic><xdr:clientData/></xdr:absoluteAnchor>""")
        }
        append("</xdr:wsDr>")
    }
}
