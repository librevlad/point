package com.point.core.flow

import org.junit.Assert.*
import org.junit.Test

class PrintTextGateTest {
    @Test fun proxyRemovesColoredMarksAndLongRulesButRetainsText() {
        val w=160;val h=160
        val gray=ByteArray(w*h){240.toByte()}
        val color=ByteArray(w*h)
        for(x in 10..145)gray[25*w+x]=15
        for(y in 40..54)for(x in 25..29)gray[y*w+x]=20
        gray[60*w+70]=35;color[60*w+70]=1
        val clean=printProxy(PrintRaster(DocumentRaster(w,h,w,h,gray),color)).gray
        assertEquals(255,clean[25*w+80].toInt() and 255)
        assertEquals(255,clean[60*w+70].toInt() and 255)
        assertTrue((clean[45*w+27].toInt() and 255)<80)
        assertEquals(15,gray[25*w+80].toInt())
    }
    @Test fun admitOnlyMatchingWordsAtSameLocation() {
        val a=Box(10f,10f,90f,24f)
        val b=Box(10f,40f,90f,54f)
        val c=Box(100f,40f,160f,54f)
        val raw=AtomLayer(listOf(Atom("a","Header",a,0.93f),Atom("b","123",b,0.94f),Atom("c","||",c,0.99f)))
        val clean=AtomLayer(listOf(Atom("x","Header",a,0.87f),Atom("y","124",b,0.99f),Atom("z","123",c,0.95f)))
        val checked=verifyPrintedReading(raw,clean)
        assertEquals(listOf("Header"),checked.layer.atoms.map{it.text})
        assertTrue(checked.review.any{it.text=="123"})
        assertTrue(checked.review.any{it.text=="||"})
        assertTrue(verifyPrintedReading(raw,null).layer.atoms.isEmpty())
    }
    @Test fun twoCleanReadingsCanRecoverMissingWordWithoutRawVote() {
        val b=Box(10f,10f,90f,24f)
        val raw=AtomLayer(emptyList())
        val a=AtomLayer(listOf(Atom("a","001",b,0.96f)))
        val c=AtomLayer(listOf(Atom("b","001",b,0.88f)))
        assertEquals(listOf("001"),verifyPrintedReadings(raw,listOf(a,c)).layer.atoms.map{it.text})
        assertTrue(verifyPrintedReadings(raw,listOf(a)).layer.atoms.isEmpty())
    }
    @Test fun onePassCannotVoteTwiceAndConflictingNumbersAreNotPromoted() {
        val b=Box(10f,10f,90f,24f)
        val raw=AtomLayer(listOf(Atom("a","123",b,0.99f)))
        val one=AtomLayer(listOf(Atom("b","124",b,0.99f),Atom("c","124",b,0.98f)))
        assertTrue(verifyPrintedReading(raw,one).layer.atoms.isEmpty())
    }
}
