package com.asyong.gameauto.core

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.delay

/**
 * 共用廣告處理（所有遊戲通用）：
 *  - 元件文字出現「Reward in 60 seconds」這類倒數 → 等，不點
 *  - 元件出現 Close / Skip / ✕ / 關閉 / 跳過 → 點
 *  - 畫面出現「Reward granted ✕」→ 點 ✕
 *  - 被帶到商店／瀏覽器 → 返回
 *  - 認不出 → 每 15 秒存截圖＋元件樹
 *  - 保底：150 秒沒進展 → 返回 → 點角落 → 返回並切回遊戲 → 放棄；單次最長 7 分鐘
 */
class AdHandler(private val svc: AccessibilityService, private val env: Env) {

    companion object {
        private const val TH_REWARD_X = 0.85f
        private const val STALL_FIRST_MS = 150_000L
        private const val STALL_STEP_MS = 30_000L
        private const val AD_MAX_MS = 420_000L

        private val REWARD_X = Tpl("common/tpl/reward_granted_x", 1159f, floatArrayOf(0.55f, 0.0f, 1.0f, 0.15f))

        /** 右上角深色方框按鈕（» 跳過、✕ 關閉），點中心 */
        private const val TH_CORNER = 0.85f
        private val CORNER_TPLS = listOf(
            Triple("右上 »", Tpl("common/tpl/skip_dark_tr", 1159f, floatArrayOf(0.75f, 0.0f, 1.0f, 0.10f)), TH_CORNER),
            Triple("右上 ✕", Tpl("common/tpl/x_dark_tr", 1159f, floatArrayOf(0.75f, 0.0f, 1.0f, 0.10f)), TH_CORNER),
            Triple("右上圓形 ✕", Tpl("common/tpl/x_circle_tr", 1159f, floatArrayOf(0.75f, 0.0f, 1.0f, 0.12f)), 0.80f),
            Triple("右上白色圓形 ▷|", Tpl("common/tpl/skip_circle_tr", 1159f, floatArrayOf(0.75f, 0.0f, 1.0f, 0.12f)), TH_CORNER),
            Triple("右上淺色圓形 ✕", Tpl("common/tpl/x_light_circle_tr", 1220f, floatArrayOf(0.75f, 0.0f, 1.0f, 0.12f)), TH_CORNER),
            Triple("右上細線 ✕", Tpl("common/tpl/x_thin_tr", 1220f, floatArrayOf(0.75f, 0.0f, 1.0f, 0.12f)), 0.80f),
            Triple("右上 ›", Tpl("common/tpl/chevron_tr", 1220f, floatArrayOf(0.75f, 0.0f, 1.0f, 0.12f)), TH_CORNER),
            Triple("右上深色圓形 »", Tpl("common/tpl/skip_circle_dark_tr", 720f, floatArrayOf(0.75f, 0.0f, 1.0f, 0.12f)), TH_CORNER),
            Triple("右上 »（細）", Tpl("common/tpl/dbl_chevron_tr", 1220f, floatArrayOf(0.60f, 0.0f, 1.0f, 0.12f)), TH_CORNER),
            Triple("左上細線 ✕", Tpl("common/tpl/x_thin_tl", 720f, floatArrayOf(0.0f, 0.0f, 0.25f, 0.12f)), 0.90f),
            Triple("左上 ✕", Tpl("common/tpl/x_coin_tl", 1220f, floatArrayOf(0.0f, 0.0f, 0.25f, 0.12f)), TH_CORNER),
        )

        private val CLOSE_WORDS = setOf(
            "close", "close ad", "close advertisement", "dismiss", "skip", "skip ad", "skip video", "skip ads",
            "關閉", "关闭", "關閉廣告", "关闭广告", "廣告關閉", "广告关闭", "跳過", "跳过", "跳過廣告", "跳过广告",
            "default_close", "close_button", "btn_close", "ad_close",
            "×", "✕", "✖", "x", "╳"
        )
        private val WAIT_RE = Regex(
            "(reward in \\d+)|(\\d+\\s*(s|sec|secs|second|seconds)\\b)|(\\d+\\s*秒)|(skip in \\d+)",
            RegexOption.IGNORE_CASE
        )
        private val EXTERNAL_PKGS = setOf(
            "com.android.vending", "com.android.chrome", "com.google.android.googlequicksearchbox",
            "org.chromium.chrome", "com.mi.globalbrowser", "com.android.browser", "com.xiaomi.mipicks",
            // 廣告點到連結時跳出的「請選擇要使用的應用程式」
            "com.miui.securitycore", "android", "com.android.intentresolver", "com.google.android.intentresolver"
        )
        /** 離開遊戲（到其他一般 App）連續幾輪就結束廣告處理，不在別的 App 裡點東西 */
        private const val LEFT_GAME_TICKS = 3
    }

