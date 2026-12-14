package com.point.vision

import com.point.core.flow.PageQuad
import com.point.core.flow.Spot
import com.point.core.flow.reportStage
import com.point.core.model.tr
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfFloat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo

/**
 * Зрение страницы — один код OpenCV на телефон и компьютер (#1379, #1333).
 *
 * Здесь только матрицы: кадр приходит RGBA-матрицей и уходит ею же. Как кадр стал матрицей и
 * как матрица станет файлом, решает каждое устройство своими органами — телефон через
 * `Bitmap`, компьютер через `BufferedImage`; там же грузится нативная часть OpenCV.
 *
 * Исходник лежит рядом с телефонным (`executors/src/shared`) и собирается в обоих модулях —
 * тем же швом, что общие значки `core/ui/src/shared` (#849): у Android-библиотеки и JVM-окна
 * общего модуля нет, а копия разъехалась бы молча.
 *
 * Все созданные матрицы ложатся в `scratch`, и освобождает их тот, кто его завёл.
 */
object PageVision {

    /**
     * Выпрямленная страница, сведённая к чёрно-белому, или `null` — страницы не нашлось (#1333).
     *
     * Ненайденная страница исходным кадром не подменяется: снаружи это было бы неотличимо от
     * успеха. Кадр целиком — отдельная дорога ([processAsIs]), и результат её помечается.
     *
     * Лист ищется той же дорогой, что у «Скана» ([straightened]): прежде страница PDF
     * выпрямлялась только по углам, без расправления изгиба, и изогнутая таблица в PDF
     * оставалась кривой, хотя «Скан» того же снимка выходил ровным (DOC-1, сверка 28.11.2026).
     *
     * Но только найденный лист: кадр, расправленный по линиям целиком, листом не назван — у
     * PDF такая страница уходит кадром целиком и помечается, как прежде (проверка 28.11.2026).
     */
    fun process(rgba: Mat, scratch: MutableList<Mat>, readTurns: Int? = null): Mat? =
        straight(rgba, scratch)?.takeIf { it.sheet }?.let { page ->
            val turns = readTurns ?: PageOrientation.quarterTurns(page.mat, scratch)
            binarise(PageOrientation.turned(page.mat, turns, scratch), scratch)
        }

    /** Кадр целиком, сведённый к чёрно-белому (#1333): страницы не нашли, но работа не пропадает. */
    fun processAsIs(rgba: Mat, scratch: MutableList<Mat>): Mat = binarise(rgba, scratch)

    /**
     * Выпрямленная и подготовленная страница и её четыре угла — или `null`, страницы не нашлось
     * (#1332, #1333).
     *
     * Сначала лист отделяется от стола по краям, потом изогнутый расправляется по линиям
     * разлиновки ([dewarpByTps]). Прежде линии шли первыми и кадр не обрезали вовсе: страница
     * выходила вместе с обложкой книжки и полосой стола (кадры 19 и 23 корпуса, #1044).
     *
     * У расправленной по линиям страницы обратного хода нет — тогда углов нет: `null` честнее
     * четырёхугольника, которого не было. Ровный лист по линиям не трогается, и углы остаются.
     */
    suspend fun straightened(rgba: Mat, scratch: MutableList<Mat>, readTurns: Int? = null): Page? {
        reportStage(tr("Ищу страницу на снимке"))
        val page = straight(rgba, scratch) ?: return null
        val straight = page.mat
        val corners = page.corners

        // Лист ставится так, чтобы его можно было читать, и углы поворачиваются вместе с ним:
        // по ним прочитанное возвращается на снимок человека (#1332).
        //
        // Прочитанный снимок уже знает, как стоит текст ([readTurns]): чтение сравнивало
        // повороты по прочитанному, а угадыватель — только по тому, как лежат строки, и на
        // плотной таблице верха от низа не отличал (#1044, кадр 23: лист выходил вверх ногами).
        // Выпрямление ставит лист так, как он лежал на кадре, поэтому поворот кадра — это и
        // поворот листа.
        val turns = readTurns ?: PageOrientation.quarterTurns(straight, scratch)
        val upright = PageOrientation.turned(straight, turns, scratch)
        val quad = corners?.let { turnedCorners(it, turns) }?.let(::pageQuadOf)
        return Page(prepared(upright, scratch), quad)
    }

    /**
     * Подготовка кадра без выравнивания (#1333): страницы не нашёл никто, но выбеливание,
     * снятие бликов и увеличение кадру всё равно помогают.
     */
    suspend fun enhanceAsIs(rgba: Mat, scratch: MutableList<Mat>): Mat = prepared(rgba, scratch)

    /**
     * Ровный свет и белая бумага — без выпрямления и без увеличения (#1046).
     *
     * Геометрия кадра не трогается: слова остаются ровно там, где стояли на снимке, поэтому
     * прочитанное по такой копии можно вернуть исходнику.
     */
    fun whiten(rgba: Mat, scratch: MutableList<Mat>): Mat = whitenFinish(rgba, scratch)

