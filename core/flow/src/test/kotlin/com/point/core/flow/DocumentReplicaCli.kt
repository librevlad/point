package com.point.core.flow

import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking

/** Private acceptance runner: no networking, no fixed coordinates or fixture text.
 * External OCR supplies standard Tesseract TSV; actual Point geometry and writer do the rest. */
fun main(args:Array<String>) = runBlocking {
    require(args.size==3) { "usage: input.png ocr.tsv output.xlsx" }
    val file=File(args[0])
    val original=originalPage(file.absolutePath) ?: error("unsupported original")
    val image=ImageIO.read(file)
    val w=image.width;val h=image.height
    require(w.toLong()*h<=12_000_000)
    val gray=ByteArray(w*h)
    val row=IntArray(w)
    for(y in 0 until h) {
        image.getRGB(0,y,w,1,row,0,w)
        for(x in 0 until w){
            val p=row[x]
            gray[y*w+x]=(((p shr 16 and 255)*77+(p shr 8 and 255)*150+(p and 255)*29) shr 8).toByte()
        }
    }
    val atoms=File(args[1]).readLines().drop(1).mapIndexedNotNull { i,line ->
        val f=line.split('\t',limit=12)
        if(f.size!=12 || f[0]!="5" || f[11].isBlank()) return@mapIndexedNotNull null
        val x=f[6].toFloat();val y=f[7].toFloat()
        Atom("w$i",f[11],Box(x,y,x+f[8].toFloat(),y+f[9].toFloat()),(f[10].toFloat()/100).coerceIn(0f,1f))
    }
    val layer=AtomLayer(atoms)
    val rules=documentRules(DocumentRaster(w,h,w,h,gray))
    val spatial=spatialDocument(layer,w,h,rules) ?: error("no coherent geometry")
    val rows=layer.lines().map { it.map { word -> word.text } }
    val ref=OoxmlSpreadsheetWriter(FileBackedStore).write(SheetPlan(rows,emptySet(),original=original,spatial=spatial))
    File(ref.value).copyTo(File(args[2]),overwrite=true)
    println("POINT_REPLICA words=${atoms.size} rules=${rules.size} cells=${spatial.cells.size} ruled=${spatial.detectedCells} uncertain=${atoms.count { it.confidence<0.75f }}")
}
