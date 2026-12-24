package com.asyong.gameauto.games

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import com.asyong.gameauto.core.Env
import com.asyong.gameauto.core.Gray
import com.asyong.gameauto.core.Matcher
import com.asyong.gameauto.core.Pack
import com.asyong.gameauto.core.PackGame
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Screw Out 3D: Nut Sort Jam（Unico Studio，net.happywit.screw.out.jam）
 * 流程／彈窗／廣告／學習截圖都用通用的 PackGame；這裡只加「解謎」：
 * 範本包 games.screwout.solver.enabled = true 時（保守版，使用者 2026-12-22 確認）：
 *  - 讀上方盒子框的顏色；在模型區找「顏色很純、大小剛好、圓／橢圓」的色塊＝螺絲頭（白色另外找）
 *  - 只點跟盒子同色的螺絲，暫放格不用；點完下一輪確認那顆有沒有不見，沒反應 30 秒內不再點
 *  - 沒得點 → 旋轉模型；轉 4 次還沒有 → 停下來截圖（卡關才用金幣道具 coin 規則）
 *  - 每一下都記錄成功／失敗，每 30 秒存一張標記圖，給每日排程任務調整範本包的顏色參考值
 * 演算法在電腦上的 Python 版：tools/screwout_detect.py（兩邊要保持一致）。
 * 使用者決定：開額外盒子／失敗接關／過關加倍 的廣告都看；金幣只在卡關時用；只玩主線，活動與充值一律關掉。
 */