    /** Выпрямленная страница и её углы на развёрнутом кадре; `null` — углов нет. */
    class Page(val mat: Mat, val quad: PageQuad?)

    /**
     * Лист, выпрямленный так, как лежал на кадре, и его углы (`null` — углов нет). [sheet] —
     * лист найден по краям; без него это кадр целиком, расправленный по линиям.
     */
    private class Straight(val mat: Mat, val corners: Array<Point>?, val sheet: Boolean)

    /**
     * Общая геометрия «Скана» и скана в PDF: лист отделяется от стола по краям, изогнутый
     * расправляется по линиям; не нашёлся лист — кадр расправляется по линиям целиком, если
     * они есть. `null` — ни листа, ни линий.
     */
    private fun straight(rgba: Mat, scratch: MutableList<Mat>): Straight? {
        val found = pageCorners(rgba, scratch)
        if (found != null) {
            val flat = warp(rgba, found, scratch)
            return dewarpByTps(flat, scratch, minBend = BENT_FRAC)?.let { Straight(it, null, sheet = true) }
                ?: Straight(flat, found, sheet = true)
        }
        return dewarpByTps(rgba, scratch)?.let { Straight(it, null, sheet = false) }
    }

    /** Общий хвост цветных путей: выбелить бумагу и увеличить мелкое (#1333). */
    private suspend fun prepared(straight: Mat, scratch: MutableList<Mat>): Mat {
        reportStage(tr("Выбеливаю бумагу"))
        val finished = whitenFinish(straight, scratch)
        return upscale(finished, scratch)
    }

    /**
     * Углы листа после поворота копии на [turns] четвертей по часовой: верхним левым
     * становится тот угол снимка, что попал в верхний левый угол повёрнутой копии.
     */
    internal fun turnedCorners(corners: Array<Point>, turns: Int): Array<Point> {
        val k = Math.floorMod(turns, 4)
        return Array(4) { i -> corners[Math.floorMod(i - k, 4)] }
    }

    /** Углы, найденные на развёрнутом кадре, — в его же координатах. */
    internal fun pageQuadOf(corners: Array<Point>): PageQuad {
        val (tl, tr, br, bl) = corners
        return PageQuad(
            topLeft = Spot(tl.x.toFloat(), tl.y.toFloat()),
            topRight = Spot(tr.x.toFloat(), tr.y.toFloat()),
            bottomRight = Spot(br.x.toFloat(), br.y.toFloat()),
            bottomLeft = Spot(bl.x.toFloat(), bl.y.toFloat()),
        )
    }

    private suspend fun upscale(mat: Mat, scratch: MutableList<Mat>): Mat {
        val longSide = maxOf(mat.rows(), mat.cols())
        if (longSide >= UPSCALE_TARGET) return mat
        reportStage(tr("Увеличиваю"))
        val s = UPSCALE_TARGET.toDouble() / longSide
        val up = Mat().also { scratch += it }
        Imgproc.resize(mat, up, Size(mat.cols() * s, mat.rows() * s), 0.0, 0.0, Imgproc.INTER_CUBIC)
        return up
    }

    /**
     * Четыре угла листа на кадре (верх-лево, верх-право, низ-право, низ-лево) — или `null`,
     * листа не нашлось.
     */
    /** Conservative ranking hint, not a full scan or learned-model inference. */
    fun hasPageContour(rgba: Mat, scratch: MutableList<Mat>): Boolean {
        if (rgba.empty()) return false
        val corners = pageCorners(rgba, scratch, allowLearned = false) ?: return false
        // A small text bubble or an edge-to-edge screen panel is not evidence of
        // an independently visible sheet. Be conservative for ranking only;
        // the explicit Scan action still uses the complete detector.
        val margin = 0.02 * minOf(rgba.rows(), rgba.cols())
        return corners.all {
            it.x >= margin && it.x <= rgba.cols() - 1 - margin &&
                it.y >= margin && it.y <= rgba.rows() - 1 - margin
        } && PageQuads.area(corners) >= 0.35 * rgba.rows().toDouble() * rgba.cols()
    }

    private fun pageCorners(
        rgba: Mat,
        scratch: MutableList<Mat>,
        allowLearned: Boolean = true,
    ): Array<Point>? {
        val longSide = maxOf(rgba.rows(), rgba.cols()).toDouble()
        val downscale = if (longSide > DETECT_MAX_PX) DETECT_MAX_PX / longSide else 1.0
        val small = Mat().also { scratch += it }
        if (downscale < 1.0) {
            Imgproc.resize(rgba, small, Size(rgba.cols() * downscale, rgba.rows() * downscale))
        } else {
            rgba.copyTo(small)
        }

        val gray = Mat().also { scratch += it }
        Imgproc.cvtColor(small, gray, Imgproc.COLOR_RGBA2GRAY)
        val blurred = Mat().also { scratch += it }
        Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)

        val frameArea = small.rows().toDouble() * small.cols()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
            .also { scratch += it }

