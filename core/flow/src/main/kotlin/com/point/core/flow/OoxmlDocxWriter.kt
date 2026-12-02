package com.point.core.flow

import com.point.core.model.ScratchRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OoxmlDocxWriter(
    private val store: ObjectStore,
    private val cropper: EvidenceCropper,
) : DocxWriter {

    override suspend fun write(paragraphs: List<String>): ScratchRef = withContext(Dispatchers.IO) {
        val ref = store.newScratchFile("docx")
        ZipOutputStream(File(ref.value).outputStream().buffered()).use { zip ->
            zip.put("[Content_Types].xml", CONTENT_TYPES)
            zip.put("_rels/.rels", ROOT_RELS)
            zip.put("word/document.xml", document(paragraphs))
        }
        ref
    }

    override suspend fun writeStyled(blocks: List<DocBlock>): ScratchRef =
        withContext(Dispatchers.IO) {

            val crops = crops(blocks)
            val ref = store.newScratchFile("docx")
            ZipOutputStream(File(ref.value).outputStream().buffered()).use { zip ->
                zip.put("[Content_Types].xml", contentTypes(crops.values))
                zip.put("_rels/.rels", ROOT_RELS)
                if (crops.isNotEmpty()) zip.put("word/_rels/document.xml.rels", documentRels(crops.values))
                zip.put("word/document.xml", styledDocument(blocks, crops))
                crops.values.forEach { zip.put("word/${it.part}", it.image.bytes) }
            }
            ref
        }

    override suspend fun writeReplica(blocks: List<ReplicaBlock>, original: OriginalPage?): ScratchRef =
        withContext(Dispatchers.IO) {
            val image = original?.let { Crop(1, EvidenceImage(it.bytes, it.width, it.height, it.extension)) }
            val ref = store.newScratchFile("docx")
            ZipOutputStream(File(ref.value).outputStream().buffered()).use { zip ->
                val images = listOfNotNull(image)
                zip.put("[Content_Types].xml", contentTypes(images))
                zip.put("_rels/.rels", ROOT_RELS)
                if (image != null) {
                    zip.put("word/_rels/document.xml.rels", documentRels(images))
                    zip.put("word/${image.part}", image.image.bytes)
                }
                zip.put("word/document.xml", replicaDocument(blocks, image))
            }
            ref
        }

    override suspend fun writeSpatial(page:SpatialDocument,original:OriginalPage?,review:List<PrintReview>):ScratchRef =
        withContext(Dispatchers.IO) {
            val image=original?.let{Crop(1,EvidenceImage(it.bytes,it.width,it.height,it.extension))}
            val table=SpatialWordXml.table(page)
            val recovery=if(table!=null)nativeReplicaGrid(page)?.recovery.orEmpty() else emptyList()
            val ref=store.newScratchFile("docx")
            ZipOutputStream(File(ref.value).outputStream().buffered()).use{zip->
                val images=listOfNotNull(image)
                zip.put("[Content_Types].xml",contentTypes(images))
                zip.put("_rels/.rels",ROOT_RELS)
                if(image!=null){
                    zip.put("word/_rels/document.xml.rels",documentRels(images))
                    zip.put("word/"+image.part,image.image.bytes)
                }
                val document=buildString{
                    append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"""")
                    if(image!=null)append(DRAWING_NAMESPACES)
                    append("><w:body>")
                    append(paragraph(ReplicaLine(trReplicaNotice(),fontHalfPoints=16,uncertain=true)))
                    if(table!=null)append(table)
                    else page.cells.filter{it.text.isNotBlank()}.sortedWith(compareBy<SpatialCell>{it.box.top}.thenBy{it.box.left})
                        .forEach{append(paragraph(ReplicaLine(it.text,fontHalfPoints=it.fontPt*2,uncertain=it.uncertain)))}
                    if(review.any{it.reason!="model-single-reading"}||recovery.isNotEmpty()){
                        append("""<w:p><w:r><w:br w:type="page"/></w:r></w:p>""")
                        append(paragraph(ReplicaLine(com.point.core.model.tr("Неподтверждённые варианты чтения, не текст документа"),fontHalfPoints=20,uncertain=true)))
                        recovery.forEach{cell->
                            val location="["+cell.box.left.toInt()+", "+cell.box.top.toInt()+"]"
                            append(paragraph(ReplicaLine(location+" layout-overlap "+cell.text,fontHalfPoints=18,uncertain=true)))
                        }
                        review.filter{it.reason!="model-single-reading"}.forEach{entry->
                            val location="["+entry.box.left.toInt()+", "+entry.box.top.toInt()+"]"
                            append(paragraph(ReplicaLine(location+" "+entry.reason+" "+entry.text,fontHalfPoints=18,uncertain=true)))
                        }
                    }
                    if(image!=null){
                        append("""<w:p><w:r><w:br w:type="page"/></w:r></w:p>""")
                        append(paragraph(ReplicaLine(com.point.core.model.tr("Оригинал для сверки — не подтверждение подлинности редактируемого текста"),fontHalfPoints=18)))
                        append(drawing(image,"Original page for comparison",maxHeight=8_600_000L))
                        if(original!=null && page.graphics.isNotEmpty()){
                            append("""<w:p><w:r><w:br w:type="page"/></w:r></w:p>""")
                            append(paragraph(ReplicaLine(com.point.core.model.tr("Графика исходной страницы, только для сверки"),fontHalfPoints=20,uncertain=true)))
                            append(paragraph(ReplicaLine(trReplicaNotice(),fontHalfPoints=16,uncertain=true)))
                            page.graphics.take(64).forEachIndexed{i,region->
                                val rect=graphicSourceRect(region,original)?:return@forEachIndexed
                                val label="Source reference "+(i+1)+" ["+rect.box.left.toInt()+", "+rect.box.top.toInt()+"]"
                                append(paragraph(ReplicaLine(label,fontHalfPoints=18)))
                                append(drawing(image,label,maxHeight=3_000_000L,sourceRect=rect,drawingId=i+2))
                            }
                        }
                    }
                    append("""<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="300" w:right="300" w:bottom="300" w:left="300"/></w:sectPr></w:body></w:document>""")
                }
                zip.put("word/document.xml",document)
            }
            ref
        }

    private fun replicaDocument(blocks: List<ReplicaBlock>, source: Crop?): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"""")
        if (source != null) append(DRAWING_NAMESPACES)
        append("><w:body>")
        append(paragraph(ReplicaLine(trReplicaNotice(), fontHalfPoints = 18, uncertain = true)))
        for (block in blocks) {
            if (block.table.isEmpty()) {
                block.lines.forEach { append(paragraph(it)) }
                continue
            }
            val columns = block.table.maxOf { it.size }
            if (columns == 0) continue
            val width = 9000 / columns
            append("""<w:tbl><w:tblPr><w:tblW w:w="9000" w:type="dxa"/><w:tblBorders>""")
            for (edge in listOf("top","left","bottom","right","insideH","insideV"))
                append("""<w:$edge w:val="single" w:sz="4"/>""")
            append("</w:tblBorders></w:tblPr><w:tblGrid>")
            repeat(columns) { append("""<w:gridCol w:w="$width"/>""") }
            append("</w:tblGrid>")
            block.table.forEachIndexed { r, row ->
                append("<w:tr>")
                repeat(columns) { c ->
                    append("""<w:tc><w:tcPr><w:tcW w:w="$width" w:type="dxa"/></w:tcPr>""")
                    val line = block.lines.getOrNull(r)
                    append(paragraph(ReplicaLine(row.getOrElse(c) { "" }, fontHalfPoints = line?.fontHalfPoints ?: 22, uncertain = line?.uncertain ?: true)))
                    append("</w:tc>")
                }
                append("</w:tr>")
            }
            append("</w:tbl>")
        }
        if (source != null) {
            append("""<w:p><w:r><w:br w:type="page"/></w:r></w:p>""")
            append(paragraph(ReplicaLine(com.point.core.model.tr("Оригинал для сверки — не подтверждение подлинности редактируемого текста"), fontHalfPoints = 18)))
            append(drawing(source, "Original page for comparison", maxHeight = 8_600_000L))
        }
        append("""<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr></w:body></w:document>""")
    }

    private fun paragraph(line: ReplicaLine): String = buildString {
        append("""<w:p><w:pPr><w:spacing w:before="${line.beforeTwips}" w:after="0"/><w:ind w:left="${line.indentTwips}"/></w:pPr><w:r>""")
        append(runProps(RunStyle(size = line.fontHalfPoints), line.uncertain, false))
        append("""<w:t xml:space="preserve">""").append(xml(line.text)).append("</w:t></w:r></w:p>")
    }

    private suspend fun crops(blocks: List<DocBlock>): Map<Int, Crop> =
        blocks.withIndex()
            .filter { (_, block) -> block.uncertain && block.evidence != null }
            .take(MAX_EVIDENCE_CROPS)
            .mapNotNull { (index, block) ->
                val evidence = block.evidence ?: return@mapNotNull null
                val image = cropper.crop(evidence) ?: return@mapNotNull null
                if (image.widthPx <= 0 || image.heightPx <= 0) null else index to image
            }
            .mapIndexed { ordinal, (index, image) -> index to Crop(ordinal + 1, image) }
            .toMap()

    private class Crop(val id: Int, val image: EvidenceImage) {
        val relId = "rId$id"
        val part = "media/evidence-$id.${image.extension}"
    }

    private fun styledDocument(blocks: List<DocBlock>, crops: Map<Int, Crop>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"""")

        if (crops.isNotEmpty()) append(DRAWING_NAMESPACES)
        append("><w:body>")
        (blocks.ifEmpty { listOf(DocBlock("", DocStyle.NORMAL)) }).forEachIndexed { index, block ->
            val (pPr, style, text) = when (block.style) {
                DocStyle.TITLE ->
                    Triple("""<w:pPr><w:spacing w:after="240"/></w:pPr>""", RunStyle(bold = true, size = 48), block.text)
                DocStyle.HEADING ->
                    Triple("""<w:pPr><w:spacing w:before="240" w:after="120"/></w:pPr>""", RunStyle(bold = true, size = 32), block.text)
                DocStyle.BULLET ->
                    Triple("""<w:pPr><w:ind w:left="720"/></w:pPr>""", RunStyle(), "• " + block.text)
                DocStyle.NORMAL -> Triple("", RunStyle(), block.text)
            }
            append("<w:p>").append(pPr)

            runsOf(text).forEach { run ->
                append("<w:r>").append(runProps(style, block.uncertain, run.struck))
                append("""<w:t xml:space="preserve">""").append(xml(run.text)).append("</w:t></w:r>")
            }
            append("</w:p>")

            crops[index]?.let { append(drawing(it, block.text)) }
        }
        append("""<w:sectPr/></w:body></w:document>""")
    }

    private class RunStyle(val bold: Boolean = false, val size: Int? = null)

    private class Run(val text: String, val struck: Boolean)

    private fun runsOf(text: String): List<Run> {
        val out = mutableListOf<Run>()
        var at = 0
        for (m in STRIKE.findAll(text)) {
            if (m.range.first > at) out += Run(text.substring(at, m.range.first), struck = false)
            out += Run(m.groupValues[1], struck = true)
            at = m.range.last + 1
        }
        if (out.isEmpty()) return listOf(Run(text, struck = false))
        if (at < text.length) out += Run(text.substring(at), struck = false)
        return out
    }

    private fun runProps(style: RunStyle, uncertain: Boolean, struck: Boolean): String {
        if (!style.bold && style.size == null && !uncertain && !struck) return ""
        return buildString {
            append("<w:rPr>")
            if (style.bold) append("<w:b/>")
            if (struck) append("<w:strike/>")
            style.size?.let { append("""<w:sz w:val="$it"/>""") }
            if (uncertain) append("""<w:highlight w:val="yellow"/>""")
            append("</w:rPr>")
        }
    }

    private fun drawing(crop: Crop, alt: String, maxHeight: Long = Long.MAX_VALUE,
        sourceRect:GraphicSourceRect?=null,drawingId:Int=crop.id): String = buildString {
        val width=sourceRect?.box?.width?.toInt()?.coerceAtLeast(1)?:crop.image.widthPx
        val height=sourceRect?.box?.height?.toInt()?.coerceAtLeast(1)?:crop.image.heightPx
        val cx = minOf(width * EMU_PER_PX, MAX_WIDTH_EMU,
            if (maxHeight == Long.MAX_VALUE) Long.MAX_VALUE else maxHeight * width / height)
        val cy = (cx * height / width).coerceAtLeast(1L)
        append("<w:p><w:r><w:drawing>")
        append("""<wp:inline distT="0" distB="0" distL="0" distR="0">""")
        append("""<wp:extent cx="$cx" cy="$cy"/>""")
        append("""<wp:docPr id="${drawingId}" name="Улика ${drawingId}" descr="${attr(alt)}"/>""")
        append("""<a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture">""")
        append("<pic:pic>")
        append("""<pic:nvPicPr><pic:cNvPr id="${drawingId}" name="evidence-${drawingId}"/><pic:cNvPicPr/></pic:nvPicPr>""")
        append("""<pic:blipFill><a:blip r:embed="${crop.relId}"/>""")
        if(sourceRect!=null)append("""<a:srcRect l="${sourceRect.left}" t="${sourceRect.top}" r="${sourceRect.right}" b="${sourceRect.bottom}"/>""")
        append("<a:stretch><a:fillRect/></a:stretch></pic:blipFill>")
        append("""<pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="$cx" cy="$cy"/></a:xfrm>""")
        append("""<a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr>""")
        append("</pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>")
    }

    private fun documentRels(crops: Collection<Crop>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
        crops.forEach {
            append("""<Relationship Id="${it.relId}" """)
            append("""Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" """)
            append("""Target="${it.part}"/>""")
        }
        append("</Relationships>")
    }

    private fun contentTypes(crops: Collection<Crop>): String {
        if (crops.isEmpty()) return CONTENT_TYPES
        val defaults = crops.map { it.image.extension }.distinct().joinToString("") {
            """<Default Extension="$it" ContentType="${mediaType(it)}"/>"""
        }
        return CONTENT_TYPES.replace("<Override", defaults + "<Override")
    }

    private fun mediaType(extension: String): String = when (extension.lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "image/jpeg"
    }

    private fun ZipOutputStream.put(name: String, content: String) = put(name, content.toByteArray(Charsets.UTF_8))

    private fun ZipOutputStream.put(name: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(bytes)
        closeEntry()
    }

    private fun document(paragraphs: List<String>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""")

        (paragraphs.ifEmpty { listOf("") }).forEach { para ->
            append("""<w:p><w:r><w:t xml:space="preserve">""")
            append(xml(para))
            append("""</w:t></w:r></w:p>""")
        }
        append("""<w:sectPr/></w:body></w:document>""")
    }

    private fun xml(value: String): String = value
        .filter { it.code >= 32 || it == '\t' || it == '\n' || it == '\r' }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun attr(value: String): String = xml(value).replace("\"", "&quot;")

    private companion object {

        val STRIKE = Regex("""~~(.+?)~~""", RegexOption.DOT_MATCHES_ALL)

        const val EMU_PER_PX = 9525L

        const val MAX_WIDTH_EMU = 5_486_400L

        val DRAWING_NAMESPACES =
            """ xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"""" +
                """ xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"""" +
                """ xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"""" +
                """ xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture""""

        val CONTENT_TYPES = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""" +
            """<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""" +
            """<Default Extension="xml" ContentType="application/xml"/>""" +
            """<Override PartName="/word/document.xml" """ +
            """ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>""" +
            """</Types>"""

        val ROOT_RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
            """<Relationship Id="rId1" """ +
            """Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" """ +
            """Target="word/document.xml"/></Relationships>"""
    }
}
