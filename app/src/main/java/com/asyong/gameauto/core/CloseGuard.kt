package com.asyong.gameauto.core

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs

/**
 * 「關閉彈窗」規則的防呆（v1.058）。
 *
 * 2026/12/30 Screw Out：通行證畫面上又疊了一層 $310 購買彈窗，背景變暗，但灰階比對分數不受變暗影響，
 * 「聖誕活動 ✕」照樣比到背景的 ✕（0.96）。點下去只點到遮罩，連點了 5 分鐘都關不掉。
 *
 *  1. 變暗檢查：比到的位置平均亮度不到範本平均亮度的 60% → 表示上面還疊著一層彈窗或教學遮罩，先不點，
 *     讓後面的規則有機會比到最上層的彈窗。連續 3 輪都只剩它可點才點一次（教學遮罩通常點哪裡都會往下走）。
 *     （實測：被蓋住時亮度比 0.09–0.25，正常時 0.95–1.08）
 *  2. 連點沒效：同一條規則連點 5 次、每次點之前的畫面都沒變 → 這條規則停用 90 秒，並按一次返回。
 */
class CloseGuard {
    companion object {
        private const val DIM_RATIO = 0.6f
        private const val DIM_TICKS = 3
        private const val STREAK_MAX = 5
        private const val BLOCK_MS = 90_000L
        private const val SAME_DIFF = 6
    }

    private val tplMean = HashMap<String, Float>()
    private val dimTicks = HashMap<String, Int>()
    private val blockedUntil = HashMap<String, Long>()
    private var streakRule = ""
    private var streak = 0
    private var streakSig: IntArray? = null

    fun reset() {
        dimTicks.clear(); blockedUntil.clear()
        streakRule = ""; streak = 0; streakSig = null
    }

    /** 這條規則目前是不是被停用（連點沒效之後的 90 秒） */
    fun blocked(r: Pack.Rule, now: Long): Boolean = now < (blockedUntil[r.name] ?: 0L)

    /** 比到位置的亮度 ÷ 範本亮度；讀不到範本回傳 1 */
    private fun brightness(scr: Matcher.Screen, h: Hit, r: Pack.Rule): Float {
        val m = tplMean.getOrPut(r.tpl.path) {
            val g = Matcher.gray(r.tpl.path)
            if (g == null || g.px.isEmpty()) -1f else g.px.average().toFloat()
        }
        if (m <= 1f) return 1f
        val c = scr.meanRgb(h.cx, h.cy, h.w / 2, h.h / 2)
        return (0.299f * c[0] + 0.587f * c[1] + 0.114f * c[2]) / m
    }

    /** true＝這輪先不要點（按鈕被變暗，上面可能還有一層彈窗） */
    fun dimSkip(env: Env, scr: Matcher.Screen, h: Hit, r: Pack.Rule): Boolean {
        val ratio = brightness(scr, h, r)
        if (ratio >= DIM_RATIO) { dimTicks.remove(r.name); return false }
        val n = (dimTicks[r.name] ?: 0) + 1
        val pct = (ratio * 100).toInt()
        if (n >= DIM_TICKS) {
            dimTicks.remove(r.name)
            env.log.line("  「${r.name}」被變暗（亮度 $pct%），連續 $n 輪都沒有別的可點，還是點一次")
            return false
        }
        dimTicks[r.name] = n
        if (n == 1) env.log.line("  「${r.name}」比到了但被變暗（亮度只有範本的 $pct%，上面可能還疊著彈窗），先不點")
        return true
    }

    /**
     * 準備點某條 close 規則前呼叫。回傳 true＝連點都沒效，這次不點：已停用這條規則 90 秒並按了返回。
     */
    fun beforeTap(env: Env, scr: Matcher.Screen, r: Pack.Rule, now: Long): Boolean {
        val sig = signature(scr.bmp)
        val prev = streakSig
        streak = if (r.name == streakRule && prev != null && diff(prev, sig) <= SAME_DIFF) streak + 1 else 1
        streakRule = r.name
        streakSig = sig
        if (streak < STREAK_MAX) return false
        blockedUntil[r.name] = now + BLOCK_MS
        env.log.line("⚠ 「${r.name}」已經連點 ${streak - 1} 次，畫面都沒變 → 這條規則停用 ${BLOCK_MS / 1000} 秒，改按一次返回")
        env.log.shot(scr.bmp, "close_stuck_${r.name}")
        env.back()
        streak = 0; streakRule = ""; streakSig = null
        return true
    }

    /** 有別的動作（點了別的規則、進入關卡）→ 連點與變暗計數歸零 */
    fun other() {
        streak = 0; streakRule = ""; streakSig = null
        dimTicks.clear()
    }

    private fun signature(bmp: Bitmap): IntArray {
        val w = 24; val h = 52
        val s = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h); s.getPixels(px, 0, w, 0, 0, w, h)
        if (s != bmp) s.recycle()
        return IntArray(px.size) { val c = px[it]; (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10 }
    }

    private fun diff(a: IntArray, b: IntArray): Long {
        if (a.size != b.size) return Long.MAX_VALUE
        var d = 0L
        for (i in a.indices) d += abs(a[i] - b[i])
        return d / a.size
    }
}