        val illumination = Mat().also { scratch += it }
        Imgproc.GaussianBlur(gray, illumination, Size(0.0, 0.0), ILLUMINATION_SIGMA)
        val flat = Mat().also { scratch += it }
        Core.divide(blurred, illumination, flat, 128.0, CvType.CV_8U)
        val otsu = Mat().also { scratch += it }
        Imgproc.threshold(flat, otsu, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
        Imgproc.morphologyEx(otsu, otsu, Imgproc.MORPH_OPEN, kernel)

        // Углы, режущие текст, страницей не считаются (#1044): копия без концов строк вышла
        // бы ровной и молча неполной. Четырёхугольник почти во весь кадр — не найденный лист,
        // а кадр целиком: выданный за страницу, он прятал бы, что листа не нашли (#1333).
        val frame = Size(small.cols().toDouble(), small.rows().toDouble())
        // И хотя бы один край — настоящий, а не рамка, напечатанная на листе (кадр 04): такой
        // край — сплошная черта пером, а по обе её стороны та же бумага. Четырёхугольник, у
        // которого все края у кромки кадра, листа не показал вовсе. Касается и модели углов:
        // на разлинованном листе без краёв она обводила крайние линии сетки.
        val whole: (Array<Point>) -> Boolean = {
            PageQuads.plausible(it, frame) &&
                PageQuads.area(it) <= MAX_PAGE_FRACTION * frameArea &&
                !PageEdges.cutsText(gray, it, scratch) &&
                PageEdges.beyondOf(gray, small, it, scratch) == PageEdges.Beyond.CLEAR
        }

        // Светлый стол того же тона, что бумага, сливается с листом в одно пятно (кадр 19:
        // светлое дерево над страницей) — сначала ищется лист без светлого чужого цвета с края.
        var corners = PaperColor.withoutForeignEdges(otsu, small, scratch)
            ?.let { quadFromMask(it, frame, scratch, whole) }
            ?: quadFromMask(otsu, frame, scratch, whole)

        if (corners == null) {
            val median = medianBrightness(blurred)
            val edges = Mat().also { scratch += it }
            Imgproc.Canny(blurred, edges, 0.66 * median, 1.33 * median)
            Imgproc.morphologyEx(edges, edges, Imgproc.MORPH_CLOSE, kernel)
            corners = quadFromMask(edges, frame, scratch, whole, paperSpot = false)
        }
        // Свой ход листа не нашёл — второе слово за обученной моделью углов (#1044). Она
        // смотрит на тот же уменьшенный кадр и проверяется так же.
        val found = corners ?: (if (allowLearned) LearnedCorners.find(small, scratch)?.let(::orderCorners)?.takeIf(whole) else null) ?: return null
        return found.map { Point(it.x / downscale, it.y / downscale) }.toTypedArray()
    }

    private fun quadFromMask(
        mask: Mat,
        frame: Size,
        scratch: MutableList<Mat>,
        accept: (Array<Point>) -> Boolean,
        paperSpot: Boolean = true,
    ): Array<Point>? {
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(
            mask, contours, Mat().also { scratch += it },
            Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE,
        )
        scratch.addAll(contours)
        // У пятна бумаги несколько догадок об углах, от плотной к охватывающей: отвергнутая
        // плотная — ещё не повод бросать пятно (кадр 18: четыре точки срезали угол листа с
        // текстом, а охватывающий четырёхугольник лист берёт целиком). Контур краёв — не
        // бумага, а что угодно (циферблат счётчика на кадре 15): охватывать его нечего, и у
        // него одна догадка, как прежде.
        return contours
            .sortedByDescending { Imgproc.contourArea(it) }
            .take(6)
            .firstNotNullOfOrNull { contour ->
                val quads = pageQuads(contour, frame, enclose = paperSpot)
                (if (paperSpot) quads else quads.take(1)).map(::orderCorners).firstOrNull(accept)
            }
    }

    private fun medianBrightness(gray: Mat): Double {
        val hist = Mat()
        Imgproc.calcHist(listOf(gray), MatOfInt(0), Mat(), hist, MatOfInt(256), MatOfFloat(0f, 256f))
        val half = gray.rows().toLong() * gray.cols() / 2
        var seen = 0L
        for (i in 0 until 256) {
            seen += hist.get(i, 0)[0].toLong()
            if (seen >= half) {
                hist.release()
                return i.toDouble().coerceAtLeast(10.0)
            }
        }
        hist.release()
        return 128.0
    }

