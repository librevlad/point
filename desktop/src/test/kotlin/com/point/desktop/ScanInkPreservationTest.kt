package com.point.desktop

import com.point.vision.PageVision
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.opencv.core.*

class ScanInkPreservationTest {
    @Test fun `faint strokes and colored marks survive whitening`() {
        assumeTrue(PcOpenCv.available)
        val source = Mat(100,100,CvType.CV_8UC3,Scalar(240.0,240.0,240.0))
        val output = Mat(100,100,CvType.CV_8UC3,Scalar(255.0,255.0,255.0))
        val scratch = mutableListOf(source,output)
        try {
            source.put(50,50,byteArrayOf(155.toByte(),155.toByte(),155.toByte()))
            source.put(70,70,byteArrayOf(200.toByte(),60,60))
            PageVision.preserveObservedInk(source,output,scratch)
            assertTrue(output.get(50,50).contentEquals(source.get(50,50)))
            assertTrue(output.get(70,70).contentEquals(source.get(70,70)))
            assertTrue(output.get(0,0).all { it == 255.0 })
        } finally { scratch.forEach { it.release() } }
    }
}
