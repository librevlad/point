package com.point.core.flow

import java.io.File
import javax.imageio.ImageIO
import java.awt.image.BufferedImage
import kotlinx.coroutines.runBlocking

/** Local acceptance only. No source documents or transcription fixtures belong in CI. */
fun main(args:Array<String>)=runBlocking {
    require(args.size>=3)
    val src=File(args[1]);val image=ImageIO.read(src);val w=image.width;val h=image.height
    val gray=ByteArray(w*h);val colored=ByteArray(w*h)
    for(y in 0 until h)for(x in 0 until w){
        val p=image.getRGB(x,y);val r=p shr 16 and 255;val g=p shr 8 and 255;val b=p and 255
        val v=(77*r+150*g+29*b) shr 8;gray[y*w+x]=v.toByte();val c=maxOf(r,g,b)-minOf(r,g,b)
        if(c>22&&c>v*0.095&&v<235)colored[y*w+x]=1
    }
    val raster=DocumentRaster(w,h,w,h,gray)
    if(args[0].startsWith("prepare")){
        val proxy=printProxy(PrintRaster(raster,colored),args[0]!="prepare-contrast")
        val result=BufferedImage(w,h,BufferedImage.TYPE_BYTE_GRAY)
        result.raster.setDataElements(0,0,w,h,proxy.gray)
        ImageIO.write(result,"png",File(args[2]));return@runBlocking
    }
    fun read(path:String)=AtomLayer(File(path).readLines().drop(1).mapIndexedNotNull{i,line->
        val f=line.split('\t',limit=12)
        if(f.size!=12||f[0]!="5"||f[11].isBlank())return@mapIndexedNotNull null
        val x=f[6].toFloat();val y=f[7].toFloat()
        Atom("w$i",f[11],Box(x,y,x+f[8].toFloat(),y+f[9].toFloat()),(f[10].toFloat()/100).coerceIn(0f,1f))
    })
    val raw=read(args[2]);val clean=read(args[3])
    val checked=verifyPrintedReadings(raw,listOf(clean)+args.drop(5).map(::read))
    val layer=checked.layer
    val spatial=reconstructedSpatialDocument(layer,raster)
    val rows=layer.lines().map{line->line.map{it.text}}
    val original=originalPage(src.absolutePath)?:error("unsupported original")
    val ref=OoxmlSpreadsheetWriter(FileBackedStore).write(SheetPlan(rows,emptySet(),original=original,spatial=spatial,
        printReview=checked.review,printChecked=true))
    File(ref.value).copyTo(File(args[4]),overwrite=true)
    println("raw="+raw.atoms.size+" clean="+clean.atoms.size+" admitted="+layer.atoms.size+" review="+checked.review.size)
}
