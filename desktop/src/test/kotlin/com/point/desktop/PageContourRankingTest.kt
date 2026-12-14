package com.point.desktop

import com.point.vision.PageVision
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.awt.Color
import java.awt.Font
import java.awt.Polygon
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

class PageContourRankingTest {
    @Before fun openCv() { assertTrue("OpenCV unavailable", PcOpenCv.available) }

    private fun canvas(paint: java.awt.Graphics2D.() -> Unit) =
        BufferedImage(720, 960, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply { paint(); dispose() }
        }

    private fun contour(image: BufferedImage): Boolean =
        onFrame(image) { rgba, scratch -> PageVision.hasPageContour(rgba, scratch) }

    @Test fun documentOnTableHasContour() {
        val paper = canvas {
            color = Color(75, 65, 55)
            fillRect(0, 0, 720, 960)
            color = Color(244, 243, 240)
            fillPolygon(Polygon(intArrayOf(100, 635, 615, 80), intArrayOf(75, 100, 880, 860), 4))
            color = Color.BLACK
            font = Font(Font.SANS_SERIF, Font.PLAIN, 20)
            repeat(15) { drawString("Invoice and document text", 145, 180 + it * 39) }
        }
        assertTrue(contour(paper))
        val file = File.createTempFile("point-page-contour-", ".png")
        try {
            ImageIO.write(paper, "png", file)
            assertTrue(pcHasPageContour(file))
        } finally { file.delete() }
    }

    @Test fun chatScreenshotIsNotASheet() {
        val chat = canvas {
            color = Color(229, 237, 242)
            fillRect(0, 0, 720, 960)
            color = Color(22, 92, 155)
            fillRect(0, 0, 720, 72)
            font = Font(Font.SANS_SERIF, Font.PLAIN, 20)
            repeat(9) { n ->
                val x = if (n % 2 == 0) 30 else 270
                color = if (n % 2 == 0) Color.WHITE else Color(198, 230, 191)
                fillRoundRect(x, 100 + n * 88, 405, 66, 20, 20)
                color = Color(40, 50, 60)
                drawString("Message " + n, x + 16, 137 + n * 88)
            }
            color = Color.WHITE
            fillRect(0, 918, 720, 42)
        }
        assertFalse(contour(chat))
        val file = File.createTempFile("point-chat-contour-", ".png")
        try {
            ImageIO.write(chat, "png", file)
            assertFalse(pcHasPageContour(file))
        } finally { file.delete() }
    }
}