object ScrewOut : PackGame(
    "screwout", "Screw Out 3D", "net.happywit.screw.out.jam",
    "學習模式：自動截圖上傳給電腦分析；依範本包自動關充值／活動彈窗、按開始／下一關、看廣告開盒子／接關／加倍；" +
        "解謎：找跟盒子同色的螺絲來點（不用暫放格），點完確認有沒有拔掉；找不到就旋轉模型",
) {
    private data class Screw(val x: Int, val y: Int, val r: Int, val color: String)
    private var lastTap: Screw? = null
    // 點下去當時的盒子／暫放格狀態，用來判斷螺絲飛去哪裡（進盒子＝顏色對；進暫放格＝顏色錯或刻意放）
    private var tapTrays: List<Pair<String?, Int>> = emptyList()
    private var tapBuf = -1
    private var tapDump = false
    private var curTrays: List<Pair<String?, Int>> = emptyList()
    private var curBuf = -1
    private val boxByColor = HashMap<String, Int>()
    private val bufByColor = HashMap<String, Int>()
    private fun setTap(sc: Screw, dump: Boolean) { lastTap = sc; tapTrays = curTrays; tapBuf = curBuf; tapDump = dump }
    private var lastMarkShot = 0L
    private val okByColor = HashMap<String, Int>()
    private val failByColor = HashMap<String, Int>()
    private val blocked = HashMap<String, Long>()     // 點了沒反應的位置 → 冷卻到何時
    private var stuckTicks = 0
    private var rotations = 0
    private var lastProgressAt = 0L
    // 探測模式：螺絲跟零件同色（例：黃螺絲在黃色零件上）時顏色分不出來，在同色區塊上逐點試點，看盒子有沒有多一顆
    private var probeQueue = ArrayDeque<IntArray>()
    private var probeColor: String? = null
    private var probeSig: String? = null
    private var probeDone = false
    private var probeTaps = 0
    private val failCount = HashMap<String, Int>()   // 同一顆點不掉的次數 → 越來越久不再點

    override fun reset() {
        super.reset()
        lastTap = null; blocked.clear(); stuckTicks = 0; rotations = 0; lastProgressAt = 0
        endProbe(); probeDone = false; failCount.clear()
        lastMarkShot = 0; okByColor.clear(); failByColor.clear(); boxByColor.clear(); bufByColor.clear()
        coins = -1; coinPrev = -1; spendMode = null
    }

    override fun summary(): String {
        val base = super.summary()
        if (okByColor.isEmpty() && failByColor.isEmpty()) return base
        val cols = (okByColor.keys + failByColor.keys).toSortedSet()
        val c2 = (boxByColor.keys + bufByColor.keys).toSortedSet()
        return base + "；解謎 " + cols.joinToString("、") { "$it ${okByColor[it] ?: 0}/${(okByColor[it] ?: 0) + (failByColor[it] ?: 0)}" } +
            (if (c2.isEmpty()) "" else "；顏色正確（進盒子/進暫放格）" + c2.joinToString("、") { "$it ${boxByColor[it] ?: 0}/${bufByColor[it] ?: 0}" })
    }

    override fun newLevel() {
        super.newLevel()
        blocked.clear(); lastTap = null; stuckTicks = 0; rotations = 0
        endProbe(); probeDone = false; failCount.clear()
    }

    private fun endProbe() { probeQueue.clear(); probeColor = null; probeSig = null; probeTaps = 0 }

    override fun onEnterLevel(now: Long) { lastProgressAt = now }

    // ─────────────────────────── 金幣 ───────────────────────────
    // 使用者 2026-12-24：金幣超過 1000 → 暫放格塞滿時直接點左邊花 190；
    // 花到少於 200 → 改回先點右邊 +100 廣告 3 次再花 190（中間 200~1000 維持目前的模式）
    // 範本包 games.screwout.solver.coin：{"ad":廣告規則名稱,"spend":花金幣規則名稱,"spend_above":1000,"ad_below":200}
    private var coins = -1          // 最近一次確認的金幣數（-1＝還不知道）
    private var coinPrev = -1       // 關卡畫面上一次讀到的值（連續兩次一樣才採用，避免金幣動畫中讀錯）
    private var spendMode: Boolean? = null   // true＝直接花金幣、false＝先看廣告、null＝還不知道金幣
    private var coinScr: Matcher.Screen? = null
    private var coinScrVal = -1

    private fun noteCoins(env: Env, v: Int, cfg: JSONObject?) {
        coins = v
        val c = cfg?.optJSONObject("coin") ?: return
        val above = c.optInt("spend_above", 1000); val below = c.optInt("ad_below", 200)
        val old = spendMode
        spendMode = when {
            v > above -> true
            v < below -> false
            else -> old ?: false
        }
        if (spendMode != old) env.log.line(if (spendMode == true) "💰 金幣 $v > $above → 暫放格塞滿時直接花 190 清掉"
            else "💰 金幣 $v${if (v < below) " < $below" else ""} → 暫放格塞滿時先看 3 次 +100 廣告再花 190")
    }

    override fun ruleOverride(env: Env, scr: Matcher.Screen, r: Pack.Rule): Boolean? {
        val cfg = Pack.config(id, "solver") ?: return null
        val c = cfg.optJSONObject("coin") ?: return null
        val isAd = r.name == c.optString("ad"); val isSpend = r.name == c.optString("spend")
        if (!isAd && !isSpend) return null
        // 彈窗上方也看得到金幣（變暗），讀得到就直接用（同一張截圖只讀一次）
        if (coinScr !== scr) { coinScr = scr; coinScrVal = readCoins(scr.bmp) ?: -1; if (coinScrVal >= 0) noteCoins(env, coinScrVal, cfg) }
        return when (spendMode) {
            true -> if (isAd) false else true
            else -> null
        }
    }

    /**
     * 讀左上角金幣數字：白字取亮的像素 → 連通區塊 → 每個數字縮成 12×18 跟範本（screwout/tpl/coin_digits，0~9 橫排）比對。
     * 被切到（碰到右邊界）、逗號後面不是 3 位數、比對差太多 → 回傳 null（金幣飛進來的動畫中常見）。
     */
    private fun readCoins(bmp: Bitmap): Int? {
        val strip = Matcher.gray("screwout/tpl/coin_digits") ?: return null
        if (strip.w < 120 || strip.h < 18) return null
        val W = bmp.width; val H = bmp.height; val s = W / 1220.0
        val x0 = (0.10 * W).toInt(); val x1 = (0.235 * W).toInt()
        val y0 = (118 * s).toInt(); val y1 = min(H, (220 * s).toInt())
        val rw = x1 - x0; val rh = y1 - y0
        if (rw <= 0 || rh <= 0) return null
        val px = IntArray(rw * rh); bmp.getPixels(px, 0, rw, x0, y0, rw, rh)
        val mn = IntArray(px.size) { val c = px[it]; minOf((c shr 16) and 255, (c shr 8) and 255, c and 255) }
        val srt = mn.copyOf(); srt.sort()
        val thr = max(120, (0.78 * srt[min(srt.size - 1, (srt.size * 0.995).toInt())]).toInt())
        val lab = IntArray(px.size) { if (mn[it] >= thr) 0 else -1 }
        data class Comp(var x0: Int, var y0: Int, var x1: Int, var y1: Int, val pts: ArrayList<Int>)
        val comps = ArrayList<Comp>()
        val stack = ArrayDeque<Int>()
        for (i in px.indices) {
            if (lab[i] != 0) continue
            val id = comps.size + 1; val cp = Comp(rw, rh, -1, -1, ArrayList()); comps.add(cp)
            lab[i] = id; stack.addLast(i)
            while (stack.isNotEmpty()) {
                val q = stack.removeLast(); val qx = q % rw; val qy = q / rw
                cp.pts.add(q)
                if (qx < cp.x0) cp.x0 = qx; if (qx > cp.x1) cp.x1 = qx; if (qy < cp.y0) cp.y0 = qy; if (qy > cp.y1) cp.y1 = qy
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = qx + dx; val ny = qy + dy
                    if (nx < 0 || ny < 0 || nx >= rw || ny >= rh) continue
                    val j = ny * rw + nx
                    if (lab[j] == 0) { lab[j] = id; stack.addLast(j) }
                }
            }
        }
        val good = comps.filter { it.pts.size >= 15 * s * s }.sortedBy { it.x0 }
        if (good.isEmpty()) return null
        val hmax = good.maxOf { it.y1 - it.y0 + 1 }
        val isDigit = { c: Comp -> val h = c.y1 - c.y0 + 1; h > 0.6 * hmax && h > 20 * s }
        val digs = good.filter(isDigit)
        if (digs.isEmpty() || digs.size > 7) return null
        val mid = digs.map { (it.y0 + it.y1) / 2.0 }.average()
        val sb = StringBuilder()
        var worst = 0.0
        for (c in good) {
            if (isDigit(c)) {
                if (c.x1 >= rw - 2) return null
                val gw = c.x1 - c.x0 + 1; val gh = c.y1 - c.y0 + 1
                val g = FloatArray(gw * gh)
                for (q in c.pts) g[(q / rw - c.y0) * gw + (q % rw - c.x0)] = 1f
                val small = Matcher.resizeArea(Gray(gw, gh, g), 12, 18)
                var best = -1; var bd = Double.MAX_VALUE
                for (d in 0..9) {
                    var e = 0.0
                    for (yy in 0 until 18) for (xx in 0 until 12) {
                        val diff = small.px[yy * 12 + xx] - strip[d * 12 + xx, yy] / 255f
                        e += diff * diff
                    }
                    e /= 216.0
                    if (e < bd) { bd = e; best = d }
                }
                worst = max(worst, bd); sb.append(('0' + best))
            } else if ((c.y0 + c.y1) / 2.0 > mid) sb.append(',')
        }
        val t = sb.toString().trim(',')
        if (worst > 0.04 || t.isEmpty()) return null
        val parts = t.split(',')
        if (parts.size > 1 && parts.drop(1).any { it.length != 3 }) return null
        return t.replace(",", "").toIntOrNull()
    }

    override suspend fun onLevel(env: Env, scr: Matcher.Screen, now: Long): Boolean {
        // 關卡畫面每輪讀金幣：連續兩次一樣才算數
        val cfg0 = Pack.config(id, "solver")
        if (cfg0?.optJSONObject("coin") != null) {
            val v = readCoins(scr.bmp) ?: -1
            if (v >= 0 && v == coinPrev && v != coins) noteCoins(env, v, cfg0)
            coinPrev = v
        }
        val solver = Pack.config(id, "solver") ?: return false
        if (!solver.optBoolean("enabled", false)) return false
        solve(env, scr, solver, now)
        return true
    }

    // ─────────────────────────── 解謎 ───────────────────────────

    /**
     * 解謎參數（範本包 games.screwout.solver；座標都是螢幕比例，顏色是 RGB）：
     *  box_x [x…]                     4 個盒子中心
     *  box_strips [[dx0,dx1,y0,y1]…]   盒子框取樣區（dx 相對盒子中心）
     *  frame_colors {名稱:[r,g,b]}     盒子框顏色；frame_dist＝最大 Lab 距離
     *  screw_colors {名稱:[[r,g,b]…]}  螺絲頭顏色樣本；screw_dist＝最大 Lab 距離
     *  area [x0,y0,x1,y1]              找螺絲的範圍；exclude [[x0,y0,x1,y1]…] 排除區（左上計數器等）
     *  sat_min / sat_min_orange        鮮豔色最低飽和度（0~255；橘色色相另外設，避免木塊）
     *  r_min / r_max                   螺絲頭半徑（1220 寬時的像素）
     *  swipe [x0,y0,x1,y1]             旋轉模型的滑動
     */
    private suspend fun solve(env: Env, scr: Matcher.Screen, cfg: JSONObject, now: Long) {
        val bmp = scr.bmp
        val trayInfo = trayColors(bmp, cfg)
        val trays = trayInfo.map { it.first }
        val fills = trayInfo.map { it.second }
        val screws = findScrews(bmp, cfg)
        val buf = bufferCount(bmp, cfg)
        curTrays = trayInfo; curBuf = buf

        // 上一顆點完還在原地 → 沒拔掉（被擋住或認錯）
        lastTap?.let { t ->
            val still = screws.any { hypot((it.x - t.x).toDouble(), (it.y - t.y).toDouble()) < t.r * 1.2 && it.color == t.color }
            if (still) {
                val n = (failCount[key(t)] ?: 0) + 1
                failCount[key(t)] = n
                val sec = minOf(300, 30 shl minOf(n - 1, 4))
                blocked[key(t)] = now + sec * 1000L
                failByColor[t.color] = (failByColor[t.color] ?: 0) + 1
                stuckTicks++
                env.log.line("    ✖ ${t.color} (${t.x},${t.y}) 沒拔掉（第 $n 次），$sec 秒內不再點")
            } else {
                okByColor[t.color] = (okByColor[t.color] ?: 0) + 1
                lastProgressAt = now; stuckTicks = 0; rotations = 0; probeDone = false
                inc("拔螺絲")
                okSinceRotate++
                // 飛去哪裡：暫放格多一顆＝進暫放格；同色盒子多一顆或換盒子＝進盒子。
                // v1.055：看起來進了暫放格時，螺絲可能還在飛（剛好飛過暫放格那排），等 1 秒再截一張確認
                var trayNow = trayInfo; var bufNow = buf; var shot2: Bitmap? = null
                if (tapBuf >= 0 && buf > tapBuf && !tapDump) {
                    delay(1000)
                    shot2 = env.freshShot()
                    shot2?.let { b2 -> trayNow = trayColors(b2, cfg); bufNow = bufferCount(b2, cfg); curTrays = trayNow; curBuf = bufNow }
                }
                // 點的那個顏色的盒子：數量變多，或（原本已 2 顆）換成別的盒子＝這顆進盒子了
                val ti = tapTrays.indexOfFirst { it.first == t.color }
                val colorInBox = ti >= 0 && ti < trayNow.size && trayNow[ti].first != null &&
                    ((trayNow[ti].first == t.color && trayNow[ti].second > tapTrays[ti].second) || trayNow[ti].first != t.color)
                val toBuf = tapBuf >= 0 && bufNow > tapBuf && !colorInBox
                val toBox = !toBuf && (colorInBox || (tapTrays.isNotEmpty() && trayNow.all { it.first != null } &&
                    (trayNow.map { it.first } != tapTrays.map { it.first } || trayNow.sumOf { it.second } > tapTrays.sumOf { it.second })))
                val where = when {
                    toBuf && tapDump -> "進暫放格（刻意放）"
                    toBuf -> { bufByColor[t.color] = (bufByColor[t.color] ?: 0) + 1; inc("顏色認錯"); "⚠ 進了暫放格（顏色認錯，盒子 ${tapTrays.joinToString("/") { "${it.first}${it.second}" }}，暫放 $tapBuf→$bufNow${if (shot2 != null) "，1 秒後再確認" else ""}）" }
                    toBox -> { if (!tapDump) boxByColor[t.color] = (boxByColor[t.color] ?: 0) + 1; if (shot2 != null) "進盒子（1 秒後再確認，原本以為進暫放格）" else "進盒子" }
                    else -> "去向不明（暫放 $tapBuf→$bufNow）"
                }
                env.log.line("    ✔ ${t.color} (${t.x},${t.y}) 拔掉了 → $where")
                if (toBuf && !tapDump) env.log.shot(shot2 ?: bmp, "wrong_color_${t.color}")
                shot2?.recycle()
            }
        }
        lastTap = null
        blocked.entries.removeAll { it.value < now }

        // 探測中：盒子狀態有變（多一顆／換盒子）＝剛剛那一點有點到螺絲
        val sig = trayInfo.joinToString("/") { "${it.first}${it.second}" }
        val sigOk = trayInfo.all { it.first != null }
        if (probeSig != null && sigOk) {
            if (sig != probeSig) {
                env.log.line("    ✔ 探測點到 ${probeColor} 螺絲了（試了 $probeTaps 點），盒子 $sig")
                okByColor[probeColor ?: "?"] = (okByColor[probeColor ?: "?"] ?: 0) + 1
                inc("探測拔螺絲")
                endProbe(); probeDone = false; failCount.clear()
                lastProgressAt = now; stuckTicks = 0; rotations = 0
            } else probeSig = null
        }

        // 盒子已經裝滿 3 顆（正在換盒子）就不要再點這個顏色，不然會掉進暫放格
        val holes = cfg.optJSONArray("box_holes")?.length() ?: 3
        val trayNames = trays.indices.filter { trays[it] != null && fills[it] < holes }.map { trays[it]!! }.toSet()
        val candidates = screws.filter { it.color in trayNames && blocked[key(it)] == null }

        if (now - lastMarkShot >= 30_000) {
            lastMarkShot = now
            markShot(env, bmp, trays, screws, trayNames, cfg)
        }
        val trayText = trays.indices.joinToString("/") { i -> trays[i]?.let { "$it${fills[i]}" } ?: "－" }
        env.status("解謎：盒子 $trayText，螺絲 ${screws.size}，可點 ${candidates.size}")

        // 每拔掉幾顆就轉一下模型，讓鬆掉的區塊有機會掉下來
        val every = cfg.optInt("rotate_every", 0)
        if (every > 0 && okSinceRotate >= every) {
            okSinceRotate = 0
            rotate(env, bmp, cfg, "已拔 $every 顆，轉一下讓鬆掉的區塊掉落")
            return
        }

        val pick = candidates.minByOrNull { it.y }
        // 探測中如果冒出可點的螺絲就先點，探測只是暫停（不重來），沒點掉會接著剩下的點繼續試
        if (pick == null && probeQueue.isNotEmpty() && probeSig == null && sigOk) {
            val batch = cfg.optInt("probe_batch", 3)
            probeSig = sig
            var n = 0
            while (n < batch && probeQueue.isNotEmpty()) {
                val p = probeQueue.removeFirst()
                probeTaps++; n++
                if (probeTaps == 1 || probeTaps % 15 == 0) env.log.line("  探測 ${probeColor}：試點 (${p[0]},${p[1]})（第 $probeTaps 點，剩 ${probeQueue.size} 點）")
                env.tap(p[0], p[1])
                if (n < batch) delay(cfg.optLong("probe_gap_ms", 250))
            }
            env.status("探測同色螺絲：第 $probeTaps 點，剩 ${probeQueue.size}")
            if (probeQueue.isEmpty()) { probeDone = true; env.log.line("  探測 ${probeColor} 試完 $probeTaps 點都沒點到"); lastProgressAt = now - 3_000 }
            return
        }
        if (pick == null && probeQueue.isNotEmpty()) return   // 盒子正在換（讀不到顏色），等下一輪再判斷
        if (pick != null) {
            env.log.line("  點螺絲 ${pick.color} 於 (${pick.x},${pick.y})（盒子 $trayText，畫面上 ${screws.size} 顆、可點 ${candidates.size} 顆）")
            env.tap(pick.x, pick.y)
            setTap(pick, false)
            return
        }

        // 沒得點：先換方向轉幾次；還是沒有 → 隨便點一顆（放進暫放格）。
        // 暫放格塞滿時遊戲會跳出「看廣告：多一個盒子＋清空暫放格」，由範本包的 ad 規則去點（使用者 2026-12-22 指定的玩法）
        if (now - lastProgressAt > cfg.optLong("idle_ms", 5_000)) {
            val nDir = cfg.optJSONArray("swipes")?.length() ?: 0
            val before = cfg.optInt("rotate_before_fill", 2)
            val any = screws.filter { blocked[key(it)] == null }
            // 轉了幾次還是找不到 → 先在「跟盒子同色的大區塊」上逐點試點（螺絲可能跟零件同色，顏色分不出來）
            // 使用者 2026-12-23：找不到就先隨便點一顆再看；探測只在畫面上完全沒有可點的螺絲時才用
            if (rotations >= before && any.isNotEmpty() && cfg.optBoolean("fill_buffer", true)) {
                val common = any.groupBy { it.color }.maxByOrNull { it.value.size }!!.value
                val p2 = common.minByOrNull { it.y }!!
                env.log.line("  沒有同色螺絲（盒子 $trayText），轉了 $rotations 次 → 隨便點 ${p2.color} (${p2.x},${p2.y}) 放進暫放格")
                env.tap(p2.x, p2.y)
                setTap(p2, true)
                inc("放暫放格")
                return
            }
            if (rotations >= cfg.optInt("probe_after", 3) && any.isEmpty() && !probeDone && cfg.optBoolean("probe", true) && trayNames.isNotEmpty()) {
                val pts = probePoints(bmp, cfg, trayNames)
                if (pts.second.isNotEmpty()) {
                    probeColor = pts.first
                    probeQueue = ArrayDeque(pts.second)
                    probeTaps = 0
                    env.log.line("  找不到可點的螺絲 → 探測模式：在 ${pts.first} 色區塊上逐點試點，共 ${pts.second.size} 點")
                    markShot(env, bmp, trays, screws, trayNames, cfg, "solver_probe")
                    return
                }
                probeDone = true
            }
            if (rotations >= before && any.isNotEmpty() && cfg.optBoolean("fill_buffer", true)) {
                val common = any.groupBy { it.color }.maxByOrNull { it.value.size }!!.value
                val p2 = common.minByOrNull { it.y }!!
                env.log.line("  沒有同色螺絲（盒子 $trayText），轉了 $rotations 次還是沒有 → 點 ${p2.color} (${p2.x},${p2.y}) 放進暫放格（塞滿會跳看廣告加盒子）")
                env.tap(p2.x, p2.y)
                setTap(p2, true)
                inc("放暫放格")
                return
            }
            if (rotations < nDir.coerceAtLeast(4) && nDir > 0) {
                rotations++
                rotate(env, bmp, cfg, "找不到同色螺絲（盒子 $trayText；畫面 ${screws.size} 顆：${screws.groupBy { it.color }.map { "${it.key}${it.value.size}" }.joinToString(" ")}），第 $rotations 次")
                blocked.clear()
                lastProgressAt = now - 3_000
                return
            }
            val coin = Pack.rules(id).firstOrNull { it.kind == "coin" && ruleHit(scr, it) != null }
            if (coin != null && now - (lastRuleTap[coin.name] ?: 0) > 30_000) {
                lastRuleTap[coin.name] = now
                val hh = ruleHit(scr, coin)!!
                env.log.line("▶ 卡關，用金幣道具「${coin.name}」")
                env.log.shot(bmp, "coin_${coin.name}")
                env.tap(hh.cx, hh.cy)
                inc("用金幣道具")
                rotations = 0
                return
            }
            if (now - lastProgressAt > 60_000) {
                env.log.line("⚠ 解謎 60 秒沒進展（盒子 ${trays.joinToString("/") { it ?: "－" }}，畫面 ${screws.size} 顆），截圖等待")
                markShot(env, bmp, trays, screws, trayNames, cfg, "solver_stuck")
                lastProgressAt = now
                rotations = 0; probeDone = false
            }
        }
    }

    /** 跟盒子同色的區塊上排網格點（點在顏色範圍內才算），回傳（顏色, 點） */
    private fun probePoints(bmp: Bitmap, cfg: JSONObject, colors: Set<String>): Pair<String, List<IntArray>> {
        refs(cfg)
        val W = bmp.width; val H = bmp.height
        val a = cfg.optJSONArray("area")
        val ax0 = ((a?.optDouble(0) ?: 0.0) * W).toInt(); val ay0 = ((a?.optDouble(1) ?: 0.25) * H).toInt()
        val ax1 = ((a?.optDouble(2) ?: 1.0) * W).toInt(); val ay1 = ((a?.optDouble(3) ?: 0.82) * H).toInt()
        val step = max(8, (cfg.optDouble("probe_step", 34.0) * W / 1220.0).toInt())
        val maxD = cfg.optDouble("probe_dist", 40.0)
        val ex = cfg.optJSONArray("exclude")
        val maxN = cfg.optInt("probe_max", 120)
        var best: Pair<String, List<IntArray>> = "" to emptyList()
        for (c in colors) {
            val refsC = screwRefs.filter { it.first == c }.map { it.second }
            if (refsC.isEmpty()) continue
            val pts = ArrayList<IntArray>()
            var y = ay0 + step / 2
            var row = 0
            while (y < ay1) {
                var x = ax0 + step / 2 + (if (row % 2 == 1) step / 2 else 0)
                while (x < ax1) {
                    val fx = x.toDouble() / W; val fy = y.toDouble() / H
                    var skip = false
                    if (ex != null) for (j in 0 until ex.length()) { val e = ex.getJSONArray(j); if (fx >= e.getDouble(0) && fx <= e.getDouble(2) && fy >= e.getDouble(1) && fy <= e.getDouble(3)) skip = true }
                    if (!skip) {
                        val px = bmp.getPixel(x, y)
                        val l = lab((px shr 16) and 255, (px shr 8) and 255, px and 255)
                        if (refsC.any { dist(l, it) < maxD }) pts.add(intArrayOf(x, y))
                    }
                    x += step
                }
                y += step; row++
            }
            if (pts.size > best.second.size) best = c to pts
        }
        return best.first to best.second.take(maxN)
    }

    private fun key(s: Screw) = "${s.x / 30},${s.y / 30}"

    private var okSinceRotate = 0
    private var rotIdx = 0
    /** 依序換方向旋轉模型（右、左、下、上、斜…），讓不同角度的螺絲露出來、鬆掉的區塊掉下來 */
    private suspend fun rotate(env: Env, bmp: Bitmap, cfg: JSONObject, why: String) {
        val list = cfg.optJSONArray("swipes") ?: return
        if (list.length() == 0) return
        val sw = list.getJSONArray(rotIdx % list.length())
        rotIdx++
        val w = bmp.width; val h = bmp.height
        env.log.line("  旋轉模型（方向 ${rotIdx % list.length() + 1}/${list.length()}）：$why")
        env.swipe((sw.getDouble(0) * w).toInt(), (sw.getDouble(1) * h).toInt(), (sw.getDouble(2) * w).toInt(), (sw.getDouble(3) * h).toInt(), cfg.optLong("swipe_ms", 450))
    }

    // ───── 顏色工具（跟 OpenCV 8-bit 一樣的 Lab／HSV，門檻才能跟電腦上的測試通用）─────

    private fun lin(c: Double): Double { val v = c / 255.0; return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4) }
    private fun f(t: Double) = if (t > 0.008856) cbrt(t) else 7.787 * t + 16.0 / 116.0
    private fun lab(r: Int, g: Int, b: Int): DoubleArray {
        val R = lin(r.toDouble()); val G = lin(g.toDouble()); val B = lin(b.toDouble())
        val x = (0.412453 * R + 0.357580 * G + 0.180423 * B) / 0.950456
        val y = 0.212671 * R + 0.715160 * G + 0.072169 * B
        val z = (0.019334 * R + 0.119193 * G + 0.950227 * B) / 1.088754
        val L = if (y > 0.008856) 116 * cbrt(y) - 16 else 903.3 * y
        return doubleArrayOf(L * 255 / 100, 500 * (f(x) - f(y)) + 128, 200 * (f(y) - f(z)) + 128)
    }
    private fun dist(a: DoubleArray, b: DoubleArray) = sqrt((a[0] - b[0]).pow(2) + (a[1] - b[1]).pow(2) + (a[2] - b[2]).pow(2))

    private var refCfg: JSONObject? = null
    private var screwRefs: List<Pair<String, DoubleArray>> = emptyList()
    private var frameRefs: List<Pair<String, DoubleArray>> = emptyList()
    private fun refs(cfg: JSONObject) {
        if (refCfg === cfg) return
        refCfg = cfg
        fun rgb(a: JSONArray) = lab(a.getInt(0), a.getInt(1), a.getInt(2))
        val sc = ArrayList<Pair<String, DoubleArray>>()
        cfg.optJSONObject("screw_colors")?.let { o -> for (k in o.keys()) { val arr = o.getJSONArray(k); for (i in 0 until arr.length()) sc.add(k to rgb(arr.getJSONArray(i))) } }
        screwRefs = sc
        val fr = ArrayList<Pair<String, DoubleArray>>()
        cfg.optJSONObject("frame_colors")?.let { o -> for (k in o.keys()) fr.add(k to rgb(o.getJSONArray(k))) }
        frameRefs = fr
    }
    private fun nearest(l: DoubleArray, list: List<Pair<String, DoubleArray>>, maxD: Double): String? {
        var best: String? = null; var bd = Double.MAX_VALUE
        for ((k, r) in list) { val d = dist(l, r); if (d < bd) { bd = d; best = k } }
        return if (bd < maxD) best else null
    }
    private fun median(v: IntArray, n: Int): Int { val a = v.copyOf(n); a.sort(); return a[n / 2] }

    /** 4 個盒子：顏色名稱（灰色未解鎖＝null）＋已裝幾顆（洞不是空洞的顏色＝有螺絲） */
    /** 暫放格（盒子下面那排洞）已經放了幾顆；讀不到回傳 -1 */
    private fun bufferCount(bmp: Bitmap, cfg: JSONObject): Int {
        val xs = cfg.optJSONArray("buffer_x") ?: return -1
        val fy = cfg.optDouble("buffer_y", 0.221)
        val emptyLab = cfg.optJSONArray("hole_empty")?.let { lab(it.getInt(0), it.getInt(1), it.getInt(2)) } ?: return -1
        val holeDist = cfg.optDouble("hole_dist", 25.0)
        val w = bmp.width; val h = bmp.height
        val rad = max(2, (6 * w / 1220.0).toInt())
        var n = 0
        for (i in 0 until xs.length()) {
            val hx = (xs.getDouble(i) * w).toInt(); val hy = (fy * h).toInt()
            val R = IntArray(4 * rad * rad + 4); val G = IntArray(R.size); val B = IntArray(R.size); var m = 0
            for (yy in hy - rad until hy + rad) for (xx in hx - rad until hx + rad) {
                if (xx < 0 || yy < 0 || xx >= w || yy >= h || m >= R.size) continue
                val c = bmp.getPixel(xx, yy); R[m] = (c shr 16) and 255; G[m] = (c shr 8) and 255; B[m] = c and 255; m++
            }
            if (m > 0 && dist(lab(median(R, m), median(G, m), median(B, m)), emptyLab) > holeDist) n++
        }
        return n
    }

    private fun trayColors(bmp: Bitmap, cfg: JSONObject): List<Pair<String?, Int>> {
        refs(cfg)
        val w = bmp.width; val h = bmp.height
        val xs = cfg.optJSONArray("box_x") ?: return emptyList()
        val strips = cfg.optJSONArray("box_strips") ?: return emptyList()
        val maxD = cfg.optDouble("frame_dist", 20.0)
        val holesCfg = cfg.optJSONArray("box_holes")
        val emptyLab = cfg.optJSONArray("hole_empty")?.let { lab(it.getInt(0), it.getInt(1), it.getInt(2)) }
        val holeDist = cfg.optDouble("hole_dist", 25.0)
        val out = ArrayList<Pair<String?, Int>>()
        for (i in 0 until xs.length()) {
            val cx = xs.getDouble(i)
            val rr = IntArray(20000); val gg = IntArray(20000); val bb = IntArray(20000); var n = 0
            for (j in 0 until strips.length()) {
                val s = strips.getJSONArray(j)
                val x0 = ((cx + s.getDouble(0)) * w).toInt().coerceIn(0, w - 1); val x1 = ((cx + s.getDouble(1)) * w).toInt().coerceIn(x0 + 1, w)
                val y0 = (s.getDouble(2) * h).toInt().coerceIn(0, h - 1); val y1 = (s.getDouble(3) * h).toInt().coerceIn(y0 + 1, h)
                var y = y0
                while (y < y1) { var x = x0; while (x < x1 && n < rr.size) { val c = bmp.getPixel(x, y); rr[n] = (c shr 16) and 255; gg[n] = (c shr 8) and 255; bb[n] = c and 255; n++; x += 2 }; y += 2 }
            }
            if (n == 0) { out.add(null to 0); continue }
            val r = median(rr, n); val g = median(gg, n); val b = median(bb, n)
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            val sat = if (mx == 0) 0 else 255 * (mx - mn) / mx
            if (sat < 40 && mx in 121..199) { out.add(null to 0); continue }     // 灰色＝未解鎖
            var filled = 0
            if (holesCfg != null && emptyLab != null) for (j in 0 until holesCfg.length()) {
                val o = holesCfg.getJSONArray(j)
                val hx = ((cx + o.getDouble(0)) * w).toInt(); val hy = ((xsY(cfg) + o.getDouble(1)) * h).toInt()
                val rad = max(2, (8 * w / 1220.0).toInt())
                val R = IntArray(4 * rad * rad + 4); val G = IntArray(R.size); val B = IntArray(R.size); var m = 0
                for (yy in hy - rad until hy + rad) for (xx in hx - rad until hx + rad) {
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h || m >= R.size) continue
                    val c = bmp.getPixel(xx, yy); R[m] = (c shr 16) and 255; G[m] = (c shr 8) and 255; B[m] = c and 255; m++
                }
                if (m > 0 && dist(lab(median(R, m), median(G, m), median(B, m)), emptyLab) > holeDist) filled++
            }
            out.add(nearest(lab(r, g, b), frameRefs, maxD) to filled)
        }
        return out
    }

    /** 盒子中心 y（螢幕高比例） */
    private fun xsY(cfg: JSONObject) = cfg.optDouble("box_y", 0.1475)

    /** 找螺絲頭：半解析度，依色相分桶找「純色、大小剛好、橢圓」的色塊；白色另外找 */
    private fun findScrews(bmp: Bitmap, cfg: JSONObject): List<Screw> {
        refs(cfg)
        val W = bmp.width; val H = bmp.height
        val k = 2
        val a = cfg.optJSONArray("area")
        val ax0 = ((a?.optDouble(0) ?: 0.0) * W).toInt(); val ay0 = ((a?.optDouble(1) ?: 0.25) * H).toInt()
        val ax1 = ((a?.optDouble(2) ?: 1.0) * W).toInt(); val ay1 = ((a?.optDouble(3) ?: 0.82) * H).toInt()
        val gw = (ax1 - ax0) / k; val gh = (ay1 - ay0) / k
        if (gw < 10 || gh < 10) return emptyList()
        val hue = IntArray(gw * gh); val sat = IntArray(gw * gh); val v = IntArray(gw * gh)
        val row = IntArray(ax1 - ax0)
        for (gy in 0 until gh) {
            bmp.getPixels(row, 0, ax1 - ax0, ax0, ay0 + gy * k, ax1 - ax0, 1)
            for (gx in 0 until gw) {
                val c = row[gx * k]
                val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                val mx = max(r, max(g, b)); val mn = min(r, min(g, b)); val d = mx - mn
                val i = gy * gw + gx
                v[i] = mx; sat[i] = if (mx == 0) 0 else 255 * d / mx
                var hh = if (d == 0) 0.0 else when (mx) { r -> 60.0 * (g - b) / d; g -> 120 + 60.0 * (b - r) / d; else -> 240 + 60.0 * (r - g) / d }
                if (hh < 0) hh += 360.0
                hue[i] = (hh / 2).toInt()   // OpenCV 0~179
            }
        }
        val s = W / 1220.0
        val rMin = cfg.optDouble("r_min", 13.0) * s / k; val rMax = cfg.optDouble("r_max", 45.0) * s / k
        val maxSide = cfg.optDouble("max_side", 105.0) * s / k
        val satMin = cfg.optInt("sat_min", 115); val satOr = cfg.optInt("sat_min_orange", 175)
        val satHi = cfg.optInt("sat_high", 0)
        val minAxis = cfg.optDouble("min_axis", 0.4)
        val found = ArrayList<IntArray>()   // x, y, r（原解析度）
        val mask = BooleanArray(gw * gh)
        val seen = BooleanArray(gw * gh)
        val stack = IntArray(gw * gh)

        // 閉運算（先膨脹再侵蝕）：補起十字刻痕、反光造成的缺口，正面朝上的螺絲才不會碎成好幾塊
        val cr = cfg.optInt("close_px", 0)
        val tmp = BooleanArray(gw * gh)
        fun morph(dilate: Boolean) {
            // 水平
            for (y in 0 until gh) {
                val o = y * gw
                for (x in 0 until gw) {
                    var r = !dilate
                    for (d in -cr..cr) { val xx = x + d; if (xx < 0 || xx >= gw) continue; if (dilate) { if (mask[o + xx]) { r = true; break } } else { if (!mask[o + xx]) { r = false; break } } }
                    tmp[o + x] = r
                }
            }
            // 垂直
            for (x in 0 until gw) for (y in 0 until gh) {
                var r = !dilate
                for (d in -cr..cr) { val yy = y + d; if (yy < 0 || yy >= gh) continue; if (dilate) { if (tmp[yy * gw + x]) { r = true; break } } else { if (!tmp[yy * gw + x]) { r = false; break } } }
                mask[y * gw + x] = r
            }
        }

        fun scan() {
            if (cr > 0) { morph(true); morph(false) }
            java.util.Arrays.fill(seen, false)
            for (i in mask.indices) {
                if (!mask[i] || seen[i]) continue
                var sp = 0; stack[sp++] = i; seen[i] = true
                var n = 0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var syy = 0.0; var sxy = 0.0
                var minX = gw; var maxX = 0; var minY = gh; var maxY = 0
                while (sp > 0) {
                    val p = stack[--sp]; val px = p % gw; val py = p / gw
                    n++; sx += px; sy += py; sxx += px.toDouble() * px; syy += py.toDouble() * py; sxy += px.toDouble() * py
                    if (px < minX) minX = px; if (px > maxX) maxX = px; if (py < minY) minY = py; if (py > maxY) maxY = py
                    if (px > 0) { val q = p - 1; if (mask[q] && !seen[q]) { seen[q] = true; stack[sp++] = q } }
                    if (px < gw - 1) { val q = p + 1; if (mask[q] && !seen[q]) { seen[q] = true; stack[sp++] = q } }
                    if (py > 0) { val q = p - gw; if (mask[q] && !seen[q]) { seen[q] = true; stack[sp++] = q } }
                    if (py < gh - 1) { val q = p + gw; if (mask[q] && !seen[q]) { seen[q] = true; stack[sp++] = q } }
                }
                val r = sqrt(n / PI)
                if (r < rMin || r > rMax) continue
                if (max(maxX - minX + 1, maxY - minY + 1) > maxSide) continue
                // 二階動差算等效橢圓：長短軸比、面積比（實心橢圓 ≈ 1，凹的形狀會偏低）
                val mx = sx / n; val my = sy / n
                val cxx = sxx / n - mx * mx; val cyy = syy / n - my * my; val cxy = sxy / n - mx * my
                val tr = cxx + cyy; val det = cxx * cyy - cxy * cxy
                val disc = sqrt(max(0.0, tr * tr / 4 - det))
                val l1 = tr / 2 + disc; val l2 = max(1e-6, tr / 2 - disc)
                if (sqrt(l2 / l1) < minAxis) continue
                val fill = n / (4 * PI * sqrt(l1 * l2))
                if (fill < 0.8 || fill > 1.25) continue
                found.add(intArrayOf(ax0 + (mx * k).toInt() + k / 2, ay0 + (my * k).toInt() + k / 2, (r * k).toInt()))
            }
        }
        // 鮮豔色：每 10 個色相一桶（橘色色相要更高的飽和度，避開木塊）
        for (h0 in 0 until 180 step 10) {
            for (i in mask.indices) {
                val dh = ((hue[i] - h0) % 180 + 180) % 180
                val orange = hue[i] in 5..25
                mask[i] = dh < 12 && v[i] >= 110 && sat[i] >= (if (orange) satOr else satMin)
            }
            scan()
            // 高飽和再掃一次：鮮豔螺絲裝在同色系淡色零件上（例：黃螺絲在淡黃板子上）時會黏成一大塊，只取很鮮豔的部分就分得開
            if (satHi > 0) {
                for (i in mask.indices) {
                    val dh = ((hue[i] - h0) % 180 + 180) % 180
                    val orange = hue[i] in 5..25
                    mask[i] = dh < 12 && v[i] >= 110 && sat[i] >= satHi && (!orange || sat[i] >= satOr)
                }
                scan()
            }
        }
        // 白色
        for (i in mask.indices) mask[i] = sat[i] < 40 && v[i] >= 175
        scan()
        // 灰褐色（卡其）：顏色不鮮豔、偏暗，要另外找
        cfg.optJSONArray("khaki_mask")?.let { km ->
            val h0 = km.getInt(0); val h1 = km.getInt(1); val s0 = km.getInt(2); val s1 = km.getInt(3); val v0 = km.getInt(4); val v1 = km.getInt(5)
            for (i in mask.indices) mask[i] = hue[i] in h0..h1 && sat[i] in s0..s1 && v[i] in v0..v1
            scan()
        }

        // 去重、排除區、取中心顏色
        found.sortByDescending { it[2] }
        val keep = ArrayList<IntArray>()
        for (p in found) if (keep.all { q -> (p[0] - q[0]) * (p[0] - q[0]) + (p[1] - q[1]) * (p[1] - q[1]) > max(p[2], q[2]) * max(p[2], q[2]) }) keep.add(p)
        val ex = cfg.optJSONArray("exclude")
        val maxD = cfg.optDouble("screw_dist", 30.0)
        val out = ArrayList<Screw>()
        for (p in keep) {
            val fx = p[0].toDouble() / W; val fy = p[1].toDouble() / H
            var skip = false
            if (ex != null) for (j in 0 until ex.length()) { val e = ex.getJSONArray(j); if (fx >= e.getDouble(0) && fx <= e.getDouble(2) && fy >= e.getDouble(1) && fy <= e.getDouble(3)) skip = true }
            if (skip) continue
            val rr = max(3, (p[2] * 0.4).toInt())
            val R = IntArray(4 * rr * rr + 4); val G = IntArray(R.size); val B = IntArray(R.size); var n = 0
            for (y in p[1] - rr until p[1] + rr) for (x in p[0] - rr until p[0] + rr) {
                if (x < 0 || y < 0 || x >= W || y >= H || n >= R.size) continue
                val c = bmp.getPixel(x, y); R[n] = (c shr 16) and 255; G[n] = (c shr 8) and 255; B[n] = c and 255; n++
            }
            if (n == 0) continue
            val name = nearest(lab(median(R, n), median(G, n), median(B, n)), screwRefs, maxD) ?: continue
            if (name == "white" && !whiteTextured(bmp, p[0], p[1], p[2], cfg)) continue
            out.add(Screw(p[0], p[1], p[2], name))
        }
        return out
    }

    /**
     * 白螺絲要有立體陰影／十字刻痕：圓心 0.7r 內灰階 p90-p10 ≥ white_texture[0]、p10 ≥ white_texture[1]（預設 35、160）。
     * 平平一片白（牛奶盒花紋、罐身條紋）明暗差太小；白字（MILK）會混到底色、p10 太暗。white_texture 設成 [] 就不檢查。
     * 跟 tools/screwout_detect.py 的 white_textured() 一樣。
     */
    private fun whiteTextured(bmp: Bitmap, cx: Int, cy: Int, r: Int, cfg: JSONObject): Boolean {
        val wt = cfg.optJSONArray("white_texture")
        val minRange: Int; val minP10: Int
        if (wt == null) { minRange = 35; minP10 = 160 }
        else if (wt.length() < 2) return true
        else { minRange = wt.getInt(0); minP10 = wt.getInt(1) }
        val w = bmp.width; val h = bmp.height
        val rad = 0.7 * r
        val v = ArrayList<Int>()
        for (yy in (cy - rad).toInt()..(cy + rad).toInt()) for (xx in (cx - rad).toInt()..(cx + rad).toInt()) {
            val dx = (xx - cx).toDouble(); val dy = (yy - cy).toDouble()
            if (dx * dx + dy * dy > rad * rad || xx < 0 || yy < 0 || xx >= w || yy >= h) continue
            val c = bmp.getPixel(xx, yy)
            v.add((0.299 * ((c shr 16) and 255) + 0.587 * ((c shr 8) and 255) + 0.114 * (c and 255)).toInt())
        }
        if (v.size < 5) return true
        v.sort()
        val p10 = v[(v.size * 0.1).toInt()]; val p90 = v[(v.size * 0.9).toInt()]
        return p90 - p10 >= minRange && p10 >= minP10
    }

    /** 標記圖：圈出找到的螺絲（紅＝會點、黑＝不同色），上方寫盒子顏色 */
    private fun markShot(env: Env, bmp: Bitmap, trays: List<String?>, screws: List<Screw>, trayNames: Set<String>, cfg: JSONObject, tag: String = "solver_mark") {
        try {
            val copy = bmp.copy(Bitmap.Config.ARGB_8888, true)
            val c = Canvas(copy)
            val s = bmp.width / 1220f
            val p = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 6 * s; isAntiAlias = true }
            val t = Paint().apply { textSize = 34 * s; isAntiAlias = true; isFakeBoldText = true }
            for (sc in screws) {
                val col = if (sc.color in trayNames) android.graphics.Color.RED else android.graphics.Color.BLACK
                p.color = col; t.color = col
                c.drawCircle(sc.x.toFloat(), sc.y.toFloat(), sc.r + 12 * s, p)
                c.drawText(sc.color.take(3), sc.x + sc.r + 12 * s, sc.y + 10 * s, t)
            }
            val xs = cfg.optJSONArray("box_x")
            t.color = android.graphics.Color.BLACK
            if (xs != null) for (i in trays.indices) c.drawText(trays[i] ?: "－", (xs.getDouble(i) * bmp.width).toFloat() - 60 * s, bmp.height * 0.236f, t)
            env.log.shot(copy, tag)
            copy.recycle()
        } catch (e: Exception) { env.log.shot(bmp, tag) }
    }
}
