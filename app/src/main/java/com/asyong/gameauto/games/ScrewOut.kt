package com.asyong.gameauto.games

import android.graphics.Bitmap
import android.graphics.Color
import com.asyong.gameauto.core.Env
import com.asyong.gameauto.core.Matcher
import com.asyong.gameauto.core.Pack
import com.asyong.gameauto.core.PackGame
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Screw Out 3D: Nut Sort Jam（Unico Studio，net.happywit.screw.out.jam）
 * 流程／彈窗／廣告／學習截圖都用通用的 PackGame；這裡只加「解謎」：
 * 範本包 games.screwout.solver.enabled = true 時，找螺絲顏色、配對上方盒子、點螺絲；
 * 卡住就旋轉模型，再卡就用金幣道具（coin 規則）。
 * 使用者決定：開額外盒子／失敗接關／過關加倍 的廣告都看；金幣只在卡關時用；只玩主線，活動與充值一律關掉。
 */
object ScrewOut : PackGame(
    "screwout", "Screw Out 3D", "net.happywit.screw.out.jam",
    "學習模式：自動截圖上傳給電腦分析；依範本包自動關充值／活動彈窗、按開始／下一關、看廣告開盒子／接關／加倍；" +
        "解謎（找螺絲顏色配對盒子）待實際畫面調整後開啟",
) {
    private data class Screw(val x: Int, val y: Int, val r: Int, val color: String)
    private var lastTap: Screw? = null
    private val blocked = HashMap<String, Long>()     // 點了沒反應的位置 → 冷卻到何時
    private var stuckTicks = 0
    private var rotations = 0
    private var lastProgressAt = 0L

    override fun reset() {
        super.reset()
        lastTap = null; blocked.clear(); stuckTicks = 0; rotations = 0; lastProgressAt = 0
    }

    override fun newLevel() {
        super.newLevel()
        blocked.clear(); lastTap = null; stuckTicks = 0; rotations = 0
    }

    override fun onEnterLevel(now: Long) { lastProgressAt = now }

    override suspend fun onLevel(env: Env, scr: Matcher.Screen, now: Long): Boolean {
        val solver = Pack.config(id, "solver") ?: return false
        if (!solver.optBoolean("enabled", false)) return false
        solve(env, scr, solver, now)
        return true
    }

    // ─────────────────────────── 解謎 ───────────────────────────

    /**
     * 解謎參數（範本包 games.screwout.solver，全部是螢幕比例）：
     *  area   [x0,y0,x1,y1]     模型所在區域（找螺絲的範圍）
     *  trays  [[x0,y0,x1,y1],…] 上方盒子（讀顏色）
     *  buffer [x0,y0,x1,y1]     暫放格區域；buffer_slots＝格數
     *  r_min / r_max            螺絲頭半徑（佔螢幕寬比例）
     *  sat_min / val_min        螺絲頭最低飽和度／亮度（0~1）
     *  colors {"red":[340,15], …} 各顏色的色相範圍（度）
     *  swipe  [x0,y0,x1,y1]     卡住時旋轉模型的滑動
     *  min_free                 暫放格至少要留幾格才肯放進去
     */
    private suspend fun solve(env: Env, scr: Matcher.Screen, cfg: JSONObject, now: Long) {
        val w = scr.fullW; val h = scr.fullH
        fun rect(key: String): IntArray? = cfg.optJSONArray(key)?.let { a -> IntArray(4) { i -> ((if (i % 2 == 0) w else h) * a.getDouble(i)).toInt() } }
        val palette = cfg.optJSONObject("colors") ?: return
        val area = rect("area") ?: return

        // 上方盒子的顏色
        val trayColors = HashSet<String>()
        cfg.optJSONArray("trays")?.let { a ->
            for (i in 0 until a.length()) {
                val t = a.getJSONArray(i)
                val r = IntArray(4) { k -> ((if (k % 2 == 0) w else h) * t.getDouble(k)).toInt() }
                dominantColor(scr.bmp, r, palette, cfg)?.let { trayColors.add(it) }
            }
        }
        // 暫放格剩幾格
        val slots = cfg.optInt("buffer_slots", 5)
        val used = rect("buffer")?.let { findScrews(scr.bmp, it, palette, cfg).size } ?: 0
        val free = (slots - used).coerceAtLeast(0)

        val screws = findScrews(scr.bmp, area, palette, cfg)
        // 上一顆點了之後還在原地 → 被擋住，30 秒內不點
        lastTap?.let { t ->
            if (screws.any { hypot((it.x - t.x).toDouble(), (it.y - t.y).toDouble()) < t.r && it.color == t.color }) {
                blocked[key(t)] = now + 30_000
                stuckTicks++
            } else {
                lastProgressAt = now; stuckTicks = 0; rotations = 0
                inc("拔螺絲")
            }
        }
        lastTap = null
        blocked.entries.removeAll { it.value < now }
        val candidates = screws.filter { blocked[key(it)] == null }

        val pick = candidates.firstOrNull { it.color in trayColors }
            ?: if (free > cfg.optInt("min_free", 2)) {
                // 沒有配對的：挑畫面上數量最多的顏色（比較快湊滿一盒）
                val byColor = candidates.groupBy { it.color }
                byColor.maxByOrNull { it.value.size }?.value?.firstOrNull()
            } else null

        env.status("解謎：螺絲 ${screws.size}、盒子 ${trayColors.joinToString("/")}、暫放剩 $free 格")
        if (pick != null) {
            env.log.line("  點螺絲 ${pick.color} 於 (${pick.x},${pick.y})（盒子：${trayColors.joinToString("/")}，暫放剩 $free 格，可點 ${candidates.size} 顆）")
            env.tap(pick.x, pick.y)
            lastTap = pick
            return
        }

        // 沒得點：旋轉模型；轉了 4 次還是沒有 → 用金幣道具（coin 規則）
        if (now - lastProgressAt > 6_000) {
            val sw = rect("swipe")
            if (rotations < 4 && sw != null) {
                rotations++
                env.log.line("  找不到可點的螺絲（共 ${screws.size} 顆、被擋 ${blocked.size} 顆），旋轉模型第 $rotations 次")
                env.swipe(sw[0], sw[1], sw[2], sw[3], 400)
                blocked.clear()
                return
            }
            val coin = Pack.rules(id).firstOrNull { it.kind == "coin" && ruleHit(scr, it) != null }
            if (coin != null && now - (lastRuleTap[coin.name] ?: 0) > 30_000) {
                lastRuleTap[coin.name] = now
                env.log.line("▶ 卡關，用金幣道具「${coin.name}」")
                env.log.shot(scr.bmp, "coin_${coin.name}")
                val hh = ruleHit(scr, coin)!!
                env.tap(hh.cx, hh.cy)
                inc("用金幣道具")
                rotations = 0
                return
            }
            if (now - lastProgressAt > 60_000) {
                env.log.line("⚠ 關卡 60 秒沒進展")
                env.log.shot(scr.bmp, "solver_stuck")
                lastProgressAt = now
            }
        }
    }

    private fun key(s: Screw) = "${s.x / 24},${s.y / 24}"

    /** 縮小後找飽和色的圓形色塊（螺絲頭），回傳原解析度座標 */
    private fun findScrews(bmp: Bitmap, r: IntArray, palette: JSONObject, cfg: JSONObject): List<Screw> {
        val k = 4   // 每 4 像素取樣一次
        val x0 = r[0].coerceIn(0, bmp.width - 1); val x1 = r[2].coerceIn(x0 + 1, bmp.width)
        val y0 = r[1].coerceIn(0, bmp.height - 1); val y1 = r[3].coerceIn(y0 + 1, bmp.height)
        val gw = (x1 - x0) / k; val gh = (y1 - y0) / k
        if (gw <= 2 || gh <= 2) return emptyList()
        val satMin = cfg.optDouble("sat_min", 0.45).toFloat()
        val valMin = cfg.optDouble("val_min", 0.35).toFloat()
        val hue = FloatArray(gw * gh); val mask = BooleanArray(gw * gh)
        val hsv = FloatArray(3)
        val row = IntArray(x1 - x0)
        for (gy in 0 until gh) {
            bmp.getPixels(row, 0, x1 - x0, x0, y0 + gy * k, x1 - x0, 1)
            for (gx in 0 until gw) {
                Color.colorToHSV(row[gx * k], hsv)
                if (hsv[1] >= satMin && hsv[2] >= valMin) { mask[gy * gw + gx] = true; hue[gy * gw + gx] = hsv[0] }
            }
        }
        val rMin = cfg.optDouble("r_min", 0.012) * bmp.width / k
        val rMax = cfg.optDouble("r_max", 0.04) * bmp.width / k
        val seen = BooleanArray(mask.size)
        val out = ArrayList<Screw>()
        val stack = IntArray(mask.size)
        for (i in mask.indices) {
            if (!mask[i] || seen[i]) continue
            var sp = 0; stack[sp++] = i; seen[i] = true
            var n = 0; var sx = 0L; var sy = 0L; var minX = gw; var maxX = 0; var minY = gh; var maxY = 0
            var hs = 0.0; var hc = 0.0
            while (sp > 0) {
                val p = stack[--sp]; val px = p % gw; val py = p / gw
                n++; sx += px; sy += py
                if (px < minX) minX = px; if (px > maxX) maxX = px; if (py < minY) minY = py; if (py > maxY) maxY = py
                val a = Math.toRadians(hue[p].toDouble()); hs += sin(a); hc += cos(a)
                for ((dx, dy) in NB) {
                    val nx = px + dx; val ny = py + dy
                    if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                    val q = ny * gw + nx
                    if (mask[q] && !seen[q] && abs(hue[q] - hue[p]).let { minOf(it, 360 - it) } < 25) { seen[q] = true; stack[sp++] = q }
                }
            }
            val bw = maxX - minX + 1; val bh = maxY - minY + 1
            val rad = (bw + bh) / 4.0
            if (rad < rMin || rad > rMax) continue
            val aspect = bw.toFloat() / bh
            if (aspect < 0.65f || aspect > 1.55f) continue
            if (n < 0.5 * bw * bh) continue          // 圓形約佔外框 78%
            var hm = Math.toDegrees(atan2(hs, hc)); if (hm < 0) hm += 360.0
            val name = colorName(hm.toFloat(), palette) ?: continue
            out.add(Screw(x0 + (sx / n).toInt() * k + k / 2, y0 + (sy / n).toInt() * k + k / 2, (rad * k).toInt(), name))
        }
        return out
    }

    private val NB = arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)

    private fun colorName(h: Float, palette: JSONObject): String? {
        for (name in palette.keys()) {
            val a = palette.optJSONArray(name) ?: continue
            val lo = a.getDouble(0).toFloat(); val hi = a.getDouble(1).toFloat()
            val inside = if (lo <= hi) h in lo..hi else (h >= lo || h <= hi)
            if (inside) return name
        }
        return null
    }

    private fun dominantColor(bmp: Bitmap, r: IntArray, palette: JSONObject, cfg: JSONObject): String? {
        val hsv = FloatArray(3); val cnt = HashMap<String, Int>()
        val satMin = cfg.optDouble("sat_min", 0.45).toFloat(); val valMin = cfg.optDouble("val_min", 0.35).toFloat()
        var y = r[1].coerceAtLeast(0)
        while (y < r[3].coerceAtMost(bmp.height)) {
            var x = r[0].coerceAtLeast(0)
            while (x < r[2].coerceAtMost(bmp.width)) {
                Color.colorToHSV(bmp.getPixel(x, y), hsv)
                if (hsv[1] >= satMin && hsv[2] >= valMin) colorName(hsv[0], palette)?.let { cnt[it] = (cnt[it] ?: 0) + 1 }
                x += 3
            }
            y += 3
        }
        return cnt.maxByOrNull { it.value }?.takeIf { it.value >= 20 }?.key
    }
}