    /**
     * Догадки об углах листа по одному пятну — от плотной к охватывающей: четыре точки самого
     * контура, четыре точки его выпуклой оболочки, наименьший охватывающий оболочку
     * четырёхугольник ([PageQuads.enclosing]) и повёрнутый прямоугольник.
     *
     * Охватывающий четырёхугольник — для листа, чей угол срезан краем кадра или загнут: там
     * у пятна пять-шесть вершин, и четыре точки контура отрезали угол вместе с текстом.
     */
    private fun pageQuads(contour: MatOfPoint, frame: Size, enclose: Boolean): List<Array<Point>> {
        val area = Imgproc.contourArea(contour)
        val frameArea = frame.width * frame.height
        if (area < MIN_PAGE_FRACTION * frameArea || area > MAX_PAGE_FRACTION * frameArea) return emptyList()

        val points = contour.toArray()
        val quads = ArrayList<Array<Point>>(4)
        val c2f = MatOfPoint2f(*points)
        try {
            fourCorners(c2f)?.let { quads += it }

            val hullIdx = MatOfInt()
            Imgproc.convexHull(contour, hullIdx)
            val hullPts = hullIdx.toArray().map { points[it] }.toTypedArray()
            hullIdx.release()
            val hull2f = MatOfPoint2f(*hullPts)
            try {
                fourCorners(hull2f)?.let { quads += it }
                if (enclose) PageQuads.enclosing(hull2f, frame)?.let { quads += it }
            } finally {
                hull2f.release()
            }

            val box = Imgproc.minAreaRect(c2f)
            val pts = arrayOfNulls<Point>(4)
            box.points(pts)
            pts.filterNotNull().toTypedArray().takeIf { it.size == 4 }?.let { quads += it }
        } finally {
            c2f.release()
        }
        return quads
    }

    private fun fourCorners(c2f: MatOfPoint2f): Array<Point>? {
        val arc = Imgproc.arcLength(c2f, true)
        for (eps in doubleArrayOf(0.02, 0.035, 0.05)) {
            val approx = MatOfPoint2f()
            Imgproc.approxPolyDP(c2f, approx, eps * arc, true)
            val pts = approx.toArray()
            approx.release()
            if (pts.size == 4) return pts
        }
        return null
    }

    private fun warp(rgba: Mat, corners: Array<Point>, scratch: MutableList<Mat>): Mat {
        val (tl, tr, br, bl) = corners
        val w = maxOf(distance(tl, tr), distance(bl, br)).toInt().coerceAtLeast(1)
        val h = maxOf(distance(tl, bl), distance(tr, br)).toInt().coerceAtLeast(1)

        val srcQuad = MatOfPoint2f(tl, tr, br, bl).also { scratch += it }
        val dstQuad = MatOfPoint2f(
            Point(0.0, 0.0), Point(w - 1.0, 0.0), Point(w - 1.0, h - 1.0), Point(0.0, h - 1.0),
        ).also { scratch += it }
        val transform = Imgproc.getPerspectiveTransform(srcQuad, dstQuad).also { scratch += it }
        val warped = Mat().also { scratch += it }
        Imgproc.warpPerspective(rgba, warped, transform, Size(w.toDouble(), h.toDouble()))
        return warped
    }

    private fun binarise(mat: Mat, scratch: MutableList<Mat>): Mat {
        val gray = Mat().also { scratch += it }
        Imgproc.cvtColor(mat, gray, Imgproc.COLOR_RGBA2GRAY)

        Imgproc.createCLAHE(2.0, Size(8.0, 8.0)).apply(gray, gray)
        val bw = Mat().also { scratch += it }
        Imgproc.adaptiveThreshold(
            gray, bw, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C, Imgproc.THRESH_BINARY, 15, 10.0,
        )
        val rgba = Mat().also { scratch += it }
        Imgproc.cvtColor(bw, rgba, Imgproc.COLOR_GRAY2RGBA)
        return rgba
    }

    private class Rule(val along: DoubleArray, val across: DoubleArray)

    private fun detectRules(
        gray: Mat,
        axis: Int,
        minSpanFrac: Double,
        kernel: Mat,
        scratch: MutableList<Mat>,
    ): List<Rule> {
        val w = gray.cols()
        val h = gray.rows()
        val bin = Mat().also { scratch += it }
        Imgproc.adaptiveThreshold(
            gray, bin, 255.0, Imgproc.ADAPTIVE_THRESH_MEAN_C, Imgproc.THRESH_BINARY_INV, 25, 15.0,
        )
        val op = Mat().also { scratch += it }
        Imgproc.morphologyEx(bin, op, Imgproc.MORPH_OPEN, kernel)
        val labels = Mat().also { scratch += it }
        val stats = Mat().also { scratch += it }
        val centroids = Mat().also { scratch += it }
        val n = Imgproc.connectedComponentsWithStats(op, labels, stats, centroids)
        val dim = if (axis == 0) w else h
        val rules = mutableListOf<Rule>()
        for (i in 1 until n) {
            val span = stats.get(i, if (axis == 0) Imgproc.CC_STAT_WIDTH else Imgproc.CC_STAT_HEIGHT)[0]
            if (span < minSpanFrac * dim) continue
            val mask = Mat().also { scratch += it }
            Core.compare(labels, Scalar(i.toDouble()), mask, Core.CMP_EQ)
            val pts = MatOfPoint().also { scratch += it }
            Core.findNonZero(mask, pts)
            val sum = HashMap<Int, DoubleArray>()
            for (p in pts.toArray()) {
                val along = (if (axis == 0) p.x else p.y).toInt()
                val across = if (axis == 0) p.y else p.x
                val acc = sum.getOrPut(along) { DoubleArray(2) }
                acc[0] += across
                acc[1] += 1.0
            }
            if (sum.size < 8) continue
            val keys = sum.keys.sorted()
            rules += Rule(
                DoubleArray(keys.size) { keys[it].toDouble() },
                DoubleArray(keys.size) { sum[keys[it]]!!.let { a -> a[0] / a[1] } },
            )
        }
        return rules
    }

