package com.point.core.flow

import com.point.core.model.ScratchRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OoxmlSpreadsheetWriter(
    private val store: ObjectStore,
) : SpreadsheetWriter {

    private class Block(val ref: String, val values: List<String>, val start: Int, val end: Int)

    override suspend fun write(
        rows: List<List<String>>,
        candidates: Map<Pair<Int, Int>, List<String>>,
    ): ScratchRef = write(sheetPlanOf(rows, candidates))

    override suspend fun write(plan: SheetPlan): ScratchRef = withContext(Dispatchers.IO) {
        val rows = plan.rows
        val candidates = plan.candidates
        val ref = store.newScratchFile("xlsx")

        var hrow = 1
        val blocks = candidates.entries
            .filter { it.value.size > 1 }
            .sortedBy { it.key.first * 1000 + it.key.second }
            .map { (rc, vals) ->
                val (r, c) = rc
                Block("${col(c)}${r + 1}", vals, hrow, hrow + vals.size - 1).also { hrow += vals.size }
            }
        val hasCand = blocks.isNotEmpty()
        val original = plan.original
        val spatial = plan.spatial
        val hasReview=plan.printChecked
        val graphics=if(original!=null)spatial?.graphics.orEmpty().filter{graphicSourceRect(it,original)!=null} else emptyList()
        val hasGraphics=graphics.isNotEmpty()
        ZipOutputStream(File(ref.value).outputStream().buffered()).use { zip ->
            val sourceTypes = original?.let {
                """<Default Extension="${it.extension}" ContentType="${it.contentType}"/><Override PartName="/xl/worksheets/sheet3.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/><Override PartName="/xl/drawings/drawing1.xml" ContentType="application/vnd.openxmlformats-officedocument.drawing+xml"/>"""
            }.orEmpty()
            val spatialType = if (spatial != null) """<Override PartName="/xl/worksheets/sheet4.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/><Override PartName="/xl/worksheets/sheet5.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/><Override PartName="/xl/drawings/drawing2.xml" ContentType="application/vnd.openxmlformats-officedocument.drawing+xml"/>""" else ""
            val graphicsType=if(hasGraphics) """<Override PartName="/xl/worksheets/sheet7.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/><Override PartName="/xl/drawings/drawing3.xml" ContentType="application/vnd.openxmlformats-officedocument.drawing+xml"/>""" else ""
            zip.put("[Content_Types].xml", contentTypes(hasCand).replace("</Types>", sourceTypes + spatialType + graphicsType + (if(hasReview) """<Override PartName="/xl/worksheets/sheet6.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" else "") + "</Types>"))
            zip.put("_rels/.rels", ROOT_RELS)
            val sourceName = attrXml(com.point.core.model.tr("Оригинал для сверки"))
            val sourceSheet = if (original != null) """<sheet name="$sourceName" sheetId="3" r:id="rId4"/>""" else ""
            val spatialName = attrXml(com.point.core.model.tr("Редактируемый макет"))
            val pageName = attrXml(com.point.core.model.tr("Макет страницы (черновик)"))
            val spatialSheet = if (spatial != null) """<sheet name="$spatialName" sheetId="4" r:id="rId5"/><sheet name="$pageName" sheetId="5" r:id="rId6"/>""" else ""
            val reviewName=attrXml(if(plan.visionRead) com.point.core.model.tr("Проверить чтение") else com.point.core.model.tr("Проверить OCR"))
            val reviewSheet=if(hasReview) """<sheet name="$reviewName" sheetId="6" r:id="rId7"/>""" else ""
            val graphicsName=attrXml(com.point.core.model.tr("Графика оригинала"))
            val graphicsSheet=if(hasGraphics) """<sheet name="$graphicsName" sheetId="7" r:id="rId8"/>""" else ""
            val book = workbook(hasCand).replace("</sheets>", spatialSheet + sourceSheet + graphicsSheet + reviewSheet + "</sheets>")
                .let { if(hasReview) it.replace("""name="Таблица"""", """name="${attrXml(com.point.core.model.tr("Данные (черновик)"))}"""") else it }
            // Open the physical draft rather than an unstyled data sheet. Keep sheet1 for
            // existing importers and data users, and leave the source on its own tab.
            val active = if(spatial!=null) {
                if(plan.visionRead) { if(hasCand) 2 else 1 } else { if(hasCand) 3 else 2 }
            } else { if(hasCand) 2 else 1 }
            zip.put("xl/workbook.xml", if(spatial!=null || (hasReview && original!=null)) book.replace("<sheets>",
                """<bookViews><workbookView activeTab="$active"/></bookViews><sheets>""") else book)
            val sourceRel = if (original != null) """<Relationship Id="rId4" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet3.xml"/>""" else ""
            val spatialRel = if (spatial != null) """<Relationship Id="rId5" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet4.xml"/><Relationship Id="rId6" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet5.xml"/>""" else ""
            val graphicsRel=if(hasGraphics) """<Relationship Id="rId8" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet7.xml"/>""" else ""
            zip.put("xl/_rels/workbook.xml.rels", workbookRels(hasCand).replace("</Relationships>", sourceRel + spatialRel + graphicsRel + (if(hasReview) """<Relationship Id="rId7" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet6.xml"/>""" else "") + "</Relationships>"))
            zip.put("xl/styles.xml", if (spatial != null) SpatialSheetXml.styles(STYLES) else STYLES)
            zip.put("xl/worksheets/sheet1.xml", sheet(plan, blocks))
            if (hasCand) zip.put("xl/worksheets/sheet2.xml", helperSheet(blocks))
            if (spatial != null) {
                zip.put("xl/worksheets/sheet4.xml", SpatialSheetXml.sheet(spatial).let{
                    if(plan.visionRead)it.replace("""workbookViewId="0"""","""workbookViewId="0" tabSelected="1"""") else it
                })
                zip.put("xl/worksheets/sheet5.xml", PageReplicaDrawing.worksheet(spatial).let{
                    if(plan.visionRead)it.replace(""" tabSelected="1"""","") else it
                })
                zip.put("xl/worksheets/_rels/sheet5.xml.rels", PageReplicaDrawing.RELS)
                zip.put("xl/drawings/drawing2.xml", PageReplicaDrawing.drawing(spatial))
            }
            if (original != null) {
                zip.putOriginal(original)
                if(hasGraphics){
                    zip.put("xl/worksheets/sheet7.xml",GraphicReferenceSheet.worksheet())
                    zip.put("xl/worksheets/_rels/sheet7.xml.rels",GraphicReferenceSheet.SHEET_RELS)
                    zip.put("xl/drawings/drawing3.xml",GraphicReferenceSheet.drawing(original,graphics))
                    zip.put("xl/drawings/_rels/drawing3.xml.rels",GraphicReferenceSheet.drawingRels(original))
                }
            }
            if (hasReview) zip.put("xl/worksheets/sheet6.xml", printReviewSheet(plan.printReview,plan.visionRead))
        }
        ref
    }

    private fun attrXml(value: String) = xml(value).replace("\"", "&quot;")

    private fun printReviewSheet(entries:List<PrintReview>,vision:Boolean):String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><cols><col min="1" max="1" width="46" customWidth="1"/><col min="2" max="2" width="24" customWidth="1"/><col min="3" max="7" width="13" customWidth="1"/></cols><sheetData>""")
        fun row(r:Int,values:List<String>) {
            append("""<row r="$r">""")
            values.forEachIndexed{c,v->append("""<c r="${col(c)}$r" t="inlineStr"><is><t xml:space="preserve">${xml(v)}</t></is></c>""")}
            append("</row>")
        }
        row(1,listOf(if(vision) com.point.core.model.tr("Неподтверждённые варианты чтения, не текст документа")
            else com.point.core.model.tr("Неподтверждённые варианты OCR, не текст документа")))
        row(2,listOf(if(vision)"Reading" else "OCR","Status","Left","Top","Right","Bottom","Confidence"))
        entries.forEachIndexed{i,e->row(i+3,listOf(e.text,e.reason,e.box.left.toString(),e.box.top.toString(),
            e.box.right.toString(),e.box.bottom.toString(),e.confidence.toString()))}
        append("</sheetData></worksheet>")
    }

    private fun ZipOutputStream.putOriginal(source: OriginalPage) {
        val note = xml(trReplicaNotice())
        put("xl/worksheets/sheet3.xml", """<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>$note</t></is></c></row></sheetData><drawing r:id="rId1"/></worksheet>""")
        put("xl/worksheets/_rels/sheet3.xml.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/drawing" Target="../drawings/drawing1.xml"/></Relationships>""")
        val scale = minOf(1.0, 1000.0 / maxOf(source.width, source.height))
        val cx = (source.width * scale * 9525).toLong().coerceAtLeast(1)
        val cy = (source.height * scale * 9525).toLong().coerceAtLeast(1)
        put("xl/drawings/drawing1.xml", """<xdr:wsDr xmlns:xdr="http://schemas.openxmlformats.org/drawingml/2006/spreadsheetDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><xdr:oneCellAnchor><xdr:from><xdr:col>0</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>2</xdr:row><xdr:rowOff>0</xdr:rowOff></xdr:from><xdr:ext cx="$cx" cy="$cy"/><xdr:pic><xdr:nvPicPr><xdr:cNvPr id="1" name="Original page"/><xdr:cNvPicPr/></xdr:nvPicPr><xdr:blipFill><a:blip r:embed="rId1"/><a:stretch><a:fillRect/></a:stretch></xdr:blipFill><xdr:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="$cx" cy="$cy"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></xdr:spPr></xdr:pic><xdr:clientData/></xdr:oneCellAnchor></xdr:wsDr>""")
        put("xl/drawings/_rels/drawing1.xml.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="../media/original.${source.extension}"/></Relationships>""")
        putNextEntry(ZipEntry("xl/media/original.${source.extension}"))
        write(source.bytes)
        closeEntry()
    }

    private fun ZipOutputStream.put(name: String, content: String) {
        putNextEntry(ZipEntry(name))
        write(content.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun sheet(plan: SheetPlan, blocks: List<Block>): String = buildString {
        val rows = plan.rows
        val headerRows = plan.headerRows
        val gridWidth = IntArray(rows.size)
        plan.tables.forEach { range ->
            val width = range.maxOf { rows.getOrNull(it)?.size ?: 0 }
            range.forEach { r -> if (r in rows.indices) gridWidth[r] = width }
        }
        val sheetWidth = gridWidth.maxOrNull() ?: 0

        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")

        // Ширины колонок — по содержимому сетки (#1371): «ОСОБИСТИЙ ПІДПИС» читается
        // целиком, а одна длинная ячейка не растягивает колонку на весь экран — потолок.
        // Ширина листа меряется в знаках цифры, а кириллица шире её (живой прогон:
        // «ПОСАДА» ломалась переносом при ширине «по буквам»).
        val widths = IntArray(sheetWidth) { MIN_COL_CHARS }
        plan.tables.forEach { range ->
            range.forEach { r ->
                rows.getOrNull(r)?.forEachIndexed { c, value ->
                    val shown = styleCell(value).value
                    val longest = shown.split(NEWLINE).maxOf { line -> Math.ceil(line.length * CHAR_WIDTH).toInt() }
                    widths[c] = maxOf(widths[c], minOf(longest + COL_PADDING_CHARS, MAX_COL_CHARS))
                }
            }
        }
        if (sheetWidth > 0) {
            append("<cols>")
            widths.forEachIndexed { c, w ->
                append("""<col min="${c + 1}" max="${c + 1}" width="$w" customWidth="1"/>""")
            }
            append("</cols>")
        }

        append("<sheetData>")
        val merges = ArrayList<String>()
        val lineChars = widths.sum()
        rows.forEachIndexed { r, cells ->
            val single = cells.singleOrNull()?.let { styleCell(it).value }.orEmpty()

            // Объединённой ячейке Excel высоту сам не подбирает (#1371, живой прогон:
            // длинный заголовок обрезался первой строкой) — сколько строк займёт перенос,
            // считается по ширине листа, и строка получает высоту.
            // Символов на строку влезает меньше, чем юнитов ширины: юнит — знак цифры,
            // а кириллица шире (тот же коэффициент, что и у колонок).
            val perLine = maxOf(1, Math.floor(lineChars / CHAR_WIDTH).toInt())
            val mergedLines =
                if (gridWidth[r] == 0 && cells.size == 1 && sheetWidth > 1 && single.length > perLine) {
                    (single.length + perLine - 1) / perLine
                } else {
                    0
                }
            if (mergedLines > 1) {
                append("""<row r="${r + 1}" ht="${mergedLines * LINE_HEIGHT_PT}" customHeight="1">""")
            } else {
                append("""<row r="${r + 1}">""")
            }
            val grid = gridWidth[r] > 0
            cells.forEachIndexed { c, value ->
                val cell = styleCell(value)
                append("""<c r="${col(c)}${r + 1}" s="${styleId(r in headerRows, cell, grid, r in plan.titles)}" t="inlineStr"><is><t xml:space="preserve">""")
                append(xml(cell.value))
                append("""</t></is></c>""")
            }

            // Пустая клетка бланка остаётся видимой графой (#1371): строка сетки
            // дописывается до ширины своей таблицы клетками с той же рамкой.
            if (grid) {
                for (c in cells.size until gridWidth[r]) {
                    append("""<c r="${col(c)}${r + 1}" s="${styleId(r in headerRows, EMPTY_CELL, grid = true, title = false)}"/>""")
                }
            }

            // Свободная строка одной ячейкой — заголовок или подпись документа — ложится
            // по ширине таблицы, а не остаётся текстом в первой колонке (#1371).
            if (!grid && cells.size == 1 && cells.single().isNotEmpty() && sheetWidth > 1) {
                merges += "A${r + 1}:${col(sheetWidth - 1)}${r + 1}"
            }
            append("</row>")
        }
        append("</sheetData>")
        if (merges.isNotEmpty()) {
            append("""<mergeCells count="${merges.size}">""")
            merges.forEach { append("""<mergeCell ref="$it"/>""") }
            append("</mergeCells>")
        }
        if (blocks.isNotEmpty()) {
            append("""<dataValidations count="${blocks.size}">""")
            for (b in blocks) {

                append("""<dataValidation type="list" allowBlank="1" showInputMessage="1" showErrorMessage="0" sqref="${b.ref}">""")
                append("""<formula1>'_варіанти'!${'$'}A${'$'}${b.start}:${'$'}A${'$'}${b.end}</formula1></dataValidation>""")
            }
            append("</dataValidations>")
        }
        append("</worksheet>")
    }

    private fun helperSheet(blocks: List<Block>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")

        for (b in blocks) {
            b.values.forEachIndexed { i, v ->
                val row = b.start + i
                append("""<row r="$row"><c r="A$row" t="inlineStr"><is><t xml:space="preserve">""")
                append(xml(v))
                append("""</t></is></c></row>""")
            }
        }
        append("</sheetData></worksheet>")
    }

    private fun styleId(header: Boolean, cell: StyledCell, grid: Boolean, title: Boolean): Int = when {
        grid && cell.flagged -> STYLE_GRID_FLAG
        grid && cell.corrected -> STYLE_GRID_CORRECTED
        grid && cell.strike -> STYLE_GRID_STRIKE
        grid && header -> STYLE_GRID_HEADER
        grid -> STYLE_GRID
        cell.flagged -> STYLE_FLAG
        cell.corrected -> STYLE_CORRECTED
        cell.strike -> STYLE_STRIKE
        header -> STYLE_HEADER
        title -> STYLE_TITLE
        else -> STYLE_DEFAULT
    }

    private fun col(index: Int): String {
        var i = index
        val sb = StringBuilder()
        while (i >= 0) {
            sb.insert(0, 'A' + (i % 26))
            i = i / 26 - 1
        }
        return sb.toString()
    }

    private fun xml(s: String): String = buildString {
        for (ch in s) {
            when {
                ch == '&' -> append("&amp;")
                ch == '<' -> append("&lt;")
                ch == '>' -> append("&gt;")
                ch.code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r' -> Unit
                else -> append(ch)
            }
        }
    }

    private fun contentTypes(hasCand: Boolean) = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>${if (hasCand) """<Override PartName="/xl/worksheets/sheet2.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" else ""}</Types>"""

    private fun workbook(hasCand: Boolean) = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Таблица" sheetId="1" r:id="rId1"/>${if (hasCand) """<sheet name="_варіанти" sheetId="2" state="hidden" r:id="rId3"/>""" else ""}</sheets></workbook>"""

    private fun workbookRels(hasCand: Boolean) = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>${if (hasCand) """<Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/>""" else ""}</Relationships>"""

    private companion object {
        const val STYLE_DEFAULT = 0
        const val STYLE_HEADER = 1
        const val STYLE_STRIKE = 2
        const val STYLE_CORRECTED = 3
        const val STYLE_FLAG = 4
        const val STYLE_TITLE = 5
        const val STYLE_GRID = 6
        const val STYLE_GRID_HEADER = 7
        const val STYLE_GRID_STRIKE = 8
        const val STYLE_GRID_CORRECTED = 9
        const val STYLE_GRID_FLAG = 10

        /** Пустая графа бланка: рамка есть, текста нет. */
        val EMPTY_CELL = StyledCell("")

        val NEWLINE = 10.toChar()

        /** Кириллическая буква шире знака цифры, которым Excel меряет ширину колонки. */
        const val CHAR_WIDTH = 1.2

        const val LINE_HEIGHT_PT = 15

        const val MIN_COL_CHARS = 7
        const val COL_PADDING_CHARS = 2
        const val MAX_COL_CHARS = 50

        const val ROOT_RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>"""

        const val STYLES = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="3"><font><sz val="11"/><name val="Calibri"/></font><font><b/><sz val="11"/><name val="Calibri"/></font><font><strike/><sz val="11"/><name val="Calibri"/></font></fonts><fills count="5"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill><fill><patternFill patternType="solid"><fgColor rgb="FFD9D9D9"/></patternFill></fill><fill><patternFill patternType="solid"><fgColor rgb="FFFFF2CC"/></patternFill></fill><fill><patternFill patternType="solid"><fgColor rgb="FFFFD199"/></patternFill></fill></fills><borders count="2"><border/><border><left style="thin"><color rgb="FF000000"/></left><right style="thin"><color rgb="FF000000"/></right><top style="thin"><color rgb="FF000000"/></top><bottom style="thin"><color rgb="FF000000"/></bottom></border></borders><cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs><cellXfs count="11"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/><xf numFmtId="0" fontId="1" fillId="2" borderId="0" xfId="0" applyFont="1" applyFill="1"/><xf numFmtId="0" fontId="2" fillId="0" borderId="0" xfId="0" applyFont="1"/><xf numFmtId="0" fontId="0" fillId="3" borderId="0" xfId="0" applyFill="1"/><xf numFmtId="0" fontId="0" fillId="4" borderId="0" xfId="0" applyFill="1"/><xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1" applyAlignment="1"><alignment horizontal="center" wrapText="1"/></xf><xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1"/><xf numFmtId="0" fontId="1" fillId="2" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center" wrapText="1"/></xf><xf numFmtId="0" fontId="2" fillId="0" borderId="1" xfId="0" applyFont="1" applyBorder="1"/><xf numFmtId="0" fontId="0" fillId="3" borderId="1" xfId="0" applyFill="1" applyBorder="1"/><xf numFmtId="0" fontId="0" fillId="4" borderId="1" xfId="0" applyFill="1" applyBorder="1"/></cellXfs><cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles></styleSheet>"""
    }
}
