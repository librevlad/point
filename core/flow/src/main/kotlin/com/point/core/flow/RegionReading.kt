package com.point.core.flow

import kotlin.math.abs

/** A bounded second local reading pass. Only the observed closed cells are cropped;
 * their pixels, and not a guessed transcription, determine the new word boxes. */
data class RegionTile(val region:Box,val imageBox:Box,val old:List<Atom>,val sourcePixels:Box)
data class RegionMontage(val raster:DocumentRaster,val regions:List<RegionTile>,val slope:Float,val sourceWidth:Int)
fun interface RegionMontageEncoder {
    fun write(raster:DocumentRaster,path:String):Boolean
}

fun regionMontage(layer:AtomLayer,raster:DocumentRaster):RegionMontage? {
    if (layer.transform?.rotationDegrees !in listOf(null,0) ||
        raster.width !in 32..4096 || raster.height !in 32..4096 ||
        raster.gray.size!=raster.width*raster.height) return null
    val desk=deskewDocument(raster)
    val faces=ruledCells(raster.rawWidth.toFloat(),raster.rawHeight.toFloat(),recoverDocumentRules(desk.raster))
    if(faces.isEmpty())return null
    val sx=raster.rawWidth.toFloat()/raster.width;val sy=raster.rawHeight.toFloat()/raster.height
    if(sx<=0 || sy<=0)return null
    val assigned=Array(faces.size){mutableListOf<Atom>()}
    for(a in layer.atoms) {
        val x=a.box.centerX;val y=a.box.centerY-desk.rawSlope*(x-raster.rawWidth/2f)
        val i=faces.indexOfFirst{it.contains(x,y)}
        if(i>=0)assigned[i]+=a
    }
    data class Crop(val box:Box,val old:List<Atom>,val left:Int,val top:Int,val right:Int,val bottom:Int,val factor:Int)
    val crops=faces.indices.mapNotNull { i ->
        val b=faces[i];val old=assigned[i]
        if(old.isNotEmpty() && readingScore(old)>=0.85f)return@mapNotNull null
        val l=(b.left/sx).toInt()+2;val t=(b.top/sy).toInt()+2
        val r=(b.right/sx).toInt()-2;val end=(b.bottom/sy).toInt()-2
        if(l<0 || t<0 || r>raster.width || end>raster.height || r-l<4 || end-t<4)return@mapNotNull null
        val factor=if(r-l<=480 && end-t<=200)3 else if(r-l<=850 && end-t<=280)2 else 1
        Crop(b,old,l,t,r,end,factor)
    }.sortedBy { readingScore(it.old) }.take(96)
    if(crops.isEmpty())return null
    val width=(crops.maxOf{(it.right-it.left)*it.factor}+32).coerceAtMost(2048)
    val tiles=mutableListOf<RegionTile>()
    val chunks=mutableListOf<Pair<Crop,Box>>()
    var x=16;var y=16;var rowHeight=0
    for(c in crops){
        val w=(c.right-c.left)*c.factor;val h=(c.bottom-c.top)*c.factor
        if(w+32>width || h>1800)continue
        if(x+w+16>width){x=16;y+=rowHeight+32;rowHeight=0}
        if((y+h+16).toLong()*width>5_000_000 || y+h+16>4096)continue
        val box=Box(x.toFloat(),y.toFloat(),(x+w).toFloat(),(y+h).toFloat())
        tiles+=RegionTile(c.box,box,c.old,Box(c.left*sx,c.top*sy,c.right*sx,c.bottom*sy))
        chunks+=c to box
        x+=w+32;rowHeight=maxOf(rowHeight,h)
    }
    if(tiles.isEmpty())return null
    val height=y+rowHeight+16
    val gray=ByteArray(width*height){255.toByte()}
    for((c,b) in chunks) {
        val hist=IntArray(256)
        for(yy in c.top until c.bottom)for(xx in c.left until c.right)
            hist[desk.raster.gray[yy*raster.width+xx].toInt() and 255]++
        val size=(c.right-c.left)*(c.bottom-c.top)
        fun percentile(p:Float):Int {
            var n=0
            for(i in hist.indices){n+=hist[i];if(n>=size*p)return i}
            return 255
        }
        val low=percentile(0.03f);val high=maxOf(low+30,percentile(0.85f))
        for(dy in 0 until b.height.toInt())for(dx in 0 until b.width.toInt()){
            val v=desk.raster.gray[(c.top+dy/c.factor)*raster.width+c.left+dx/c.factor].toInt() and 255
            gray[(b.top.toInt()+dy)*width+b.left.toInt()+dx]=((v-low)*255/(high-low)).coerceIn(0,255).toByte()
        }
    }
    return RegionMontage(DocumentRaster(width,height,width,height,gray),tiles,desk.rawSlope,raster.rawWidth)
}

internal fun readingScore(words:List<Atom>):Float {
    val count=words.sumOf{it.text.length}.coerceAtLeast(1)
    return words.sumOf{(it.confidence.coerceIn(0f,1f)*it.text.length).toDouble()}.toFloat()/count
}

/** A higher recognizer confidence is not proof of a correct reading. Retain uncertain
 * readings as such; never replace a whole cell with a blank or substantially shorter answer. */
fun reconcileRegionReading(original:AtomLayer,montage:RegionMontage,read:AtomLayer):AtomLayer {
    val replaced=HashSet<String>()
    val additions=mutableListOf<Atom>()
    for((index,tile) in montage.regions.withIndex()){
        val words=read.atoms.filter { it.text.isNotBlank() && tile.imageBox.contains(it.box.centerX,it.box.centerY) }
        val old=tile.old
        val oldChars=old.sumOf{it.text.length}
        val score=readingScore(words)
        if(words.isEmpty() || score<maxOf(if(old.isEmpty())0.85f else 0.48f,readingScore(old)+0.06f) ||
            words.sumOf{it.text.length}<oldChars*0.65f)continue
        fun x(v:Float)=tile.sourcePixels.left+(v-tile.imageBox.left)*tile.sourcePixels.width/tile.imageBox.width
        fun y(v:Float)=tile.sourcePixels.top+(v-tile.imageBox.top)*tile.sourcePixels.height/tile.imageBox.height
        val mapped=words.mapIndexedNotNull { i,a ->
            val b=a.box;val l=x(b.left);val r=x(b.right);val shift=montage.slope*((l+r)/2f-montage.sourceWidth/2f)
            val t=y(b.top)+shift;val bottom=y(b.bottom)+shift
            if(!listOf(l,r,t,bottom).all{it.isFinite()} || r<=l || bottom<=t)null
            else a.copy(id="region-$index-$i",box=Box(l,t,r,bottom),confidence=minOf(a.confidence,0.74f),page=old.firstOrNull()?.page ?: 0)
        }
        if(mapped.size!=words.size)continue
        replaced+=old.map{it.id}
        additions+=mapped
    }
    if(additions.isEmpty())return original
    return AtomLayer(original.atoms.filterNot{it.id in replaced}+additions,
        transform=original.transform,incomplete=original.incomplete,turn=original.turn)
}
