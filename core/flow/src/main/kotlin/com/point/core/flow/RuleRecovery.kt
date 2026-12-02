package com.point.core.flow

import kotlin.math.abs

/** Recover faint, short table rulings only inside bands bounded by observed horizontal rules.
 * Restricting the search to bands prevents text glyphs and barcodes from becoming new grids. */
fun recoverDocumentRules(raster: DocumentRaster): List<PageRule> {
    val basic = documentRules(raster)
    val w = raster.width
    val h = raster.height
    if (w !in 32..4096 || h !in 32..4096 || raster.gray.size != w*h ||
        raster.rawWidth <= 0 || raster.rawHeight <= 0) return basic
    val sx = raster.rawWidth.toFloat()/w
    val sy = raster.rawHeight.toFloat()/h
    fun sample(x:Int,y:Int) = raster.gray[y.coerceIn(0,h-1)*w+x.coerceIn(0,w-1)].toInt() and 255
    fun dark(x:Int,y:Int,horizontal:Boolean):Boolean {
        val value=sample(x,y)
        val d=maxOf(3,minOf(w,h)/500)
        val side=if(horizontal) maxOf(sample(x,y-d),sample(x,y+d)) else maxOf(sample(x-d,y),sample(x+d,y))
        return value<210 && (value<105 || side-value>=24)
    }
    val horizontal=basic.filter { it.horizontal }.toMutableList()
    val vertical=basic.filter { !it.horizontal }.toMutableList()
    val tolX=maxOf(2.5f,raster.rawWidth/450f)
    val tolY=maxOf(2.5f,raster.rawHeight/500f)
    fun merge(into:MutableList<PageRule>,rule:PageRule,tol:Float) {
        val i=into.indexOfFirst { abs(it.at-rule.at)<=tol && minOf(it.to,rule.to)-maxOf(it.from,rule.from)>=-tol }
        if(i<0)into+=rule else {
            val old=into[i]
            into[i]=old.copy(from=minOf(old.from,rule.from),to=maxOf(old.to,rule.to))
        }
    }
    // Search for long faint strokes. A new horizontal boundary must cross existing verticals.
    val faint=mutableListOf<PageRule>()
    for(y in 0 until h) {
        var start=-1;var last=-1
        fun finish() {
            if(start>=0 && last-start+1>=maxOf(40,w/9)) {
                val rule=PageRule(true,y*sy,start*sx,(last+1)*sx)
                val cross=vertical.filter { it.at in (rule.from-tolX)..(rule.to+tolX) && rule.at in (it.from-2*tolY)..(it.to+2*tolY) }
                val spread=(cross.maxOfOrNull{it.at} ?: 0f)-(cross.minOfOrNull{it.at} ?: 0f)
                val near=horizontal.any { abs(it.at-rule.at)<=tolY && minOf(it.to,rule.to)>maxOf(it.from,rule.from) }
                if(near || (spread >= (rule.to-rule.from)*0.45f && cross.size>=2))merge(faint,rule,tolY)
            }
            start=-1;last=-1
        }
        for(x in 0 until w) {
            if(dark(x,y,true)){if(start<0)start=x;last=x}
            else if(start>=0 && x-last>7)finish()
        }
        finish()
        if(faint.size>240)break
    }
    faint.sortedByDescending{it.to-it.from}.forEach{merge(horizontal,it,tolY)}
    // Scan the actual intervals between nearby horizontal borders, not arbitrary short runs.
    val sorted=horizontal.sortedBy{it.at}
    for(i in sorted.indices) {
        val top=sorted[i]
        for(bottom in sorted.drop(i+1)) {
            val span=bottom.at-top.at
            if(span>raster.rawHeight*0.12f)break
            if(span<maxOf(7f,raster.rawHeight/250f))continue
            val left=maxOf(top.from,bottom.from);val right=minOf(top.to,bottom.to)
            if(right-left<maxOf(24f,raster.rawWidth/5f) || (right-left)<maxOf(top.to-top.from,bottom.to-bottom.from)*0.65f)continue
            // Only immediate compatible horizontal rules define a band.
            if(sorted.any { it.at>top.at+tolY && it.at<bottom.at-tolY &&
                minOf(it.to,right)-maxOf(it.from,left)>(right-left)*0.65f })continue
            val y0=(top.at/sy).toInt().coerceIn(0,h-1)
            val y1=(bottom.at/sy).toInt().coerceIn(y0,h-1)
            val n=y1-y0+1
            val candidates=mutableListOf<Pair<Int,Int>>()
            for(x in (left/sx).toInt().coerceIn(0,w-1)..(right/sx).toInt().coerceIn(0,w-1)) {
                var hits=0;var gap=0;var maxGap=0
                for(y in y0..y1) {
                    // Accept one-pixel drift but not a broad dark band.
                    val hit=dark(x,y,false)||dark(x-1,y,false)||dark(x+1,y,false)
                    if(hit){hits++;gap=0}else{gap++;maxGap=maxOf(maxGap,gap)}
                }
                if(hits>=n*0.92 && maxGap<=maxOf(2,n/12))candidates+=x to hits
            }
            var j=0
            while(j<candidates.size) {
                var k=j+1
                while(k<candidates.size && candidates[k].first-candidates[k-1].first<=2)k++
                val group=candidates.subList(j,k)
                // A thick dark block is not a thin printed ruling.
                if(group.last().first-group.first().first<=maxOf(6,w/200)) {
                    val peak=group.maxOf{it.second}
                    val xs=group.filter{it.second==peak}.map{it.first}
                    val x=xs.average().toFloat()*sx
                    val has=vertical.any { abs(it.at-x)<=tolX && it.from<=top.at+tolY && it.to>=bottom.at-tolY }
                    if(!has)merge(vertical,PageRule(false,x,top.at,bottom.at),tolX)
                }
                j=k
            }
        }
    }
    // An apparent horizontal run inside a header can be a word, not a table rule.
    // Require a physically continuous stroke between observed crossing uprights.
    val checked=horizontal.filter { line ->
        val cross=vertical.filter { it.at in (line.from-2*tolX)..(line.to+2*tolX) &&
            line.at in (it.from-2*tolY)..(it.to+2*tolY) }
        if(cross.size<2) false else {
            val x0=(cross.minOf{it.at}/sx).toInt().coerceIn(0,w-1)
            val x1=(cross.maxOf{it.at}/sx).toInt().coerceIn(x0,w-1)
            val y=(line.at/sy).toInt().coerceIn(0,h-1)
            val n=x1-x0+1
            (-2..2).any { off ->
                var hits=0;var gap=0;var longest=0
                for(x in x0..x1){
                    if(dark(x,y+off,true)||dark(x,y+off-1,true)||dark(x,y+off+1,true)){hits++;gap=0}
                    else {gap++;longest=maxOf(longest,gap)}
                }
                hits>=n*0.9 && longest<=maxOf(5,n/30)
            }
        }
    }
    val joined=mutableListOf<PageRule>()
    checked.sortedByDescending { it.to-it.from }.forEach { line -> merge(joined,line,tolY*1.35f) }
    val long=joined.filter { it.to-it.from>=raster.rawWidth*0.38f }
    val extended=joined.map { line ->
        val length=line.to-line.from
        val anchor=long.filter { abs(it.at-line.at)<raster.rawHeight*0.08f &&
            minOf(it.to,line.to)-maxOf(it.from,line.from)>=length*0.85f }.minByOrNull { abs(it.at-line.at) }
        if(anchor==null || length>=0.8f*(anchor.to-anchor.from))line else {
            val left=minOf(anchor.from,line.from);val right=maxOf(anchor.to,line.to)
            val x0=(left/sx).toInt().coerceIn(0,w-1);val x1=(right/sx).toInt().coerceIn(x0,w-1)
            val y=(line.at/sy).toInt()
            val outer=vertical.any { abs(it.at-left)<=2*tolX && line.at in (it.from-3*tolY)..(it.to+3*tolY) } &&
                vertical.any { abs(it.at-right)<=2*tolX && line.at in (it.from-3*tolY)..(it.to+3*tolY) }
            var hits=0;var gap=0;var maxGap=0
            for(x in x0..x1) {
                if((-4..4).any { dark(x,y+it,true) }) { hits++;gap=0 }
                else { gap++;maxGap=maxOf(maxGap,gap) }
            }
            if(outer && hits>=(x1-x0+1)*0.93 && maxGap<=maxOf(5,(x1-x0)/45))line.copy(from=left,to=right) else line
        }
    }
    val filtered=extended.filter { line ->
        val length=line.to-line.from
        val crossing=vertical.filter { it.at in (line.from-tolX)..(line.to+tolX) &&
            line.at in (it.from-2*tolY)..(it.to+2*tolY) }.map { it.at }.distinct().sorted()
        val gaps=crossing.zipWithNext { a,b -> b-a }.filter { it>1 }.sorted()
        val stripe=length<raster.rawWidth*0.3f && crossing.size>=9 && gaps.isNotEmpty() &&
            gaps[gaps.size/2]<raster.rawWidth/85f
        if(stripe) false else if(length>=raster.rawWidth*0.38f)true else {
            fun overlaps(anchor:PageRule)=minOf(anchor.to,line.to)-maxOf(anchor.from,line.from)>=length*0.85f
            val above=long.filter { it.at<line.at && overlaps(it) }.maxByOrNull { it.at }
            val below=long.filter { it.at>line.at && overlaps(it) }.minByOrNull { it.at }
            // Prefer the observed full-width table ruling over a short apparent stroke
            // within its band. Partial sub-grid boundaries are retained in independent tables.
            !(above!=null && below!=null && below.at-above.at<raster.rawHeight*0.12f)
        }
    }
    return filtered+vertical
}