    var active = false
        private set
    private var game: GameModule? = null
    private var startAt = 0L
    private var segAt = 0L
    private var lastProgress = 0L
    private var stallStep = 0
    private var stallAt = 0L
    private var lastDump = 0L
    private var wasCounting = false
    /** 進入廣告模式後是否真的看到過非遊戲畫面（確認廣告有出現） */
    private var adSeen = false
    private var leftGameTicks = 0
    /** 最後一次看到倒數文字的時間；左上角 ✕ 很容易是倒數膠囊裡的 ✕，要很確定倒數結束才點 */
    private var lastCountdownAt = 0L
    private var adSeenAt = 0L
    /** 同一個位置點了 3 次畫面都沒變 → 列為無效位置，這則廣告不再點它，也不算「有進展」 */
    private val deadSpots = HashSet<Long>()
    private var lastTapKey = Long.MIN_VALUE
    private var sameTapCount = 0
    private fun spotKey(x: Int, y: Int): Long = ((x / 40).toLong() shl 32) or (y / 40).toLong()
    private fun isDead(x: Int, y: Int) = spotKey(x, y) in deadSpots
    /** 記錄一次點擊；回傳 true 表示這次算有進展（不是重複點同一個沒反應的位置） */
    private fun noteTap(x: Int, y: Int, label: String): Boolean {
        val k = spotKey(x, y)
        if (k == lastTapKey) sameTapCount++ else { lastTapKey = k; sameTapCount = 1 }
        if (sameTapCount >= 3) {
            deadSpots.add(k)
            env.log.line("  「$label」(${x},${y}) 已連點 3 次沒有反應，這則廣告不再點這個位置")
            return false
        }
        return true
    }
    // 倒數文字停住偵測：同一段倒數文字超過 STALE_MS 沒變，視為倒數已結束（有些廣告會殘留「1s」）
    private var waitTextSeen: String? = null
    private var waitTextSince = 0L
    private val STALE_MS = 8_000L
    private var staleLogged = false

    fun start(g: GameModule, reason: String) {
        val now = SystemClock.uptimeMillis()
        if (!active) startAt = now
        active = true
        game = g
        segAt = now
        lastProgress = now
        stallStep = 0
        lastDump = 0
        wasCounting = false
        waitTextSeen = null
        adSeen = false
        leftGameTicks = 0
        lastCountdownAt = 0
        deadSpots.clear()
        lastTapKey = Long.MIN_VALUE
        sameTapCount = 0
        env.log.line("▶ 進入廣告處理：$reason")
        env.status("廣告處理中…")
    }

    fun cancel() { active = false; game = null }

    private fun finish(msg: String) {
        active = false
        game = null
        env.log.line(msg)
        env.status("等待中…")
    }

