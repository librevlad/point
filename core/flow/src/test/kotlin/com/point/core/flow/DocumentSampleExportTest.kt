package com.point.core.flow

import com.point.core.model.*
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertTrue
import org.junit.Test

/** An opt-in integration probe; real action/writer, external local OCR adapter. */
class DocumentSampleExportTest {
    @Test fun exportSample() = runTest {
        val folder = System.getenv("POINT_DOCUMENT_SAMPLE")
        assumeTrue(!folder.isNullOrBlank())
        val dir = File(folder!!)
        val inputFile = File(dir, "original.png")
        val obj = PointObject("public-sample", "image/png", ScratchRef(inputFile.absolutePath), ObjectState(ObjectKind.IMAGE))
        val localOcr = object : LlmClient {
            override suspend fun run(obj: PointObject, prompt: String) =
                ResultObject(ObjectKind.TEXT, "text/plain", ScratchRef(File(dir, "ocr.tsv").absolutePath))
        }
        val cropper = object : EvidenceCropper {
            override suspend fun crop(evidence: CropEvidence): EvidenceImage? = null
        }
        val writer = OoxmlSpreadsheetWriter(FileBackedStore)
        val realizer = ExcelRealizer(listOf(localOcr), writer, cropper, FileBackedStore, testKnowledge())
        val result = realizer.perform(obj, null)
        assertTrue(result.toString(), result is ActionResult.Success)
        val output = File(dir, "point-output.xlsx")
        File((result as ActionResult.Success).result.uri.value).copyTo(output, overwrite = true)
        ZipFile(output).use { zip ->
            val bytes = zip.getInputStream(zip.getEntry("xl/media/original.png")).readBytes()
            assertTrue(bytes.contentEquals(inputFile.readBytes()))
        }
        println("POINT_SAMPLE_EXPORTED: ${output.length()} bytes")
    }
}
