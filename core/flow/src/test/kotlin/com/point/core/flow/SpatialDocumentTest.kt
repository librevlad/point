package com.point.core.flow

import org.junit.Assert.*
import org.junit.Test

class SpatialDocumentTest {
    @Test fun `closed ruled faces keep empty cells and horizontal merge`() {
        val rules=listOf(PageRule(true,20f,20f,180f),PageRule(true,60f,20f,180f),PageRule(true,100f,20f,180f),
            PageRule(false,20f,20f,100f),PageRule(false,180f,20f,100f),PageRule(false,100f,60f,100f))
        val layer=AtomLayer(listOf(Atom("a","Header",Box(35f,30f,75f,44f)),Atom("b","001",Box(30f,70f,50f,84f))))
        val result=spatialDocument(layer,200,220,rules)!!
        assertEquals(3,result.detectedCells)
        assertEquals(1,result.cells.count { it.border && it.text.isEmpty() })
        assertTrue(result.cells.any { it.text=="Header" && it.box.width==160f })
        val xml=SpatialSheetXml.sheet(result)
        assertTrue(xml.contains("mergeCell"))
        assertTrue(xml.contains(">001<"))
        assertTrue(xml.contains("showGridLines=\"0\""))
        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.byteInputStream())
    }
    @Test fun `raster rules detected on public synthetic grid`() {
        val w=300;val h=300
        val data=ByteArray(w*h){255.toByte()}
        for(x in 20..280) for(y in listOf(30,100,170)) data[y*w+x]=0
        for(y in 30..170) for(x in listOf(20,150,280)) data[y*w+x]=0
        val lines=documentRules(DocumentRaster(w,h,w,h,data))
        assertTrue(lines.any{it.horizontal})
        assertTrue(lines.any{!it.horizontal})
        assertEquals(4,ruledCells(w.toFloat(),h.toFloat(),lines).size)
    }
    @Test fun `open rules do not invent table and all words remain`() {
        val layer=AtomLayer(listOf(Atom("a","A",Box(15f,20f,35f,35f)),Atom("b","B",Box(150f,90f,175f,105f))))
        val page=spatialDocument(layer,200,220,listOf(PageRule(true,50f,20f,180f)))!!
        assertEquals(0,page.detectedCells)
        assertEquals(setOf("A","B"),page.cells.map{it.text}.toSet())
    }

    @Test fun `faint short columns are recovered between observed horizontal boundaries`() {
        val w=600; val h=800
        val gray=ByteArray(w*h){255.toByte()}
        for(x in 20..580) for(y in listOf(100,120,140)) gray[y*w+x]=0
        for(y in 100..140) for(x in listOf(20,580)) gray[y*w+x]=0
        for(y in 101..139) for(x in listOf(80,240,360)) gray[y*w+x]=175.toByte()
        val rules=recoverDocumentRules(DocumentRaster(w,h,w,h,gray))
        assertEquals(8,ruledCells(w.toFloat(),h.toFloat(),rules).size)
    }

    @Test fun `oversized OCR rectangle is tightened to visible ink without changing the word`() {
        val w=600; val h=800
        val gray=ByteArray(w*h){255.toByte()}
        for(y in 115..123) for(x in 50..110) if(x%8<4) gray[y*w+x]=0
        val atoms=AtomLayer(listOf(Atom("a","Example",Box(48f,100f,115f,140f))))
        val result=reconstructedSpatialDocument(atoms,DocumentRaster(w,h,w,h,gray))!!
        assertEquals("Example",result.cells.single().text)
        assertTrue(result.cells.single().box.height<25f)
        assertTrue(result.cells.single().fontPt<=12)
    }

    @Test fun `absolute replica retains each native line and is independent of the cell grid`() {
        val a=Atom("a","Line A",Box(10f,20f,80f,32f))
        val b=Atom("b","Line B",Box(100f,55f,180f,68f))
        val page=spatialDocument(AtomLayer(listOf(a,b)),200,300)!!
        val drawing=PageReplicaDrawing.drawing(page)
        assertTrue(drawing.contains("absoluteAnchor"))
        assertTrue(drawing.contains("Line A"))
        assertTrue(drawing.contains("Line B"))
        assertTrue(drawing.contains("txBox=\"1\""))
        assertFalse(drawing.contains("<xdr:pic>"))
        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(drawing.byteInputStream())
        assertTrue(SpatialSheetXml.sheet(page).contains("showRowColHeaders=\"0\""))
    }

    @Test fun `region reread maps improved words without erasing other cells`() {
        val old=Atom("old","Ax",Box(10f,10f,30f,20f),confidence=0.2f)
        val other=Atom("other","Keep",Box(100f,100f,140f,112f))
        val region=RegionTile(Box(0f,0f,50f,30f),Box(10f,10f,110f,70f),listOf(old),Box(0f,0f,50f,30f))
        val montage=RegionMontage(DocumentRaster(120,80,120,80,ByteArray(9600)),listOf(region),0f,200)
        val read=AtomLayer(listOf(Atom("a","Ab",Box(30f,30f,70f,50f),confidence=0.95f)))
        val result=reconcileRegionReading(AtomLayer(listOf(old,other)),montage,read)
        assertEquals(setOf("Ab","Keep"),result.atoms.map{it.text}.toSet())
        assertEquals(Box(10f,10f,30f,20f),result.atoms.first{it.text=="Ab"}.box)
        assertTrue(result.atoms.first{it.text=="Ab"}.confidence<0.75f)
        val blank=reconcileRegionReading(AtomLayer(listOf(old,other)),montage,AtomLayer(emptyList()))
        assertEquals(2,blank.atoms.size)
    }

    @Test fun `replica rejects unknown addresses and unaddressed content`() {
        val layer=AtomLayer(listOf(Atom("a","Original",Box(10f,10f,80f,24f))))
        val literal=LayoutAnswer(listOf(BlockAnswer(BlockRole.NOTE,null,BlockContent.Text(CellAnswer.Literal("Invented")))))
        assertEquals(layer.atoms,groundedReplicaLayer(layer,listOf(literal)).atoms)
        val unknown=LayoutAnswer(listOf(BlockAnswer(BlockRole.NOTE,null,
            BlockContent.Text(CellAnswer.Ids(listOf("missing"))))))
        assertEquals(layer.atoms,groundedReplicaLayer(layer,listOf(unknown)).atoms)
    }
}