    /** 每輪呼叫；pkg = 目前前景 App */
    suspend fun tick(pkg: String?, scr: Matcher.Screen) {
        val g = game ?: run { active = false; return }
        val now = SystemClock.uptimeMillis()
        val sec = (now - startAt) / 1000

        // 回到遊戲畫面
        if (pkg == g.pkg && g.isHome(scr)) {
            when (g.onHomeDuringAd(env, scr, now - segAt, adSeen)) {
                AdHome.CONTINUE -> {
                    val t = SystemClock.uptimeMillis()
                    segAt = t; lastProgress = t
                    adSeen = false
                }
                AdHome.WAIT -> {}
                AdHome.GIVE_UP -> finish("✖ 放棄這次廣告（${sec}s）")
                AdHome.DONE -> finish("■ 廣告結束，回到遊戲（${sec}s）")
            }
            return
        }

        // 前景是其他一般 App（不是遊戲、不是商店／瀏覽器／選擇 App 視窗）→ 使用者自己切走了，不要在別的 App 裡點
        if (pkg == null) return
        if (pkg != g.pkg && pkg !in EXTERNAL_PKGS) {
            leftGameTicks++
            if (leftGameTicks == 1) env.log.line("  前景是其他 App（$pkg），暫停廣告處理，不在其他 App 點擊")
            env.status("前景是其他 App，暫停廣告處理")
            if (leftGameTicks >= LEFT_GAME_TICKS) finish("■ 離開遊戲到其他 App（$pkg），結束廣告處理（${sec}s）")
            return
        }
        leftGameTicks = 0

        if (!adSeen) {
            adSeen = true
            adSeenAt = now
            env.log.line("  廣告已出現（${sec}s，$pkg）")
        }

        // 跳到商店／瀏覽器 → 返回
        if (pkg != null && pkg in EXTERNAL_PKGS) {
            env.log.line("  廣告跳到外部（$pkg），按返回")
            env.back()
            delay(1500)
            return
        }

        (env as? AutoService)?.step = "讀取廣告元件"
        val nodes = scanNodes()
        (env as? AutoService)?.step = "廣告判斷"
        // 「Close Ad? You will lose your reward」→ 一律按 RESUME 繼續看（不放棄獎勵）
        nodes.resume?.let { r ->
            env.log.line("  出現「Close Ad? 會失去獎勵」對話框，點 RESUME 繼續看（${sec}s）")
            env.log.shot(scr.bmp, "ad_resume")
            env.tap(r.centerX(), r.centerY())
            waitTextSeen = null
            lastProgress = now
            delay(1500)
            return
        }
        if (nodes.waitText != null) lastCountdownAt = now
        var waitText = nodes.waitText
        if (waitText != null) {
            if (waitText != waitTextSeen) {
                waitTextSeen = waitText
                waitTextSince = now
                staleLogged = false
            } else if (now - waitTextSince > STALE_MS && !waitText.lowercase().contains("reward in")) {
                // 「Reward in N seconds」只有在廣告被暫停時才會停住，不算倒數結束
                if (!staleLogged) {
                    staleLogged = true
                    env.log.line("  倒數文字「$waitText」停住超過 ${STALE_MS / 1000} 秒，視為倒數已結束（${sec}s）")
                }
                waitText = null
            }
        } else {
            waitTextSeen = null
        }
        if (waitText != null) {
            if (!wasCounting) env.log.line("  廣告倒數中：${waitText}（${sec}s）")
            wasCounting = true
            lastProgress = now
            env.status("廣告倒數中：${waitText}（${sec}s）")
            return
        }
        if (wasCounting) {
            // 倒數剛結束：存一次畫面與元件，方便確認接下來該點哪裡
            wasCounting = false
            env.log.line("  廣告倒數結束（${sec}s）：元件文字＝${nodes.summary.take(160)}")
            val name = env.log.shot(scr.bmp, "ad_after_countdown")
            env.log.text("ad_after_countdown_nodes", "截圖：$name\n\n${nodes.dump}")
        }
        val hit = nodes.closes.firstOrNull { !isDead(it.second.centerX(), it.second.centerY()) }
        if (hit != null) {
            val r = hit.second
            env.log.line("  點擊廣告按鈕「${hit.first}」於 (${r.centerX()},${r.centerY()})（${sec}s）")
            env.log.shot(scr.bmp, "ad_click_node")
            env.tap(r.centerX(), r.centerY())
            if (noteTap(r.centerX(), r.centerY(), hit.first)) { lastProgress = now; stallStep = 0 }
            delay(1500)
            return
        }

        (env as? AutoService)?.step = "比對 Reward granted ✕"
        val rx = scr.find("reward_granted_x", REWARD_X)
        val rxX = rx.cx + (rx.w * 0.40f).toInt()   // ✕ 在模板右端約 0.92 處
        if (rx.score >= TH_REWARD_X && !isDead(rxX, rx.cy)) {
            val x = rxX
            env.log.line("  偵測到「Reward granted ✕」（${"%.2f".format(rx.score)}），點 ✕ 於 ($x,${rx.cy})（${sec}s）")
            env.log.shot(scr.bmp, "ad_click_reward_x")
            env.tap(x, rx.cy)
            if (noteTap(x, rx.cy, "Reward granted ✕")) { lastProgress = now; stallStep = 0 }
            delay(1500)
            return
        }

        (env as? AutoService)?.step = "比對右上角按鈕"
        var bestCorner = 0f
        for ((label, t, th) in CORNER_TPLS) {
            val h = scr.find(label, t)
            if (h.score > bestCorner) bestCorner = h.score
            if (h.score >= th && label.startsWith("左上")) {
                // 左上 ✕ 可能是「✕ Reward in N seconds」倒數膠囊：廣告出現 45 秒內、或 15 秒內看過倒數文字，就不點
                val sinceSeen = now - adSeenAt
                val sinceCountdown = now - lastCountdownAt
                if (sinceSeen < 45_000 || (lastCountdownAt > 0 && sinceCountdown < 15_000)) continue
            }
            if (h.score >= th && !isDead(h.cx, h.cy)) {
                env.log.line("  偵測到「$label」（${"%.2f".format(h.score)}），點擊於 (${h.cx},${h.cy})（${sec}s）")
                env.log.shot(scr.bmp, "ad_click_corner")
                env.tap(h.cx, h.cy)
                if (noteTap(h.cx, h.cy, label)) { lastProgress = now; stallStep = 0 }
                delay(1500)
                return
            }
        }

        // 右上角無標籤按鈕：廣告出現 30 秒以上、且 15 秒內沒看到倒數文字才點
        nodes.cornerBtn?.let { r ->
            val okTime = now - adSeenAt >= 30_000 && (lastCountdownAt == 0L || now - lastCountdownAt >= 15_000)
            if (okTime && !isDead(r.centerX(), r.centerY())) {
                env.log.line("  點擊右上角無標籤按鈕於 (${r.centerX()},${r.centerY()})（${sec}s）")
                env.log.shot(scr.bmp, "ad_click_corner_node")
                env.tap(r.centerX(), r.centerY())
                if (noteTap(r.centerX(), r.centerY(), "右上無標籤按鈕")) { lastProgress = now; stallStep = 0 }
                delay(1500)
                return
            }
        }

        if (now - lastDump > 15_000) {
            lastDump = now
            env.log.line("  未辨識的廣告畫面（$pkg，${sec}s，RewardX=${"%.2f".format(rx.score)}，右上角=${"%.2f".format(bestCorner)}）：元件文字＝${nodes.summary.take(160)}")
            val name = env.log.shot(scr.bmp, "ad_unknown")
            env.log.text("ad_unknown_nodes", "截圖：$name\n套件：$pkg\n\n${nodes.dump}")
        }
        env.status("廣告中，尚未出現關閉鈕（${sec}s）")

        val stuck = now - lastProgress
        when {
            now - startAt > AD_MAX_MS -> {
                env.log.shot(scr.bmp, "ad_timeout")
                env.back()
                bringToFront(g.pkg)
                finish("✖ 廣告處理超過 ${AD_MAX_MS / 1000} 秒，按返回並切回遊戲")
            }
            stallStep == 0 && stuck > STALL_FIRST_MS -> {
                env.log.line("  ${stuck / 1000} 秒認不出按鈕，保底 1/3：按返回")
                env.back()
                stallStep = 1; stallAt = now
            }
            stallStep == 1 && now - stallAt > STALL_STEP_MS -> {
                env.log.line("  保底 2/3：點右上、左上角常見關閉位置")
                env.tap((scr.fullW * 0.93f).toInt(), (scr.fullH * 0.065f).toInt())
                delay(1200)
                env.tap((scr.fullW * 0.07f).toInt(), (scr.fullH * 0.065f).toInt())
                stallStep = 2; stallAt = now
            }
            stallStep == 2 && now - stallAt > STALL_STEP_MS -> {
                env.log.line("  保底 3/3：再按返回並切回遊戲")
                env.back()
                delay(1000)
                bringToFront(g.pkg)
                stallStep = 3; stallAt = now
            }
            stallStep == 3 && now - stallAt > STALL_STEP_MS -> finish("✖ 保底完成仍回不到遊戲畫面，停止處理這則廣告")
        }
    }

