package com.point.core.flow

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.test.runTest
import java.io.File
import java.util.zip.ZipFile

class OriginalGraphicsTest {
    private val source=OriginalPage(byteArrayOf(1,2,3),"png",1000,1400)
    @Test fun overlappingGraphicPartsAreMergedAndRemainBounded(){
        val regions=originalGraphicRegions(listOf(Box(100f,400f,300f,550f),Box(105f,500f,295f,680f),
            Box(600f,50f,900f,100f)),1000f,1400f)
        assertEquals(2,regions.size)
        assertEquals(Box(100f,400f,300f,680f),regions.last().box)
        val rect=graphicSourceRect(regions.last(),source)!!
        assertTrue(rect.box.left<100f&&rect.box.bottom>680f)
        assertTrue(rect.left+rect.right<100000)
    }
    @Test fun graphicCrossingOwnershipBoundaryIsNotDiscarded(){
        val band=VisionBand(1,Box(0f,0f,1000f,600f),Box(0f,0f,1000f,500f))
        val reply="""{"complete":true,"lines":[{"kind":"graphic","box":[100,850,400,1000],"text":""}]}"""
        assertEquals("graphic",parseVisionBand(reply,band)!!.lines.single().kind)
    }
    @Test fun nativeOfficeReferenceUsesOriginalBytesAndSeparateGraphicsOnly()=runTest {
        val page=SpatialDocument(1000f,1400f,listOf(SpatialCell(Box(40f,40f,200f,90f),"001",10,false,false)),0,
            listOf(OriginalGraphicRegion(Box(100f,400f,300f,680f))))
        val xlsx=OoxmlSpreadsheetWriter(FileBackedStore).write(SheetPlan(listOf(listOf("001")),emptySet(),original=source,spatial=page))
        ZipFile(File(xlsx.value)).use{zip->
            fun part(name:String)=zip.getInputStream(zip.getEntry(name)).readBytes()
            val graph=part("xl/drawings/drawing3.xml").decodeToString()
            assertTrue(graph.contains("<a:srcRect"))
            assertTrue(part("xl/drawings/_rels/drawing3.xml.rels").decodeToString().contains("../media/original.png"))
            assertTrue(source.bytes.contentEquals(part("xl/media/original.png")))
            assertFalse(part("xl/drawings/drawing2.xml").decodeToString().contains("<xdr:pic>"))
            val parser=javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            listOf("[Content_Types].xml","xl/workbook.xml","xl/_rels/workbook.xml.rels","xl/worksheets/sheet7.xml",
                "xl/worksheets/_rels/sheet7.xml.rels","xl/drawings/drawing3.xml","xl/drawings/_rels/drawing3.xml.rels").forEach{
                parser.parse(part(it).inputStream())
            }
        }
        val cropper=object:EvidenceCropper{override suspend fun crop(evidence:CropEvidence):EvidenceImage?=null}
        val docx=OoxmlDocxWriter(FileBackedStore,cropper).writeSpatial(page,source,emptyList())
        ZipFile(File(docx.value)).use{zip->
            val xml=zip.getInputStream(zip.getEntry("word/document.xml")).readBytes().decodeToString()
            assertTrue(xml.contains("<a:srcRect"))
            assertFalse(xml.substringBefore("""<w:br w:type="page"/>""").contains("<w:drawing>"))
            assertTrue(source.bytes.contentEquals(zip.getInputStream(zip.getEntry("word/media/evidence-1.png")).readBytes()))
            javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.byteInputStream())
        }
    }
}
