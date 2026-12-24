package com.asyong.gameauto.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 灰階影像（0..255 浮點），用來做模板比對 */
class Gray(val w: Int, val h: Int, val px: FloatArray) {
    operator fun get(x: Int, y: Int) = px[y * w + x]
}

/** 比對結果：分數、中心點與大小（皆為原始螢幕座標） */
data class Hit(val name: String, val score: Float, val cx: Int, val cy: Int, val w: Int, val h: Int)

/** 模板：assets/<path>.png，refWidth = 切模板時那張截圖的寬度，region = 搜尋範圍（螢幕寬高比例 x0,y0,x1,y1） */
data class Tpl(val path: String, val refWidth: Float, val region: FloatArray)

/**
 * 模板比對：截圖與模板都轉灰階、用區域平均縮到寬 WORK_W，再用正規化相關係數（同 OpenCV TM_CCOEFF_NORMED）比對。
 * 遊戲介面隨螢幕寬度等比縮放，所以縮到同一寬度後可以直接比，不同解析度手機通用。
 */
object Matcher {
    const val WORK_W = 360
    private val SCALES = floatArrayOf(0.95f, 1.0f, 1.05f)

    private lateinit var appCtx: Context
    private val raw = HashMap<String, Gray>()
    private val scaled = HashMap<String, Gray>()

    fun init(ctx: Context) { appCtx = ctx.applicationContext }

    /** 範本包更新後清掉快取，下次比對重新讀檔 */
    @Synchronized
    fun clearCache() { raw.clear(); scaled.clear() }

    @Synchronized
    private fun rawTpl(path: String): Gray? {
        raw[path]?.let { return it }
        return try {
            (Pack.file("$path.png")?.inputStream() ?: appCtx.assets.open("$path.png")).use { ins ->
                val bmp = BitmapFactory.decodeStream(ins)
                val g = toGray(bmp)
                bmp.recycle()
                raw[path] = g
                g
            }
        } catch (e: Exception) { null }
    }

    /** 讀原始範本圖（灰階，不縮放）；範本包優先、沒有就用內建 assets */
    fun gray(path: String): Gray? = rawTpl(path)

    @Synchronized
    private fun scaledTpl(t: Tpl, s: Float): Gray? {
        val key = "${t.path}@${t.refWidth}@$s"
        scaled[key]?.let { return it }
        val g0 = rawTpl(t.path) ?: return null
        val f = WORK_W / t.refWidth * s
        val g = resizeArea(g0, max(4, (g0.w * f).roundToInt()), max(4, (g0.h * f).roundToInt()))
        scaled[key] = g
        return g
    }

    fun toGray(bmp: Bitmap): Gray {
        val w = bmp.width
        val h = bmp.height
        val ints = IntArray(w * h)
        bmp.getPixels(ints, 0, w, 0, 0, w, h)
        val px = FloatArray(w * h)
        for (i in ints.indices) {
            val c = ints[i]
            px[i] = 0.299f * ((c shr 16) and 0xff) + 0.587f * ((c shr 8) and 0xff) + 0.114f * (c and 0xff)
        }
        return Gray(w, h, px)
    }

    /** 區域平均縮圖（效果同 OpenCV INTER_AREA） */
    fun resizeArea(src: Gray, nw: Int, nh: Int): Gray {
        val out = FloatArray(nw * nh)
        val fx = src.w.toFloat() / nw
        val fy = src.h.toFloat() / nh
        for (y in 0 until nh) {
            val sy0 = min(src.h - 1, floor(y * fy).toInt())
            val sy1 = max(sy0 + 1, min(src.h, floor((y + 1) * fy).toInt()))
            for (x in 0 until nw) {
                val sx0 = min(src.w - 1, floor(x * fx).toInt())
                val sx1 = max(sx0 + 1, min(src.w, floor((x + 1) * fx).toInt()))
                var s = 0f
                for (yy in sy0 until sy1) {
                    val row = yy * src.w
                    for (xx in sx0 until sx1) s += src.px[row + xx]
                }
                out[y * nw + x] = s / ((sy1 - sy0) * (sx1 - sx0))
            }
        }
        return Gray(nw, nh, out)
    }

    /** 一次截圖的工作影像 */
    class Screen(val bmp: Bitmap) {
        val fullW = bmp.width
        val fullH = bmp.height
        private val work: Gray
        private val k: Float
        init {
            val full = toGray(bmp)
            work = resizeArea(full, WORK_W, (fullH * WORK_W.toFloat() / fullW).roundToInt())
            k = fullW.toFloat() / WORK_W
        }