    private fun bringToFront(pkg: String) {
        svc.packageManager.getLaunchIntentForPackage(pkg)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            try { svc.startActivity(it) } catch (_: Exception) {}
        }
    }

    /** Material Design「close」圖示（14 或 24 尺寸）的路徑特徵 */
    private fun isCloseSvg(text: String): Boolean = try {
        val b64 = text.substringAfter("svg+xml;base64,").trim()
        val svg = String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT))
        (svg.contains("12.59") && svg.contains("5.59") && svg.contains("1.41")) ||
            (svg.contains("17.59") && svg.contains("10.59") && svg.contains("6.41"))
    } catch (e: Exception) { false }

    private class NodeScan(
        val waitText: String?,
        /** 所有關閉候選，已依「越靠畫面上方越優先」排序 */
        val closes: List<Pair<String, Rect>>,
        val summary: String, val dump: String,
        /** 右上角沒有任何標籤的小按鈕（很多廣告的 ✕／» 都是這種） */
        val cornerBtn: Rect?,
        /** 「Close Ad? You will lose your reward」對話框的 RESUME 鈕 */
        val resume: Rect?,
    )

    private fun scanNodes(): NodeScan {
        var waitText: String? = null
        var granted: Rect? = null
        var idClose: Pair<String, Rect>? = null
        val textCloses = ArrayList<Pair<String, Rect>>()
        var svgClose: Pair<String, Rect>? = null
        var cornerBtn: Rect? = null
        val dm = svc.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        var loseDialog = false
        var resumeRect: Rect? = null
        val texts = ArrayList<String>()
        val dump = StringBuilder()
        val wins: List<AccessibilityWindowInfo> = try { svc.windows } catch (e: Exception) { emptyList() }
        for (w in wins) {
            val root = w.root ?: continue
            if (root.packageName?.toString() == svc.packageName) continue   // 略過自己的懸浮視窗
            dump.append("== window type=${w.type} layer=${w.layer} pkg=${root.packageName}\n")
            val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            stack.add(root to 0)
            var count = 0
            while (stack.isNotEmpty() && count < 1500) {
                val (node, depth) = stack.removeLast()
                count++
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val r = Rect()
                node.getBoundsInScreen(r)
                val visible = node.isVisibleToUser && r.width() > 0 && r.height() > 0
                if (text.isNotEmpty() || desc.isNotEmpty() || node.isClickable) {
                    dump.append("  ".repeat(depth.coerceAtMost(20)))
                        .append(node.className?.toString()?.substringAfterLast('.') ?: "?")
                        .append(" text=\"").append(text).append("\" desc=\"").append(desc)
                        .append("\" id=").append(node.viewIdResourceName ?: "")
                        .append(" click=").append(node.isClickable)
                        .append(" vis=").append(visible).append(' ').append(r.toShortString()).append('\n')
                }
                if (visible) {
                    for (s in listOf(text, desc)) {
                        if (s.isEmpty()) continue
                        if (texts.size < 40) texts.add(s.take(30))
                        val low = s.lowercase()
                        if (waitText == null && !low.contains("granted") && WAIT_RE.containsMatchIn(low)) waitText = s
                        if (low.contains("reward granted") || low.contains("獎勵已發放")) granted = Rect(r)
                        if (low.contains("lose your reward") || low == "close ad?" || low.contains("失去獎勵")) loseDialog = true
                        if (resumeRect == null && (low == "resume" || low == "繼續" || low == "继续" || low == "繼續觀看" || low == "continue watching")) resumeRect = Rect(r)
                        if (!low.endsWith("?") && !low.endsWith("？") && (low in CLOSE_WORDS || low.startsWith("close ") || low.endsWith(" close")
                                    || low.startsWith("skip ad") || low.startsWith("skip ") || low.endsWith("_close"))) {
                            textCloses.add(s to Rect(r))
                        }
                    }
                    // 文字其實是 SVG 圖示的按鈕（例：IAInterstitial 結束畫面右上 ✕）→ 解碼看是不是「關閉」圖示
                    if (svgClose == null && node.isClickable && text.contains("svg+xml;base64,")
                        && r.width() in 20..400 && r.height() in 20..400 && isCloseSvg(text)) {
                        svgClose = "SVG ✕" to Rect(r)
                    }
                    // 右上角、可點、完全沒有標籤的小按鈕
                    if (cornerBtn == null && node.isClickable && text.isEmpty() && desc.isEmpty()
                        && node.viewIdResourceName.isNullOrEmpty()
                        && r.centerX() > sw * 0.80 && r.centerY() < sh * 0.12
                        && r.width() in 16..(sw * 0.15).toInt() && r.height() in 16..(sw * 0.15).toInt()
                        && root.packageName?.toString() != "com.android.systemui") {
                        cornerBtn = Rect(r)
                    }
                    // 沒有文字、只有 id 的關閉鈕（例：ia_clickable_close_button、android-store-view-close）
                    val vid = node.viewIdResourceName?.lowercase().orEmpty()
                    if (idClose == null && vid.contains("close") && !vid.contains("enclose")
                        && r.width() in 20..500 && r.height() in 20..500) {
                        idClose = "id:${vid.substringAfterLast('/')}" to Rect(r)
                    }
                }
                for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.add(it to depth + 1) }
            }
        }
        // 候選排序：越靠畫面上方越優先（真正的關閉鈕幾乎都在最上方；廣告圖裡的假 ✕ 常在中間）
        val all = ArrayList<Pair<String, Rect>>()
        all.addAll(textCloses)
        svgClose?.let { all.add(it) }
        idClose?.let { all.add(it) }
        val gr = granted
        if (all.isEmpty() && gr != null) {
            all.add("Reward granted ✕" to Rect(gr.right + gr.height() / 2, gr.top, gr.right + gr.height() * 2, gr.bottom))
        }
        all.sortBy { it.second.centerY() }
        return NodeScan(waitText, all, texts.joinToString(" | "), dump.toString(), cornerBtn, if (loseDialog) resumeRect else null)
    }
}
