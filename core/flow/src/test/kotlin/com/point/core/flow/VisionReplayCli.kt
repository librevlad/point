package com.point.core.flow

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking

/** Private model-reply replay. Uses the production parser, merger, geometry and XLSX writer.
 * The response directory is provided by the caller and never uploaded to CI. */
fun main(args:Array<String>)=runBlocking {
    require(args.size in 3..4){"usage: source.png reply-directory result.xlsx [result.docx]"}
    val source=File(args[0])
    val image=ImageIO.read(source)
    val w=image.width;val h=image.height
    require(w.toLong()*h<=12_000_000)
    val gray=ByteArray(w*h)
    for(y in 0 until h)for(x in 0 until w){
        val p=image.getRGB(x,y);gray[y*w+x]=(((p shr 16 and 255)*77+(p shr 8 and 255)*150+(p and 255)*29) shr 8).toByte()
    }
    val bands=visionBands(w,h)
    val dir=File(args[1])
    val replies=bands.associate { band ->
        band.number to listOf("first","second").mapNotNull{pass->
            val file=File(dir,"band-"+band.number+"-"+pass+".json")
            if(!file.isFile)null else parseVisionBand(file.readText(),band,pass)?:error("invalid reply "+file.name)
        }
    }
    val result=mergeVisionBands(bands,replies,null,replies.values.sumOf{it.size})
    val spatial=(reconstructedSpatialDocument(result.layer,DocumentRaster(w,h,w,h,gray))?:error("no coherent reading")).copy(graphics=result.graphics)
    val original=originalPage(source.absolutePath)?:error("unsupported original")
    val ref=OoxmlSpreadsheetWriter(FileBackedStore).write(spatialDataPlan(spatial).copy(original=original,
        spatial=spatial,printReview=result.review,printChecked=true,visionRead=true))
    File(ref.value).copyTo(File(args[2]),overwrite=true)
    if(args.size==4){
        val cropper=object:EvidenceCropper{
            override suspend fun crop(evidence:CropEvidence):EvidenceImage?=null
        }
        val word=OoxmlDocxWriter(FileBackedStore,cropper).writeSpatial(spatial,original,result.review)
        File(word.value).copyTo(File(args[3]),overwrite=true)
        val grid=nativeReplicaGrid(spatial)
        println("WORD grid="+grid?.columns+"x"+grid?.rows+" recovery="+grid?.recovery?.size)
    }
    println("VISION regions="+result.read+"/"+result.total+" lines="+result.layer.atoms.size+
        " corroborated="+result.corroborated+" review="+result.review.size)
}
