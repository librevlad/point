package com.point.core.flow

import org.junit.Assert.*
import org.junit.Test

class NativeReplicaGridTest {
    private fun cell(l:Float,t:Float,r:Float,b:Float,text:String)=SpatialCell(Box(l,t,r,b),text,10,true,false)
    @Test fun wordGridUsesNativeVerticalAndHorizontalMergesAndKeepsText(){
        val page=SpatialDocument(200f,200f,listOf(cell(10f,10f,90f,70f,"A"),
            cell(90f,10f,190f,40f,"B"),cell(90f,40f,140f,70f,"C"),
            cell(140f,40f,190f,70f,"001")),4)
        val grid=nativeReplicaGrid(page)!!
        assertTrue(grid.entries.any{it.endR>it.r})
        assertTrue(grid.entries.any{it.endC>it.c})
        assertTrue(grid.recovery.isEmpty())
        val xml=SpatialWordXml.table(page)!!
        assertTrue(xml.contains("w:vMerge"))
        assertTrue(xml.contains("w:gridSpan"))
        assertTrue(xml.contains(">001<"))
        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(
            ("<w:root xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"+xml+"</w:root>").byteInputStream())
        val plan=spatialDataPlan(page)
        assertEquals(1,plan.tables.size)
        assertEquals(setOf("A","B","C","001"),plan.rows.flatten().filter{it.isNotBlank()}.toSet())
    }
    @Test fun separateTablesStaySeparate(){
        val page=SpatialDocument(200f,200f,listOf(cell(10f,10f,90f,40f,"A"),
            cell(90f,10f,190f,40f,"B"),cell(10f,80f,90f,110f,"C"),
            cell(90f,80f,190f,110f,"D")),4)
        val plan=spatialDataPlan(page)
        assertEquals(2,plan.tables.size)
        assertEquals(listOf("A","B"),plan.rows.first())
        assertEquals(listOf("C","D"),plan.rows.last())
    }
    @Test fun modelLinesDoNotGetJoinedAcrossTableBoundaries(){
        val a=Atom("a","Left",Box(10f,20f,90f,32f),reader="vision-region")
        val b=Atom("b","Right",Box(110f,20f,190f,32f),reader="vision-region")
        val page=spatialDocument(AtomLayer(listOf(a,b)),200,200)!!
        assertEquals(setOf("Left","Right"),page.cells.map{it.text}.toSet())
    }
    @Test fun overlappingTextCannotDisappearFromNativeWord(){
        val a=cell(10f,10f,100f,50f,"A")
        val b=cell(20f,20f,90f,40f,"B").copy(border=false)
        val page=SpatialDocument(200f,200f,listOf(a,b),1)
        assertEquals(listOf("B"),nativeReplicaGrid(page)!!.recovery.map{it.text})
        assertNotNull(SpatialWordXml.table(page))
        assertTrue(SpatialWordXml.table(page)!!.contains(">A<"))
    }
    @Test fun centerAndRightAlignmentAreMeasured(){
        val c=cell(0f,0f,100f,30f,"001")
        assertEquals("center",measuredAlignment(c.copy(textLines=listOf(SpatialTextLine(Box(35f,10f,65f,20f),"001",10)))))
        assertEquals("right",measuredAlignment(c.copy(textLines=listOf(SpatialTextLine(Box(65f,10f,95f,20f),"001",10)))))
    }
}