/** A small shear aligns ruling rows without inventing pixels or changing the source page. */
data class DocumentDeskew(val raster:DocumentRaster,val rawSlope:Float)
fun deskewDocument(raster:DocumentRaster):DocumentDeskew {
    val w=raster.width;val h=raster.height
    if(w !in 64..4096 || h !in 64..4096 || raster.gray.size!=w*h || raster.rawWidth<=0 || raster.rawHeight<=0)
        return DocumentDeskew(raster,0f)
    val points=ArrayList<Int>()
    val step=if(w*h>2_500_000)3 else 2
    for(y in 1 until h-1) for(x in 0 until w step step) {
        val v=raster.gray[y*w+x].toInt() and 255
        if(v<135)points+=y*w+x
    }
    if(points.size<100 || points.size>w*h/3)return DocumentDeskew(raster,0f)
    fun score(slope:Float):Double {
        val counts=IntArray(h+40)
        for(p in points) {
            val x=p%w;val y=p/w
            val projected=(y-slope*(x-w/2f)+20).toInt()
            if(projected in counts.indices)counts[projected]++
        }
        // Favor long, concentrated rules instead of scattered letter strokes.
        return counts.filter { it>=w/(step*10) }.sumOf { it.toDouble()*it }
    }
    val zero=score(0f)
    val slope=(-20..20).maxByOrNull { score(it*0.002f) }!!*0.002f
    if(abs(slope)<0.003f || score(slope)<zero*1.06)return DocumentDeskew(raster,0f)
    val data=ByteArray(w*h){255.toByte()}
    for(y in 0 until h)for(x in 0 until w){
        val from=y+slope*(x-w/2f)
        val i=kotlin.math.floor(from).toInt()
        if(i in 0 until h-1){
            val t=from-i
            val a=raster.gray[i*w+x].toInt() and 255
            val b=raster.gray[(i+1)*w+x].toInt() and 255
            data[y*w+x]=(a*(1-t)+b*t).toInt().toByte()
        }
    }
    val rawSlope=slope*(raster.rawHeight.toFloat()/h)/(raster.rawWidth.toFloat()/w)
    return DocumentDeskew(raster.copy(gray=data),rawSlope)
}