        /** 回傳最佳比對；模板不存在或區域太小時分數為 0 */
        fun find(name: String, t0: Tpl): Hit {
            val ov = Pack.override(t0.path)
            val t = if (ov == null) t0 else Tpl(t0.path, ov.first ?: t0.refWidth, ov.second ?: t0.region)
            val adj = ov?.third ?: 0f
            val r = t.region
            val x0 = (r[0] * work.w).toInt().coerceIn(0, work.w)
            val y0 = (r[1] * work.h).toInt().coerceIn(0, work.h)
            val x1 = (r[2] * work.w).toInt().coerceIn(0, work.w)
            val y1 = (r[3] * work.h).toInt().coerceIn(0, work.h)
            var best = Hit(name, 0f, 0, 0, 0, 0)
            for (s in SCALES) {
                val g = scaledTpl(t, s) ?: continue
                if (x1 - x0 < g.w || y1 - y0 < g.h) continue
                val (score, bx, by) = ncc(work, x0, y0, x1, y1, g)
                if (score > best.score) {
                    best = Hit(name, score,
                        ((bx + g.w / 2f) * k).roundToInt(), ((by + g.h / 2f) * k).roundToInt(),
                        (g.w * k).roundToInt(), (g.h * k).roundToInt())
                }
            }
            if (adj != 0f && best.score > 0f) best = best.copy(score = best.score + adj)
            return best
        }

        /** 原尺寸座標一塊區域的平均 RGB */
        fun meanRgb(cx: Int, cy: Int, halfW: Int, halfH: Int): IntArray {
            var r = 0L; var g = 0L; var b = 0L; var n = 0L
            val xs = max(0, cx - halfW); val xe = min(fullW - 1, cx + halfW)
            val ys = max(0, cy - halfH); val ye = min(fullH - 1, cy + halfH)
            var y = ys
            while (y <= ye) {
                var x = xs
                while (x <= xe) {
                    val c = bmp.getPixel(x, y)
                    r += (c shr 16) and 0xff; g += (c shr 8) and 0xff; b += c and 0xff; n++
                    x += 3
                }
                y += 3
            }
            if (n == 0L) return intArrayOf(0, 0, 0)
            return intArrayOf((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
        }

        fun isGreen(h: Hit): Boolean {
            val c = meanRgb(h.cx, h.cy, h.w / 2, h.h / 2)
            return c[1] > c[0] + 30 && c[1] > c[2] + 30
        }

        fun isBlue(h: Hit): Boolean {
            val c = meanRgb(h.cx, h.cy, h.w / 2, h.h / 2)
            return c[2] > c[0] + 40 && c[2] > c[1]
        }
        fun isRed(h: Hit): Boolean {
            val c = meanRgb(h.cx, h.cy, h.w / 2, h.h / 2)
            return c[0] > c[1] + 40 && c[0] > c[2] + 40
        }
    }

    /** 正規化相關係數；回傳 (分數, 左上x, 左上y)（工作影像座標） */
    private fun ncc(img: Gray, x0: Int, y0: Int, x1: Int, y1: Int, t: Gray): Triple<Float, Int, Int> {
        val n = t.w * t.h
        var tMean = 0f
        for (v in t.px) tMean += v
        tMean /= n
        val tz = FloatArray(n)
        var tVar = 0f
        for (i in 0 until n) { tz[i] = t.px[i] - tMean; tVar += tz[i] * tz[i] }
        // 模板本身太平（幾乎單色）無法比對
        if (tVar <= n * 4f) return Triple(0f, x0, y0)

        val rw = x1 - x0
        val rh = y1 - y0
        val iw = rw + 1
        val sum = DoubleArray(iw * (rh + 1))
        val sq = DoubleArray(iw * (rh + 1))
        for (y in 0 until rh) {
            var rs = 0.0; var rq = 0.0
            for (x in 0 until rw) {
                val v = img[x0 + x, y0 + y].toDouble()
                rs += v; rq += v * v
                sum[(y + 1) * iw + x + 1] = sum[y * iw + x + 1] + rs
                sq[(y + 1) * iw + x + 1] = sq[y * iw + x + 1] + rq
            }
        }
        var best = -2f; var bx = x0; var by = y0
        for (y in 0..(rh - t.h)) {
            for (x in 0..(rw - t.w)) {
                val a = y * iw + x
                val b = y * iw + x + t.w
                val c = (y + t.h) * iw + x
                val d = (y + t.h) * iw + x + t.w
                val s = sum[d] - sum[b] - sum[c] + sum[a]
                val q = sq[d] - sq[b] - sq[c] + sq[a]
                val iVar = q - s * s / n
                // 畫面這一塊幾乎單色（例如草地、純色背景）：標準差 < 2 灰階就跳過，
                // 否則極小的變異數會把捨入誤差放大成假的高分（曾出現 3.83）
                if (iVar <= n * 4.0) continue
                var num = 0.0
                var ti = 0
                for (ty in 0 until t.h) {
                    val row = (y0 + y + ty) * img.w + x0 + x
                    for (tx in 0 until t.w) num += (tz[ti++] * img.px[row + tx]).toDouble()
                }
                val score = (num / sqrt(tVar.toDouble() * iVar)).toFloat().coerceIn(-1f, 1f)
                if (score > best) { best = score; bx = x0 + x; by = y0 + y }
            }
        }
        return Triple(max(0f, best), bx, by)
    }
}
