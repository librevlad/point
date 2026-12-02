package com.point.core.flow

import org.junit.Assert.*
import org.junit.Test

class VisionPageReadingTest {
    private val band=VisionBand(1,Box(0f,0f,1000f,1000f),Box(0f,0f,1000f,1000f))
    private val line=VisionLine(Box(10f,20f,200f,60f),"001", "print")
    @Test fun bandsOwnTheEntirePageWithoutOcr() {
        val bands=visionBands(900,1280)
        assertEquals(0f,bands.first().core.top,0f)
        assertEquals(1280f,bands.last().core.bottom,0f)
        assertTrue(bands.zipWithNext().all{(a,b)->a.core.bottom==b.core.top&&a.crop.bottom>b.crop.top})
    }
    @Test fun strictParserRejectsBadGeometryAndFabricatedGraphicText() {
        val good="""{"complete":true,"lines":[{"kind":"print","box":[10,20,200,60],"text":"001"}]}"""
        assertEquals(listOf(line),parseVisionBand(good,band)!!.lines)
        assertNull(parseVisionBand(good.replace("200,60","1200,60"),band))
        assertNull(parseVisionBand(good.replace("print","graphic"),band))
        assertNull(parseVisionBand(good.replace("true","\"true\""),band))
    }
    @Test fun rawOcrIsNeverPromotedIntoModelReplica() {
        val raw=AtomLayer(listOf(Atom("a","Garbage",Box(300f,300f,500f,350f),0.99f)))
        val result=mergeVisionBands(listOf(band),mapOf(1 to listOf(VisionBandAnswer(listOf(line),true,"first"))),raw,1)
        assertEquals(listOf("001"),result.layer.atoms.map{it.text})
        assertEquals(0,result.corroborated)
        assertTrue(result.review.any{it.reason=="model-single-reading"})
    }
    @Test fun sameServiceDoesNotConfirmAndConflictingDigitsAreQuarantined() {
        val first=VisionBandAnswer(listOf(line),true,"first")
        val same=mergeVisionBands(listOf(band),mapOf(1 to listOf(first,first)),null,2)
        assertEquals(0,same.corroborated)
        val good=mergeVisionBands(listOf(band),mapOf(1 to listOf(first,first.copy(service="second"))),null,2)
        assertEquals(1,good.corroborated)
        val conflict=first.copy(lines=listOf(line.copy(text="007")),service="second")
        val bad=mergeVisionBands(listOf(band),mapOf(1 to listOf(first,conflict)),null,2)
        assertTrue(bad.layer.atoms.isEmpty())
        assertEquals(setOf("001","007"),bad.review.map{it.text}.toSet())
    }
    @Test fun missingBandAndGraphicAreNotPretendedToBeText() {
        val b=band.copy(number=2)
        val mark=VisionLine(Box(10f,100f,200f,200f),"","graphic")
        val result=mergeVisionBands(listOf(band,b),mapOf(1 to listOf(VisionBandAnswer(listOf(line,mark),true,"first"))),null,1)
        assertEquals(1,result.read)
        assertEquals(2,result.total)
        assertTrue(result.review.any{it.reason=="model-region-unread"})
        assertEquals(1,result.layer.atoms.size)
    }

    @Test fun sourceTextOverlappingLargeSealIsNotAutomaticallyErased() {
        val seal=VisionLine(Box(0f,0f,300f,300f),"","graphic")
        val reply=VisionBandAnswer(listOf(line,seal),true,"first")
        val result=mergeVisionBands(listOf(band),mapOf(1 to listOf(reply)),null,1)
        assertEquals(listOf("001"),result.layer.atoms.map{it.text})
    }

    @Test fun printedDashIsKeptButLongRulingNoiseIsNotText(){
        val compact="""{"complete":true,"lines":[{"kind":"print","box":[20,20,35,40],"text":"-"}]}"""
        assertEquals("-",parseVisionBand(compact,band)!!.lines.single().text)
        val long=compact.replace("35,40","900,40")
        assertEquals("unread",parseVisionBand(long,band)!!.lines.single().kind)
        val noise=compact.replace("\"-\"","\"-----\"")
        assertEquals("unread",parseVisionBand(noise,band)!!.lines.single().kind)
    }
}