fun reconstructedSpatialDocument(layer:AtomLayer,raster:DocumentRaster):SpatialDocument? {
    val deskew=if(layer.transform?.rotationDegrees in listOf(null,0))deskewDocument(raster) else DocumentDeskew(raster,0f)
    val aligned=if(deskew.rawSlope==0f)layer else AtomLayer(layer.atoms.map { atom ->
        val b=atom.box
        val shift=deskew.rawSlope*(b.centerX-raster.rawWidth/2f)
        atom.copy(box=Box(b.left,b.top-shift,b.right,b.bottom-shift))
    },transform=layer.transform,incomplete=layer.incomplete,turn=layer.turn)
    val rules=recoverDocumentRules(deskew.raster)
    val tightened=tightenTextInk(aligned,deskew.raster,rules)
    val page=spatialDocument(tightened,raster.rawWidth,raster.rawHeight,rules) ?: return null
    return page.copy(cells=page.cells.map { cell ->
        if(cell.text.isBlank())cell else {
            val lines=cell.text.lines()
            val longest=lines.maxOf { line -> line.sumOf { ch ->
                when { ch.isWhitespace()->0.30; ch in "ilI|.,:;!1'"->0.30; ch in "MWЖШЩЮФ"->0.80; else->0.56 }
            } }.coerceAtLeast(1.0)
            val widthPt=cell.box.width*595f/page.width
            val heightPt=cell.box.height*595f/page.width
            val fit=minOf((widthPt-1.5)/longest,(heightPt-1.0)/(lines.size*1.15)).toInt().coerceAtLeast(6)
            cell.copy(fontPt=minOf(cell.fontPt,fit,16))
        }
    })
}

