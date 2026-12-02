package com.point.checks

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class UkrainianOcrAssetsTest {
    @Test fun upstreamModelIsComplete() {
        val dir = File(repo, "data/src/main/assets/tessdata/ukr-parts")
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update("blob 3825102\u0000".toByteArray(Charsets.UTF_8))
        var size = 0L
        repeat(8) { index ->
            val bytes = File(dir, "part-" + index).readBytes()
            size += bytes.size
            digest.update(bytes)
        }
        assertEquals(3825102L, size)
        assertEquals("d02cf90b2911a3da66dac6ae380bcefb18dd7663",
            digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
    }
}