    private fun evalRule(r: Rule, along: Double): Double {
        val a = r.along
        val last = a.size - 1
        if (along <= a[0]) return r.across[0]
        if (along >= a[last]) return r.across[last]
        var lo = 0
        var hi = last
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (a[mid] <= along) lo = mid else hi = mid
        }
        val t = (along - a[lo]) / (a[hi] - a[lo])
        return r.across[lo] + t * (r.across[hi] - r.across[lo])
    }

    /**
     * Страница, расправленная по линиям разлиновки, — или `null`: линий мало, или они изогнуты
     * меньше, чем на [minBend] страницы (ровному листу расправлять нечего, а углы у него есть).
     */
    private fun dewarpByTps(rgba: Mat, scratch: MutableList<Mat>, minBend: Double = 0.0): Mat? {
        val longSide = maxOf(rgba.rows(), rgba.cols()).toDouble()
        val s = if (longSide > RULE_DETECT_PX) RULE_DETECT_PX / longSide else 1.0
        val small = Mat().also { scratch += it }
        if (s < 1.0) Imgproc.resize(rgba, small, Size(rgba.cols() * s, rgba.rows() * s)) else rgba.copyTo(small)
        val w = small.cols()
        val h = small.rows()
        // Страница меньше ядер поиска линий — линий на ней не найти, а нулевое ядро OpenCV
        // отвергает исключением (проверка 28.11.2026: расправление теперь зовётся и на
        // вырезанном листе, а он бывает узкой полосой).
        if (w / 12 < 2 || h / 28 < 2) return null
        val gray = Mat().also { scratch += it }
        Imgproc.cvtColor(small, gray, Imgproc.COLOR_RGBA2GRAY)

        val hk =Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size((w / 12).toDouble(), 1.0)).also { scratch += it }
        val vk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, (h / 28).toDouble())).also { scratch += it }
        var hRules = detectRules(gray, 0, 0.30, hk, scratch)
        val vRules = detectRules(gray, 1, 0.10, vk, scratch)
        if (hRules.size < MIN_H_RULES || vRules.size < MIN_V_RULES) return null
        if (hRules.size > MAX_TPS_H) {
            val step = hRules.size.toDouble() / MAX_TPS_H
            hRules = (0 until MAX_TPS_H).map { hRules[(it * step).toInt()] }
        }

        val ti = hRules.map { it.across.average() }
        val sj = vRules.map { it.across.average() }
        val d = maxOf(w, h).toDouble()
        val n = ti.size * sj.size
        val tpx = DoubleArray(n); val tpy = DoubleArray(n)
        val obx = DoubleArray(n); val oby = DoubleArray(n)
        var k = 0
        for (i in hRules.indices) for (j in vRules.indices) {
            tpx[k] = sj[j] / d; tpy[k] = ti[i] / d
            obx[k] = evalRule(vRules[j], ti[i]) / d
            oby[k] = evalRule(hRules[i], sj[j]) / d
            k++
        }
        val fx = TpsField.fit(tpx, tpy, obx, TPS_SMOOTH)
        val fy = TpsField.fit(tpx, tpy, oby, TPS_SMOOTH)

        val yMin = ti.minOrNull() ?: 0.0
        val yMax = ti.maxOrNull() ?: h.toDouble()
        val fade = FADE_FRAC * h
        val maxDx = MAX_DISP_FRAC * w
        val maxDy = MAX_DISP_FRAC * h
        val xMax = (w - 1).toDouble()
        val yMaxPx = (h - 1).toDouble()

        val wd = maxOf(w / REMAP_DECIMATE, 2)
        val hd = maxOf(h / REMAP_DECIMATE, 2)
        val mapXs = Mat(hd, wd, CvType.CV_32F).also { scratch += it }
        val mapYs = Mat(hd, wd, CvType.CV_32F).also { scratch += it }
        val rowX = FloatArray(wd)
        val rowY = FloatArray(wd)
        var bend = 0.0
        for (id in 0 until hd) {
            val sy = id.toDouble() * (h - 1) / (hd - 1)
            val outside = when {
                sy < yMin -> yMin - sy
                sy > yMax -> sy - yMax
                else -> 0.0
            }
            val wgt = (1.0 - outside / fade).coerceIn(0.0, 1.0)
            for (jd in 0 until wd) {
                val sx = jd.toDouble() * (w - 1) / (wd - 1)
                val dx = (fx.eval(sx / d, sy / d) * d - sx).coerceIn(-maxDx, maxDx) * wgt
                val dy = (fy.eval(sx / d, sy / d) * d - sy).coerceIn(-maxDy, maxDy) * wgt
                bend = maxOf(bend, Math.abs(dx) / w, Math.abs(dy) / h)
                rowX[jd] = (sx + dx).coerceIn(0.0, xMax).toFloat()
                rowY[jd] = (sy + dy).coerceIn(0.0, yMaxPx).toFloat()
            }
            mapXs.put(id, 0, rowX)
            mapYs.put(id, 0, rowY)
        }
        if (bend < minBend) return null
        val mapX = Mat().also { scratch += it }
        val mapY = Mat().also { scratch += it }
        Imgproc.resize(mapXs, mapX, Size(rgba.cols().toDouble(), rgba.rows().toDouble()))
        Imgproc.resize(mapYs, mapY, Size(rgba.cols().toDouble(), rgba.rows().toDouble()))
        Core.multiply(mapX, Scalar(1.0 / s), mapX)
        Core.multiply(mapY, Scalar(1.0 / s), mapY)
        val out = Mat().also { scratch += it }
        Imgproc.remap(rgba, out, mapX, mapY, Imgproc.INTER_CUBIC, Core.BORDER_REPLICATE)
        return out
    }

    private fun whitenFinish(rgba: Mat, scratch: MutableList<Mat>): Mat {
        val bgr = Mat().also { scratch += it }
        Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)

        val gray0 = Mat().also { scratch += it }
        Imgproc.cvtColor(bgr, gray0, Imgproc.COLOR_BGR2GRAY)
        val ch = ArrayList<Mat>().also { Core.split(bgr, it) }.onEach { scratch += it }
        val minCh = Mat().also { scratch += it }
        Core.min(ch[0], ch[1], minCh)
        Core.min(minCh, ch[2], minCh)
        val glare = Mat().also { scratch += it }
        Core.inRange(minCh, Scalar(237.0), Scalar(255.0), glare)
        val glareG = Mat().also { scratch += it }
        Imgproc.threshold(gray0, glareG, 244.0, 255.0, Imgproc.THRESH_BINARY)
        Core.bitwise_and(glare, glareG, glare)
        val dk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0)).also { scratch += it }
        Imgproc.dilate(glare, glare, dk, Point(-1.0, -1.0), 2)
        keepBlankGlare(gray0, glare, scratch)
        val clean = Mat().also { scratch += it }
        if (Core.countNonZero(glare) > 0) Photo.inpaint(bgr, glare, clean, 5.0, Photo.INPAINT_TELEA) else bgr.copyTo(clean)

        val lab = Mat().also { scratch += it }
        Imgproc.cvtColor(clean, lab, Imgproc.COLOR_BGR2Lab)
        val lc = ArrayList<Mat>().also { Core.split(lab, it) }.onEach { scratch += it }
        Core.add(lc[1], Scalar(128.0 - medianOf(lc[1])), lc[1])
        Core.add(lc[2], Scalar(128.0 - medianOf(lc[2])), lc[2])
        Core.merge(lc, lab)
        val wb = Mat().also { scratch += it }
        Imgproc.cvtColor(lab, wb, Imgproc.COLOR_Lab2BGR)

        val gray = Mat().also { scratch += it }
        Imgproc.cvtColor(wb, gray, Imgproc.COLOR_BGR2GRAY)
        val grayF = Mat().also { scratch += it }
        gray.convertTo(grayF, CvType.CV_32F)
        val local = Mat().also { scratch += it }
        Imgproc.blur(grayF, local, Size(51.0, 51.0))
        val ink = Mat().also { scratch += it }
        Core.subtract(local, grayF, ink)
        Core.subtract(ink, Scalar(12.0), ink)
        ink.convertTo(ink, -1, 1.0 / 26.0)
        val hsv = Mat().also { scratch += it }
        Imgproc.cvtColor(wb, hsv, Imgproc.COLOR_BGR2HSV)
        val hc = ArrayList<Mat>().also { Core.split(hsv, it) }.onEach { scratch += it }
        val col = Mat().also { scratch += it }
        hc[1].convertTo(col, CvType.CV_32F)
        Core.subtract(col, Scalar(30.0), col)
        col.convertTo(col, -1, 1.0 / 30.0)
        val content = Mat().also { scratch += it }
        Core.max(ink, col, content)
        Imgproc.GaussianBlur(content, content, Size(0.0, 0.0), 1.0)
        Imgproc.threshold(content, content, 1.0, 1.0, Imgproc.THRESH_TRUNC)
        Imgproc.threshold(content, content, 0.0, 0.0, Imgproc.THRESH_TOZERO)

        val srcv = Mat().also { scratch += it }
        wb.convertTo(srcv, -1, 1.12, -25.0 * 1.12)
        val ublur = Mat().also { scratch += it }
        Imgproc.GaussianBlur(srcv, ublur, Size(0.0, 0.0), 1.2)
        Core.addWeighted(srcv, 1.30, ublur, -0.30, 0.0, srcv)

        val srcvF = Mat().also { scratch += it }
        srcv.convertTo(srcvF, CvType.CV_32F)
        val c3 = Mat().also { scratch += it }
        Imgproc.cvtColor(content, c3, Imgproc.COLOR_GRAY2BGR)
        val paperTerm = Mat().also { scratch += it }
        c3.convertTo(paperTerm, -1, 255.0)
        val whiteFull = Mat(c3.size(), c3.type(), Scalar.all(255.0)).also { scratch += it }
        Core.subtract(whiteFull, paperTerm, paperTerm)
        Core.multiply(srcvF, c3, srcvF)
        Core.add(srcvF, paperTerm, srcvF)
        val bgrOut = Mat().also { scratch += it }
        srcvF.convertTo(bgrOut, CvType.CV_8U)

        val hsv2 = Mat().also { scratch += it }
        Imgproc.cvtColor(bgrOut, hsv2, Imgproc.COLOR_BGR2HSV)
        val hc2 = ArrayList<Mat>().also { Core.split(hsv2, it) }.onEach { scratch += it }
        hc2[1].convertTo(hc2[1], -1, 1.7)
        Core.merge(hc2, hsv2)
        Imgproc.cvtColor(hsv2, bgrOut, Imgproc.COLOR_HSV2BGR)

        val bgray = Mat().also { scratch += it }
        Imgproc.cvtColor(bgrOut, bgray, Imgproc.COLOR_BGR2GRAY)
        val bsv = Mat().also { scratch += it }
        Imgproc.cvtColor(bgrOut, bsv, Imgproc.COLOR_BGR2HSV)
        val bsat = ArrayList<Mat>().also { Core.split(bsv, it) }.onEach { scratch += it }
        val runs = Mat().also { scratch += it }
        Imgproc.threshold(bgray, runs, 150.0, 255.0, Imgproc.THRESH_BINARY_INV)
        Imgproc.morphologyEx(runs, runs, Imgproc.MORPH_CLOSE, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(25.0, 1.0)).also { scratch += it })
        Imgproc.morphologyEx(runs, runs, Imgproc.MORPH_OPEN, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(22.0, 1.0)).also { scratch += it })
        val colored = Mat().also { scratch += it }
        Imgproc.threshold(bsat[1], colored, 45.0, 255.0, Imgproc.THRESH_BINARY)
        val prot = Mat().also { scratch += it }
        Core.max(runs, colored, prot)
        Imgproc.dilate(prot, prot, Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(27.0, 27.0)).also { scratch += it }, Point(-1.0, -1.0), 1)
        val bh = bgrOut.rows()
        val bw = bgrOut.cols()
        val border = Mat.zeros(bh, bw, CvType.CV_8U).also { scratch += it }
        val by = (BORDER_FRAC * bh).toInt().coerceAtLeast(1)
        val bx = (BORDER_FRAC * bw).toInt().coerceAtLeast(1)
        border.rowRange(0, by).setTo(Scalar(255.0))
        border.rowRange(bh - by, bh).setTo(Scalar(255.0))
        border.colRange(0, bx).setTo(Scalar(255.0))
        border.colRange(bw - bx, bw).setTo(Scalar(255.0))
        val garbage = Mat().also { scratch += it }
        Core.bitwise_not(prot, garbage)
        Core.bitwise_and(garbage, border, garbage)
        Imgproc.GaussianBlur(garbage, garbage, Size(0.0, 0.0), 5.0)
        val gf = Mat().also { scratch += it }
        garbage.convertTo(gf, CvType.CV_32F, 1.0 / 255.0)
        val gf3 = Mat().also { scratch += it }
        Imgproc.cvtColor(gf, gf3, Imgproc.COLOR_GRAY2BGR)
        val bf = Mat().also { scratch += it }
        bgrOut.convertTo(bf, CvType.CV_32F)
        val inv = Mat(gf3.size(), gf3.type(), Scalar.all(1.0)).also { scratch += it }
        Core.subtract(inv, gf3, inv)
        Core.multiply(bf, inv, bf)
        val wterm = Mat().also { scratch += it }
        gf3.convertTo(wterm, -1, 255.0)
        Core.add(bf, wterm, bf)
        bf.convertTo(bgrOut, CvType.CV_8U)

        // Whitening and border cleanup must not remove observed ink. Restore only pixels
        // with strong local contrast or chroma that the enhanced output has washed out.
        preserveObservedInk(bgr, bgrOut, scratch)
        val outRgba = Mat().also { scratch += it }
        Imgproc.cvtColor(bgrOut, outRgba, Imgproc.COLOR_BGR2RGBA)
        return outRgba
    }

    /**
     * Блик — пятно, где бумага пересвечена и текста под ним уже не видно. Светлое пятно, в
     * котором строки видны, бликом не считается (#1044, кадр 07 корпуса): на снимке монитора
     * самое светлое место экрана закрашивалось вместе с тонким серым текстом.
     */
    private fun keepBlankGlare(gray: Mat, glare: Mat, scratch: MutableList<Mat>) {
        if (Core.countNonZero(glare) == 0) return
        val ink = Mat().also { scratch += it }
        Imgproc.adaptiveThreshold(gray, ink, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C, Imgproc.THRESH_BINARY_INV, 15, 12.0)
        Core.bitwise_and(ink, glare, ink)
        val labels = Mat().also { scratch += it }
        val stats = Mat().also { scratch += it }
        val n = Imgproc.connectedComponentsWithStats(glare, labels, stats, Mat().also { scratch += it })
        if (n <= 1) return
        val inked = IntArray(n)
        val points = MatOfPoint().also { scratch += it }
        Core.findNonZero(ink, points)
        val label = IntArray(1)
        for (p in points.toArray()) {
            labels.get(p.y.toInt(), p.x.toInt(), label)
            inked[label[0]]++
        }
        for (i in 1 until n) {
            val area = stats.get(i, Imgproc.CC_STAT_AREA)[0]
            if (inked[i] > GLARE_MAX_INK * area) {
                val mask = Mat().also { scratch += it }
                Core.compare(labels, Scalar(i.toDouble()), mask, Core.CMP_EQ)
                glare.setTo(Scalar(0.0), mask)
            }
        }
    }

    internal fun preserveObservedInk(source: Mat, enhanced: Mat, scratch: MutableList<Mat>) {
        val gray = Mat().also { scratch += it }
        Imgproc.cvtColor(source, gray, Imgproc.COLOR_BGR2GRAY)
        val local = Mat().also { scratch += it }
        Imgproc.blur(gray, local, Size(21.0, 21.0))
        val contrast = Mat().also { scratch += it }
        Core.subtract(local, gray, contrast)
        val ink = Mat().also { scratch += it }
        Imgproc.threshold(contrast, ink, 14.0, 255.0, Imgproc.THRESH_BINARY)
        val hsv = Mat().also { scratch += it }
        Imgproc.cvtColor(source, hsv, Imgproc.COLOR_BGR2HSV)
        val sat = Mat().also { scratch += it }
        Core.extractChannel(hsv, sat, 1)
        val colorInk = Mat().also { scratch += it }
        Imgproc.threshold(sat, colorInk, 65.0, 255.0, Imgproc.THRESH_BINARY)
        Core.bitwise_or(ink, colorInk, ink)
        val outGray = Mat().also { scratch += it }
        Imgproc.cvtColor(enhanced, outGray, Imgproc.COLOR_BGR2GRAY)
        val lost = Mat().also { scratch += it }
        Core.subtract(outGray, gray, lost)
        Imgproc.threshold(lost, lost, 55.0, 255.0, Imgproc.THRESH_BINARY)
        Core.bitwise_and(ink, lost, lost)
        source.copyTo(enhanced, lost)
    }

    private fun medianOf(chan: Mat): Double {
        val hist = Mat()
        Imgproc.calcHist(listOf(chan), MatOfInt(0), Mat(), hist, MatOfInt(256), MatOfFloat(0f, 256f))
        val half = chan.total() / 2
        var seen = 0L
        for (b in 0 until 256) {
            seen += hist.get(b, 0)[0].toLong()
            if (seen >= half) {
                hist.release()
                return b.toDouble()
            }
        }
        hist.release()
        return 128.0
    }

    internal fun orderCorners(pts: Array<Point>): Array<Point> {
        val bySum = pts.sortedBy { it.x + it.y }
        val byDiff = pts.sortedBy { it.y - it.x }
        return arrayOf(bySum.first(), byDiff.first(), bySum.last(), byDiff.last())
    }

    internal fun distance(a: Point, b: Point): Double = Math.hypot(a.x - b.x, a.y - b.y)

    private const val DETECT_MAX_PX = 720.0

    private const val UPSCALE_TARGET = 2400

    private const val RULE_DETECT_PX = 1600.0

    private const val MIN_H_RULES = 6

    private const val MIN_V_RULES = 5

    private const val MAX_TPS_H = 10

    private const val TPS_SMOOTH = 2.0

    private const val FADE_FRAC = 0.10

    private const val MAX_DISP_FRAC = 0.12

    private const val BORDER_FRAC = 0.09

    private const val REMAP_DECIMATE = 8

    private const val ILLUMINATION_SIGMA = 90.0

    /** Доля различимых чернил, с которой светлое пятно — уже не блик, а страница с текстом. */
    private const val GLARE_MAX_INK = 0.01

    /**
     * С какого изгиба линий найденный по углам лист ещё расправляется по ним — доля стороны
     * страницы. Меньше — лист ровный, и выпрямление по углам уже всё сделало.
     *
     * На корпусе изогнутые таблицы после выпрямления по углам гнутся на 0,7% стороны (кадры 19
     * и 23: около 19 точек на странице в 2600) — это глазом видно, и чтение без расправления
     * теряло ячейки. Ровный лист по линиям даёт десятые доли процента.
     */
    private const val BENT_FRAC = 0.004

    private const val MIN_PAGE_FRACTION = 0.12

    private const val MAX_PAGE_FRACTION = 0.97
}