/** OCR word rectangles can include entire text lines or nearby ruling pixels. Tighten the
 * vertical span using observed ink, excluding ruled edges. Text and confidence stay unchanged. */
private fun tightenTextInk(layer:AtomLayer,raster:DocumentRaster,rules:List<PageRule>):AtomLayer {
    val w=raster.width;val h=raster.height
    val sx=raster.rawWidth.toFloat()/w;val sy=raster.rawHeight.toFloat()/h
    val horizontal=rules.filter{it.horizontal}
    val vertical=rules.filter{!it.horizontal}
    val atoms=layer.atoms.map { atom ->
        val b=atom.box
        val x0=kotlin.math.floor(b.left/sx).toInt().coerceIn(0,w-1)
        val x1=kotlin.math.ceil(b.right/sx).toInt().coerceIn(x0+1,w)
        val y0=kotlin.math.floor(b.top/sy).toInt().coerceIn(0,h-1)
        val y1=kotlin.math.ceil(b.bottom/sy).toInt().coerceIn(y0+1,h)
        if(x1-x0<3 || y1-y0<5 || (x1-x0).toLong()*(y1-y0)>100_000)atom else {
            val histogram=IntArray(256)
            for(y in y0 until y1)for(x in x0 until x1)histogram[raster.gray[y*w+x].toInt() and 255]++
            var sum=0;var median=255
            for(i in histogram.indices){sum+=histogram[i];if(sum>=(x1-x0)*(y1-y0)/2){median=i;break}}
            val threshold=(median-24).coerceIn(45,180)
            val xs=BooleanArray(x1-x0){i -> vertical.none { rule ->
                abs(rule.at-(x0+i)*sx)<=sx*1.5f && rule.from<=b.top && rule.to>=b.bottom }
            }
            val counts=IntArray(y1-y0)
            for(y in y0 until y1) {
                if(horizontal.any { rule -> abs(rule.at-y*sy)<=sy*1.5f && rule.from<=b.left && rule.to>=b.right })continue
                for(x in x0 until x1)if(xs[x-x0] && (raster.gray[y*w+x].toInt() and 255)<threshold)counts[y-y0]++
            }
            val minimum=maxOf(1,(x1-x0)/18)
            var start=-1;var last=-1;var mass=0;var bestMass=0;var bestStart=-1;var bestEnd=-1
            fun finish(){
                if(start>=0 && last-start+1>=3 && mass>bestMass){bestMass=mass;bestStart=start;bestEnd=last+1}
                start=-1;last=-1;mass=0
            }
            for(i in counts.indices){
                if(counts[i]>=minimum){if(start<0)start=i;last=i;mass+=counts[i]}
                else if(start>=0 && i-last>2)finish()
            }
            finish()
            if(bestStart<0 || bestEnd-bestStart>=(y1-y0)*0.93 || bestMass<maxOf(4,(x1-x0)/4))atom
            else atom.copy(box=Box(b.left,maxOf(b.top,(y0+bestStart)*sy),b.right,minOf(b.bottom,(y0+bestEnd)*sy)))
        }
    }
    return AtomLayer(atoms,transform=layer.transform,incomplete=layer.incomplete,turn=layer.turn)
}
