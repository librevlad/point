package com.point.core.flow

import com.point.core.model.*
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipFile
import javax.imageio.ImageIO
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class VisionExcelIntegrationTest {
    @Test fun modelFirstActionExportsReadingsAndQuarantinesConflictWithoutOcr()=runTest {
        val source=FileBackedStore.newScratchFile("png")
        val image=BufferedImage(400,300,BufferedImage.TYPE_INT_RGB)
        val graphics=image.createGraphics()
        try {
            graphics.color=java.awt.Color.WHITE;graphics.fillRect(0,0,400,300)
            graphics.color=java.awt.Color.BLACK;graphics.drawString("001",40,40)
        }finally{graphics.dispose()}
        ImageIO.write(image,"png",File(source.value))
        val input=PointObject("fixture","image/png",source,ObjectState(ObjectKind.IMAGE))
        val seen=mutableListOf<Pair<String,String>>()
        fun client(id:String)=object:LlmClient {
            override val serviceId=id
            override val strongVision=true
            override suspend fun run(obj:PointObject,prompt:String):ResultObject{
                assertEquals(VISION_REGION_PROMPT,prompt)
                assertTrue(File(obj.uri.value).isFile)
                assertNotNull(ImageIO.read(File(obj.uri.value)))
                seen+=id to obj.id
                val number=obj.id.substringAfterLast("-")
                val text=if(number=="2"&&id=="other")"007" else "001"
                val ref=FileBackedStore.newScratchFile("json")
                File(ref.value).writeText("""{"complete":true,"lines":[{"kind":"print","box":[100,350,350,500],"text":"$text"}]}""")
                return ResultObject(ObjectKind.TEXT,"application/json",ref)
            }
        }
        val crop=object:EvidenceCropper {
            override suspend fun crop(evidence:CropEvidence):EvidenceImage {
                val b=evidence.region
                val cut=image.getSubimage(b.left.toInt(),b.top.toInt(),b.width.toInt(),b.height.toInt())
                val bytes=ByteArrayOutputStream().also{ImageIO.write(cut,"png",it)}.toByteArray()
                return EvidenceImage(bytes,cut.width,cut.height,"png")
            }
        }
        val raster=DocumentRasterReader{DocumentRaster(400,300,400,300,ByteArray(400*300){255.toByte()})}
        val providers=listOf(client("first"),client("other"))
        val action=ExcelRealizer(providers,OoxmlSpreadsheetWriter(FileBackedStore),crop,FileBackedStore,testKnowledge(),raster)
        val result=action.perform(input,null)
        assertTrue(result.toString(),result is ActionResult.Success)
        val output=(result as ActionResult.Success).result
        assertEquals("vision-regions",output.metadata["document.reading"])
        assertEquals("3/3",output.metadata["document.vision.regions"])
        assertEquals("2",output.metadata["document.vision.corroborated"])
        assertEquals(6,seen.size)
        assertTrue(seen.take(3).all{it.first=="first"})
        ZipFile(File(output.uri.value)).use { zip ->
            fun part(name:String)=zip.getInputStream(zip.getEntry(name)).readBytes()
            val drawing=part("xl/drawings/drawing2.xml").decodeToString()
            assertTrue(drawing.contains(">001<"))
            assertFalse(drawing.contains(">007<"))
            assertTrue(part("xl/worksheets/sheet6.xml").decodeToString().contains("007"))
            assertTrue(File(source.value).readBytes().contentEquals(part("xl/media/original.png")))
        }
        val privateAction=ExcelRealizer(providers,OoxmlSpreadsheetWriter(FileBackedStore),crop,FileBackedStore,
            testKnowledge(),rasterReader=raster,cloudPrivacy=privacyAt(PrivacyLevel.DEVICE_ONLY))
        assertTrue(privateAction.perform(input,null) is ActionResult.Failure)
        assertEquals(6,seen.size)

        seen.clear()
        val recognizer=object:TextRecognizer{
            override suspend fun recognize(obj:PointObject):String=error("OCR must not feed model-first Word")
        }
        val wordAction=WordPlusRealizer(providers.first(),testKnowledge(),OoxmlDocxWriter(FileBackedStore,crop),recognizer,
            VisionOfficeReader(providers,raster,crop,FileBackedStore,testKnowledge()))
        val word=wordAction.perform(input,null)
        assertTrue(word.toString(),word is ActionResult.Success)
        val wordOutput=(word as ActionResult.Success).result
        assertEquals("vision-regions",wordOutput.metadata["document.reading"])
        assertEquals(6,seen.size)
        ZipFile(File(wordOutput.uri.value)).use{zip->
            fun part(name:String)=zip.getInputStream(zip.getEntry(name)).readBytes()
            val xml=part("word/document.xml").decodeToString()
            assertTrue(xml.contains("<w:tbl>"))
            val main=xml.substringBefore("""<w:br w:type="page"/>""")
            assertTrue(main.contains(">001<"))
            assertFalse(main.contains(">007<"))
            assertTrue(xml.contains("007"))
            assertTrue(File(source.value).readBytes().contentEquals(part("word/media/evidence-1.png")))
            javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.byteInputStream())
        }
    }
}
