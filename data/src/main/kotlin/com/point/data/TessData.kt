package com.point.data

import android.content.Context
import android.util.Log
import java.io.File

internal object TessData {

    const val LANG = "ukr+rus+eng"

    private const val TAG = "PointOCR"
    private val MODELS = listOf("rus.traineddata", "eng.traineddata")

    @Synchronized
    fun ensure(context: Context): File {
        val base = File(context.filesDir, "tesseract")
        val tessdata = File(base, "tessdata").apply { mkdirs() }
        for (name in MODELS) {
            val out = File(tessdata, name)
            if (out.exists() && out.length() > 0) continue
            context.assets.open("tessdata/$name").use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
            Log.i(TAG, "copied model $name (${out.length()} bytes)")
        }
        ensureUkrainian(context, tessdata)
        return base
    }

    // Upstream tessdata_fast model, split only for repository upload.
    private fun ensureUkrainian(context: Context, dir: File) {
        val out = File(dir, "ukr.traineddata")
        val length = 3825102L
        val expected = "d02cf90b2911a3da66dac6ae380bcefb18dd7663"
        fun digest() = java.security.MessageDigest.getInstance("SHA-1").apply {
            update(("blob " + length + "\u0000").toByteArray(Charsets.UTF_8))
        }
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        if (out.length() == length) {
            val hash = digest()
            out.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    hash.update(buffer, 0, n)
                }
            }
            if (hex(hash.digest()) == expected) return
        }
        val temp = File.createTempFile("ukr-", ".tmp", dir)
        try {
            val hash = digest()
            java.security.DigestOutputStream(temp.outputStream(), hash).use { sink ->
                repeat(8) { index ->
                    context.assets.open("tessdata/ukr-parts/part-" + index).use { it.copyTo(sink) }
                }
            }
            check(temp.length() == length && hex(hash.digest()) == expected) {
                "Ukrainian OCR asset integrity check failed"
            }
            check(temp.renameTo(out)) { "Could not install Ukrainian OCR model" }
        } finally {
            temp.delete()
        }
    }
}
