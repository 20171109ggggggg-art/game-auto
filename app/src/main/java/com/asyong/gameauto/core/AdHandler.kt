package com.asyong.gameauto.core

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.content.Context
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
 *  - 倒數文字到 0、或「Reward in」60 秒沒變、或同時出現 Reward granted → 當倒數結束
 *  - 保底：150 秒沒進展 → 返回 → 點角落 → 返回並切回遊戲 → 放棄；單次最長 7 分鐘（倒數中也算）
 *  - v1.055：同一家廣告連續 2 次靠保底才結束、第 3 次又 60 秒沒進展 → 重開遊戲（廣告根本沒有關閉鈕時用）
 *  - v1.055：跳到外部 App 按返回 3 次還在 → 直接切回遊戲；6 次還在 → 回桌面再切回遊戲
 */
class AdHandler(private val svc: AccessibilityService, private val env: Env) {

    companion object {
        private const val TH_REWARD_X = 0.85f
        private const val STALL_FIRST_MS = 150_000L
        private const val STALL_STEP_MS = 30_000L
        private const val AD_MAX_MS = 420_000L
        /** 「Reward in N seconds」文字超過這麼久沒變，也當倒數結束（真的暫停時先留 60 秒給 RESUME 處理） */
        private const val REWARD_IN_STALE_MS = 60_000L
        /** 倒數中每 30 秒記一行、每 60 秒存一次截圖＋元件，方便事後查卡在哪 */
        private const val COUNT_LOG_MS = 30_000L
        private const val COUNT_SHOT_MS = 60_000L
        private val NUM_RE = Regex("\\d+")
        /** 按鈕分數高於這個值不用連續兩輪確認就直接點 */
        private const val TH_INSTANT = 0.95f
        /** 倒數文字多久沒變、但畫面一直在動 → 判定元件文字已凍結（以畫面為準） */
        private const val FROZEN_TEXT_MS = 12_000L

        /** 廣告商辨識：比對前景類別、元件 id／類別、視窗標題（小寫） */
        private val SDK_PATTERNS = listOf(
            "AppLovin" to listOf("applovin"),
            "Google" to listOf("gms.ads", "googleads", "doubleclick", "com.google.android.gms.ads"),
            "Meta" to listOf("facebook.ads", "audiencenetwork"),
            "Unity" to listOf("unity3d.ads", "unity3d.services", "unityads"),
            "Mintegral" to listOf("mbridge", "mintegral"),
            "DT Exchange (Fyber)" to listOf("ia_fyber", "inneractive", "fyber", "ia_clickable", "ia_endcard", "iainternalbrowser"),
            "ironSource" to listOf("ironsource"),
            "Liftoff (Vungle)" to listOf("vungle", "liftoff"),
            "Pangle" to listOf("bytedance", "pangle", "com.bytedance.sdk"),
            "Moloco" to listOf("moloco"),
            "BIGO" to listOf("bigo"),
            "BidMachine" to listOf("bidmachine"),
            "InMobi" to listOf("inmobi"),
            "Chartboost" to listOf("chartboost"),
            "Yandex" to listOf("yandex"),
        )
        /** 這些廣告商按返回通常沒用（模擬器版經驗），保底時跳過「按返回」直接點角落 */
        private val NO_BACK_SDKS = setOf("AppLovin", "Moloco", "Unity")
        /** AppLovin：關閉鈕會淡出，點一下左上角把它叫出來（模擬器版經驗位置，換算成比例） */
        private const val AL_REVEAL_EVERY_MS = 10_000L
        private const val AL_REVEAL_AFTER_MS = 30_000L
        /** Pangle 短劇廣告：倒數（約 30 秒）跑完後要點左上的 » 才會往下走到可關閉的畫面 */
        private val PANGLE_SKIP = Tpl("common/tpl/skip_pangle_tl", 720f, floatArrayOf(0.0f, 0.0f, 0.45f, 0.15f))
        private const val PANGLE_SKIP_TH = 0.75f
        private const val PANGLE_SKIP_EVERY_MS = 10_000L
        /** Unity 試玩廣告：放著不動會一直停在試玩畫面，60 秒沒進展就點一次角落把結尾頁叫出來 */
        private const val UNITY_NUDGE_MS = 90_000L
        /** 同一家廣告連續幾次靠保底結束（間隔 30 秒內）後，下一則再 60 秒沒進展就重開遊戲 */
        private const val RESTART_AFTER_STREAK = 2
        private const val RESTART_GAP_MS = 30_000L
        private const val RESTART_IDLE_MS = 60_000L

        /** 「Reward granted ✕」：模板＋✕ 在模板中心往右幾倍寬（舊手機版、新手機 Google 拼圖廣告版） */
        private val REWARD_XS = listOf(
            Tpl("common/tpl/reward_granted_x", 1159f, floatArrayOf(0.55f, 0.0f, 1.0f, 0.15f)) to 0.40f,
            Tpl("common/tpl/reward_granted_x2", 720f, floatArrayOf(0.50f, 0.0f, 1.0f, 0.15f)) to 0.414f,
        )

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
            // v1.034：新手機（720 寬）上沒抓到的幾種
            Triple("右上白底紅 ✕", Tpl("common/tpl/x_red_square_tr", 720f, floatArrayOf(0.75f, 0.0f, 1.0f, 0.12f)), 0.85f),
            Triple("右上方框 »", Tpl("common/tpl/dbl_chevron_box_tr", 720f, floatArrayOf(0.75f, 0.0f, 1.0f, 0.12f)), 0.90f),
            Triple("右上白圓 ▷|", Tpl("common/tpl/skip_circle_white_tr", 720f, floatArrayOf(0.75f, 0.0f, 1.0f, 0.12f)), 0.85f),
            Triple("左上 Google ✕", Tpl("common/tpl/x_google_tl", 720f, floatArrayOf(0.0f, 0.0f, 0.25f, 0.12f)), 0.88f),
            // v1.035：InMobi 左上灰圈 ⊗（倒數完數字變成 ✕，元件只剩一個 "0"）
            Triple("左上 InMobi ⊗", Tpl("common/tpl/x_inmobi_tl", 720f, floatArrayOf(0.0f, 0.0f, 0.25f, 0.12f)), 0.85f),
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
        /** 系統截圖縮圖等浮在上層的視窗：完全忽略，不算廣告、不算離開遊戲 */
        private val IGNORE_PKGS = setOf("com.miui.screenshot", "com.android.screenshot", "com.google.android.screenshot")
    }

    var active = false
        private set
    // 跨廣告記錄：同一家廣告連續靠保底才結束（例：AppLovin 試玩廣告完全沒有關閉鈕，關了又自己跳出來）
    private var fbStreak = 0
    private var fbEndAt = 0L
    private var fbSdk = ""
    private var restartArmed = false
    private var timedOut = false
    // 跳到外部 App 連續按返回的次數（例：MIUI 安全中心按返回沒用）
    private var extBacks = 0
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
    private var foreignAdLogged = false
    private var gameViewTicks = 0
    /** 最後一次看到倒數文字的時間；左上角 ✕ 很容易是倒數膠囊裡的 ✕，要很確定倒數結束才點 */
    private var lastCountdownAt = 0L
    private var adSeenAt = 0L
    /**
     * 點擊冷卻：同一個位置（依來源分開：元件 node／圖片 tpl／右上無標籤 cn）連點 3 次沒反應 →
     * 冷卻 15 秒後再試，次數不限；每一輪換點法（座標點擊 ↔ 無障礙點擊元件）。
     * 只有每個位置的第一次點擊算「有進展」，重試不算，所以保底計時照樣會走。
     */
    private val coolUntil = HashMap<String, Long>()
    private val tapRound = HashMap<String, Int>()
    private val everTapped = HashSet<String>()
    private var lastTapKey = ""
    private var sameTapCount = 0
    private fun spotKey(src: String, x: Int, y: Int) = "$src:${x / 40},${y / 40}"
    private fun isCooling(key: String, now: Long) = (coolUntil[key] ?: 0L) > now
    /** 這個位置目前是第幾輪（決定點法）；0 = 座標點擊，1 = 無障礙點擊元件 */
    private fun roundOf(key: String) = tapRound[key] ?: 0
    /** 記錄一次點擊；回傳 true 表示算「有進展」 */
    private fun noteTap(key: String, label: String, x: Int, y: Int, now: Long): Boolean {
        tapHistory.add("${(now - startAt) / 1000}s $label($x,$y)")
        if (key == lastTapKey) sameTapCount++ else { lastTapKey = key; sameTapCount = 1 }
        if (sameTapCount >= 3) {
            coolUntil[key] = now + 15_000
            tapRound[key] = roundOf(key) + 1
            sameTapCount = 0
            lastTapKey = ""
            env.log.line("  「$label」($x,$y) 連點 3 次沒有反應，冷卻 15 秒後再試（下一輪改用${if (roundOf(key) % 2 == 1) "無障礙點擊元件" else "座標點擊"}）")
        }
        return everTapped.add(key)
    }
    // 畫面靜止偵測（保底提早）：縮圖幾乎沒變化持續 45 秒、且沒有倒數 → 點四角常見關閉位置
    private var lastSig: IntArray? = null
    private var staticSince = 0L
    private fun signature(bmp: android.graphics.Bitmap): IntArray {
        val small = android.graphics.Bitmap.createScaledBitmap(bmp, 36, 80, true)
        val px = IntArray(36 * 80)
        small.getPixels(px, 0, 36, 0, 0, 36, 80)
        if (small != bmp) small.recycle()
        return IntArray(px.size) { i -> val c = px[i]; ((c shr 16) and 0xff) * 3 + ((c shr 8) and 0xff) * 6 + (c and 0xff) }
    }

    // 倒數文字停住偵測：同一段倒數文字超過 STALE_MS 沒變，視為倒數已結束（有些廣告會殘留「1s」）
    private var waitTextSeen: String? = null
    private var waitTextSince = 0L
    private val STALE_MS = 8_000L
    private var staleLogged = false
    private var zeroLogged = false
    private var grantedLogged = false
    private var lastCountLog = 0L
    private var lastCountShot = 0L
    private var lastPkgSeen: String? = null
    /** 本次廣告的點擊紀錄（結束時印出摘要） */
    private val tapHistory = ArrayList<String>()
    private var unknownDumps = 0
    /** 目前判斷的廣告商（others＝認不出） */
    private var sdk = "未知"
    /** 連續兩輪確認：上一輪看到、還沒點的按鈕 */
    private var pendingKey = ""
    private var lastReveal = 0L
    private var alReveals = 0
    private var pangleTaps = 0
    private var lastPangleTap = 0L
    private var unityNudged = false
    /** 倒數文字上次變化以來，畫面有變化的輪數（判斷元件文字凍結） */
    private var changedTicksSinceText = 0
    private var frozenLogged = false

    /** 連續兩輪看到同一個按鈕才點（分數很高的直接點）；回傳 true＝這輪可以點 */
    private fun confirmTap(key: String, label: String, instant: Boolean): Boolean {
        if (instant || pendingKey == key) { pendingKey = ""; return true }
        pendingKey = key
        env.status("確認按鈕「$label」中…")
        return false
    }

    private fun detectSdk(nodesDump: String): String {
        val act = ((env as? AutoService)?.lastActivity ?: "").lowercase()
        val hay = act + "\n" + nodesDump.lowercase()
        for ((name, pats) in SDK_PATTERNS) if (pats.any { hay.contains(it) }) return name
        return "其他"
    }

    /** 倒數文字裡的數字全部是 0（例：Reward in 0 seconds、0s）→ 倒數其實已結束 */
    private fun isZeroCountdown(t: String): Boolean {
        val nums = NUM_RE.findAll(t).map { it.value.toIntOrNull() ?: -1 }.toList()
        return nums.isNotEmpty() && nums.all { it == 0 }
    }

    /** 存截圖並在點擊位置畫紅框＋十字，一眼看出點了哪裡 */
    private fun markedShot(bmp: android.graphics.Bitmap, tag: String, x: Int, y: Int, r: Rect? = null): String {
        return try {
            val copy = bmp.copy(android.graphics.Bitmap.Config.ARGB_8888, true)
            val c = android.graphics.Canvas(copy)
            val p = android.graphics.Paint().apply {
                color = android.graphics.Color.RED; style = android.graphics.Paint.Style.STROKE
                strokeWidth = (bmp.width / 180f).coerceAtLeast(3f); isAntiAlias = true
            }
            if (r != null) c.drawRect(r, p)
            val k = bmp.width / 24f
            c.drawCircle(x.toFloat(), y.toFloat(), k, p)
            c.drawLine(x - k * 1.5f, y.toFloat(), x + k * 1.5f, y.toFloat(), p)
            c.drawLine(x.toFloat(), y - k * 1.5f, x.toFloat(), y + k * 1.5f, p)
            val name = env.log.shot(copy, tag)
            copy.recycle()
            name
        } catch (e: Exception) { env.log.shot(bmp, tag) }
    }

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
        leftGameTicks = 0; foreignAdLogged = false
        gameViewTicks = 0
        lastCountdownAt = 0
        coolUntil.clear(); tapRound.clear(); everTapped.clear()
        lastTapKey = ""; sameTapCount = 0
        lastSig = null; staticSince = now
        zeroLogged = false; grantedLogged = false
        lastCountLog = 0; lastCountShot = 0
        lastPkgSeen = null
        tapHistory.clear(); unknownDumps = 0
        sdk = "未知"; pendingKey = ""; lastReveal = 0; alReveals = 0
        pangleTaps = 0; lastPangleTap = 0; unityNudged = false
        changedTicksSinceText = 0; frozenLogged = false
        timedOut = false; extBacks = 0
        restartArmed = fbStreak >= RESTART_AFTER_STREAK && now - fbEndAt < RESTART_GAP_MS
        env.log.line("▶ 進入廣告處理：$reason")
        if (restartArmed) env.log.line("  （前面 $fbStreak 則 $fbSdk 廣告都靠保底才結束；這則再 ${RESTART_IDLE_MS / 1000} 秒沒進展就重開遊戲）")
        env.status("廣告處理中…")
    }

    fun cancel() { active = false; game = null }

    private fun finish(msg: String) {
        val now = SystemClock.uptimeMillis()
        if (stallStep >= 1 || timedOut) {
            fbStreak = if (sdk == fbSdk && now - fbEndAt < RESTART_GAP_MS) fbStreak + 1 else 1
            fbSdk = sdk; fbEndAt = now
        } else fbStreak = 0
        active = false
        game = null
        env.log.line(msg)
        if (tapHistory.isNotEmpty() || unknownDumps > 0) {
            env.log.line("  本次廣告摘要（$sdk）：點擊 ${tapHistory.size} 次〔${tapHistory.takeLast(12).joinToString("；")}〕、未辨識截圖 $unknownDumps 次")
        }
        env.status("等待中…")
    }

    /** 每輪呼叫；pkg = 目前前景 App */
    suspend fun tick(pkg: String?, scr: Matcher.Screen) {
        val g = game ?: run { active = false; return }
        val now = SystemClock.uptimeMillis()
        val sec = (now - startAt) / 1000
        staticUpdatedThisTick = false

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
        if (pkg in IGNORE_PKGS) { env.status("截圖中，暫停判斷…"); return }
        if (pkg != lastPkgSeen) {
            if (lastPkgSeen != null) env.log.line("  前景切換：$lastPkgSeen → $pkg（${sec}s）")
            lastPkgSeen = pkg
        }
        val foreignAd = pkg != g.pkg && ((env as? AutoService)?.isForeignAdActivity(pkg) == true || env.isAdActivity(g.pkg) || pkg.startsWith("com.facebook."))
        if (foreignAd && leftGameTicks == 0 && !foreignAdLogged) {
            foreignAdLogged = true
            env.log.line("  廣告在其他 App 裡播放（${(env as? AutoService)?.lastActivity}），照一般廣告處理")
        }
        if (pkg != g.pkg && pkg !in EXTERNAL_PKGS && !foreignAd) {
            leftGameTicks++
            if (leftGameTicks == 1) env.log.line("  前景是其他 App（$pkg），暫停廣告處理，不在其他 App 點擊")
            env.status("前景是其他 App，暫停廣告處理")
            if (leftGameTicks == LEFT_GAME_TICKS) {
                env.log.line("  其他 App（$pkg）停留 ${LEFT_GAME_TICKS} 輪，按返回試著回遊戲")
                env.back()
            }
            if (leftGameTicks >= LEFT_GAME_TICKS * 2) finish("■ 離開遊戲到其他 App（$pkg），結束廣告處理（${sec}s）")
            return
        }
        leftGameTicks = 0

        // 跳到商店／瀏覽器 → 返回
        if (pkg in EXTERNAL_PKGS) {
            if (!adSeen) {
                adSeen = true
                adSeenAt = now
                env.log.line("  廣告已出現（${sec}s，跳到 $pkg）")
            }
            extBacks++
            when {
                extBacks >= 6 && extBacks % 3 == 0 -> {
                    env.log.line("  外部 App（$pkg）按返回 ${extBacks - 1} 次還在，回桌面再切回遊戲（${sec}s）")
                    svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                    delay(1200)
                    bringToFront(g.pkg)
                    delay(1500)
                }
                extBacks == 4 -> {
                    env.log.line("  外部 App（$pkg）按返回 3 次還在，直接切回遊戲（${sec}s）")
                    bringToFront(g.pkg)
                    delay(1500)
                }
                else -> {
                    if (extBacks <= 3) env.log.line("  廣告跳到外部（$pkg），按返回")
                    env.back()
                    delay(1500)
                }
            }
            return
        }
        extBacks = 0

        (env as? AutoService)?.step = "讀取廣告元件"
        val nodes = scanNodes()
        (env as? AutoService)?.step = "廣告判斷"
        if (pkg == g.pkg || pkg !in EXTERNAL_PKGS) {
            val s2 = detectSdk(nodes.dump)
            if (s2 != "其他" && s2 != sdk) {
                env.log.line("  廣告商：$s2（前景＝${(env as? AutoService)?.lastActivity ?: "?"}，${sec}s）")
                sdk = s2
            } else if (sdk == "未知") {
                sdk = s2
                env.log.line("  廣告商：$s2（前景＝${(env as? AutoService)?.lastActivity ?: "?"}，${sec}s）")
            }
        }
        // 元件只有「Game view」＝遊戲自己的畫面（例如被浮球擋住沒認出來的辦公室），不是廣告：
        // 連續 2 輪就結束廣告處理，而且絕不在遊戲畫面上點角落
        if (pkg == g.pkg && isOnlyGameView(nodes.summary)) {
            gameViewTicks++
            if (gameViewTicks >= 2) {
                finish("■ 畫面是遊戲本身（只有 Game view），不是廣告，結束廣告處理（${sec}s）")
            } else env.status("確認是不是廣告…")
            return
        }
        // 確認畫面上真的有遊戲以外的東西才算「廣告已出現」（對話框關閉動畫、截圖縮圖都不算）
        if (!adSeen) {
            adSeen = true
            adSeenAt = now
            env.log.line("  廣告已出現（${sec}s，$pkg）")
        }
        gameViewTicks = 0
        // 單次廣告最長時間：不管是否在倒數都要檢查（以前倒數中會跳過，曾因倒數文字凍結卡 1.5 小時）
        if (now - startAt > AD_MAX_MS) {
            env.log.line("  ✖ 廣告處理超過 ${AD_MAX_MS / 1000} 秒（倒數文字＝${nodes.waitText ?: "無"}），元件文字＝${nodes.summary.take(200)}")
            val name = env.log.shot(scr.bmp, "ad_timeout")
            env.log.text("ad_timeout_nodes", "截圖：$name\n套件：$pkg\n\n${nodes.dump}")
            env.back()
            delay(1000)
            bringToFront(g.pkg)
            timedOut = true
            finish("✖ 廣告處理超過 ${AD_MAX_MS / 1000} 秒，按返回並切回遊戲")
            return
        }
        // 同一家廣告一直關不掉（前面連續幾則都靠保底才結束）→ 這則 60 秒沒進展就重開遊戲
        if (restartArmed && sdk == fbSdk && now - lastProgress >= RESTART_IDLE_MS) {
            restartGame(g, scr, sec)
            return
        }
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
        var waitText = nodes.waitText
        if (waitText != null) {
            val screenChanged = updateStatic(scr)
            if (waitText != waitTextSeen) {
                waitTextSeen = waitText
                waitTextSince = now
                staleLogged = false
                changedTicksSinceText = 0
                frozenLogged = false
            } else if (screenChanged) changedTicksSinceText++
            // 「Reward in N seconds」通常只有廣告被暫停時才會停住，所以給 60 秒；其他倒數文字 8 秒
            val staleLimit = if (waitText.lowercase().contains("reward in")) REWARD_IN_STALE_MS else STALE_MS
            when {
                isZeroCountdown(waitText) -> {
                    if (!zeroLogged) {
                        zeroLogged = true
                        env.log.line("  倒數文字「$waitText」已到 0，視為倒數結束（${sec}s）")
                    }
                    waitText = null
                }
                nodes.granted -> {
                    if (!grantedLogged) {
                        grantedLogged = true
                        env.log.line("  同時出現倒數「$waitText」跟「Reward granted」，以 Reward granted 為準（${sec}s）")
                    }
                    waitText = null
                }
                // 以畫面為準：倒數文字 12 秒沒變、但畫面一直在變（至少 3 輪），表示元件文字凍結了（實際畫面早就換了）
                now - waitTextSince > FROZEN_TEXT_MS && changedTicksSinceText >= 3 -> {
                    if (!frozenLogged) {
                        frozenLogged = true
                        env.log.line("  倒數文字「$waitText」${(now - waitTextSince) / 1000} 秒沒變，但畫面一直在變（${changedTicksSinceText} 次），判定元件文字凍結，改以畫面為準（${sec}s）")
                        val name = env.log.shot(scr.bmp, "ad_text_frozen")
                        env.log.text("ad_text_frozen_nodes", "截圖：$name\n套件：$pkg\n\n${nodes.dump}")
                    }
                    waitText = null
                }
                // 以畫面為準：截圖已經看到「Reward granted ✕」
                now - waitTextSince > 4_000 && findRewardX(scr).first >= TH_REWARD_X -> {
                    if (!grantedLogged) {
                        grantedLogged = true
                        env.log.line("  元件還顯示倒數「$waitText」，但畫面已出現「Reward granted ✕」，以畫面為準（${sec}s）")
                    }
                    waitText = null
                }
                now - waitTextSince > staleLimit -> {
                    if (!staleLogged) {
                        staleLogged = true
                        env.log.line("  倒數文字「$waitText」停住超過 ${staleLimit / 1000} 秒，視為倒數已結束（${sec}s）")
                        val name = env.log.shot(scr.bmp, "ad_countdown_stale")
                        env.log.text("ad_countdown_stale_nodes", "截圖：$name\n套件：$pkg\n\n${nodes.dump}")
                    }
                    waitText = null
                }
            }
        } else {
            waitTextSeen = null
        }
        if (waitText != null) {
            lastCountdownAt = now
            if (!wasCounting) {
                env.log.line("  廣告倒數中：${waitText}（${sec}s）")
                lastCountLog = now; lastCountShot = now
            } else {
                if (now - lastCountLog >= COUNT_LOG_MS) {
                    lastCountLog = now
                    env.log.line("  …仍在倒數：${waitText}（文字 ${(now - waitTextSince) / 1000} 秒沒變，畫面靜止 ${(now - staticSince) / 1000} 秒，${sec}s，關閉候選 ${nodes.closes.size} 個${nodes.closes.take(3).joinToString("") { "「${it.first}」(${it.second.centerX()},${it.second.centerY()})" }}）")
                }
                if (now - lastCountShot >= COUNT_SHOT_MS) {
                    lastCountShot = now
                    val name = env.log.shot(scr.bmp, "ad_counting")
                    env.log.text("ad_counting_nodes", "截圖：$name\n套件：$pkg\n倒數文字：$waitText\n\n${nodes.dump}")
                }
            }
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
        val hit = nodes.closes.firstOrNull { !isCooling(spotKey("node", it.second.centerX(), it.second.centerY()), now) }
        if (hit != null && !confirmTap(spotKey("node", hit.second.centerX(), hit.second.centerY()), hit.first, false)) {
            return
        }
        if (hit != null) {
            val r = hit.second
            val key = spotKey("node", r.centerX(), r.centerY())
            val useNodeClick = roundOf(key) % 2 == 1 && hit.third != null
            env.log.line("  點擊廣告按鈕「${hit.first}」於 (${r.centerX()},${r.centerY()})${if (useNodeClick) "〔無障礙點擊〕" else ""}（${sec}s）")
            markedShot(scr.bmp, "ad_click_node", r.centerX(), r.centerY(), r)
            if (useNodeClick) {
                if (!clickNode(hit.third!!)) env.tap(r.centerX(), r.centerY())
            } else {
                env.tap(r.centerX(), r.centerY())
            }
            if (noteTap(key, hit.first, r.centerX(), r.centerY(), now)) { lastProgress = now; stallStep = 0 }
            delay(1500)
            return
        }

        (env as? AutoService)?.step = "比對 Reward granted ✕"
        val (rxScore, rxX, rxY) = findRewardX(scr)
        if (rxScore >= TH_REWARD_X && !isCooling(spotKey("tpl", rxX, rxY), now)) {
            if (!confirmTap(spotKey("tpl", rxX, rxY), "Reward granted ✕", rxScore >= TH_INSTANT)) return
            val x = rxX
            env.log.line("  偵測到「Reward granted ✕」（${"%.2f".format(rxScore)}），點 ✕ 於 ($x,$rxY)（${sec}s）")
            markedShot(scr.bmp, "ad_click_reward_x", x, rxY)
            env.tap(x, rxY)
            if (noteTap(spotKey("tpl", x, rxY), "Reward granted ✕", x, rxY, now)) { lastProgress = now; stallStep = 0 }
            delay(1500)
            return
        }

        (env as? AutoService)?.step = "比對右上角按鈕"
        var bestCorner = 0f
        for ((label, t, th) in CORNER_TPLS + Pack.corner()) {
            val h = scr.find(label, t)
            if (h.score > bestCorner) bestCorner = h.score
            if (h.score >= th && label.startsWith("左上")) {
                // 左上 ✕ 可能是「✕ Reward in N seconds」倒數膠囊：廣告出現 45 秒內、或 15 秒內看過倒數文字，就不點
                val sinceSeen = now - adSeenAt
                val sinceCountdown = now - lastCountdownAt
                if (sinceSeen < 45_000 || (lastCountdownAt > 0 && sinceCountdown < 15_000)) continue
            }
            // 圖片比對跟元件分開計算冷卻：元件點太早被冷卻，不影響圖片認到 ✕ 時直接點
            if (h.score >= th && !isCooling(spotKey("tpl", h.cx, h.cy), now)) {
                if (!confirmTap(spotKey("tpl", h.cx, h.cy), label, h.score >= TH_INSTANT)) return
                env.log.line("  偵測到「$label」（${"%.2f".format(h.score)}），點擊於 (${h.cx},${h.cy})（${sec}s）")
                markedShot(scr.bmp, "ad_click_corner", h.cx, h.cy)
                env.tap(h.cx, h.cy)
                if (noteTap(spotKey("tpl", h.cx, h.cy), label, h.cx, h.cy, now)) { lastProgress = now; stallStep = 0 }
                delay(1500)
                return
            }
        }

        // 右上角無標籤按鈕：廣告出現 30 秒以上、且 15 秒內沒看到倒數文字才點
        nodes.cornerBtn?.let { r ->
            val okTime = now - adSeenAt >= 30_000 && (lastCountdownAt == 0L || now - lastCountdownAt >= 15_000)
            if (okTime && !isCooling(spotKey("cn", r.centerX(), r.centerY()), now)) {
                if (!confirmTap(spotKey("cn", r.centerX(), r.centerY()), "右上無標籤按鈕", false)) return
                env.log.line("  點擊右上角無標籤按鈕於 (${r.centerX()},${r.centerY()})（${sec}s）")
                markedShot(scr.bmp, "ad_click_corner_node", r.centerX(), r.centerY(), r)
                env.tap(r.centerX(), r.centerY())
                if (noteTap(spotKey("cn", r.centerX(), r.centerY()), "右上無標籤按鈕", r.centerX(), r.centerY(), now)) { lastProgress = now; stallStep = 0 }
                delay(1500)
                return
            }
        }

        pendingKey = ""

        // Pangle：倒數結束（或廣告出現 40 秒後都沒倒數）還找不到關閉鈕 → 點左上的 »，每 10 秒一次、最多 3 次
        val countdownDone = if (lastCountdownAt != 0L) now - lastCountdownAt >= 5_000 else now - adSeenAt >= 40_000
        if (sdk == "Pangle" && countdownDone && pangleTaps < 3 && now - lastPangleTap >= PANGLE_SKIP_EVERY_MS) {
            val h = scr.find("skip_pangle_tl", PANGLE_SKIP)
            if (h.score >= PANGLE_SKIP_TH) {
                pangleTaps++; lastPangleTap = now
                env.log.line("  Pangle：倒數已結束，點左上 »（${"%.2f".format(h.score)}）於 (${h.cx},${h.cy})，第 $pangleTaps 次（${sec}s）")
                markedShot(scr.bmp, "ad_pangle_skip", h.cx, h.cy)
                env.tap(h.cx, h.cy)
                tapHistory.add("${sec}s Pangle»(${h.cx},${h.cy})")
                lastProgress = now; stallStep = 0
                delay(800)
                return
            }
        }

        // Unity 試玩：右上角很淡的白色 ▷|（跳過），出現就點
        if (sdk == "Unity") {
            val sk = findUnitySkip(scr.bmp)
            if (sk != null && !isCooling(spotKey("tpl", sk.first, sk.second), now)) {
                val key = spotKey("tpl", sk.first, sk.second)
                if (!confirmTap(key, "Unity ▷|", false)) return
                env.log.line("  偵測到 Unity 右上 ▷|（白色像素 ${sk.third}），點擊於 (${sk.first},${sk.second})（${sec}s）")
                markedShot(scr.bmp, "ad_unity_skip", sk.first, sk.second)
                env.tap(sk.first, sk.second)
                if (noteTap(key, "Unity ▷|", sk.first, sk.second, now)) { lastProgress = now; stallStep = 0 }
                delay(800)
                return
            }
        }

        // Unity 試玩：90 秒沒進展就點一次角落（點到就會跳結尾頁，結尾頁的 ✕ 由模板處理）
        if (sdk == "Unity" && !unityNudged && now - adSeenAt >= UNITY_NUDGE_MS && now - lastProgress >= UNITY_NUDGE_MS) {
            unityNudged = true
            env.log.line("  Unity 試玩廣告 ${(now - lastProgress) / 1000} 秒沒進展，點角落叫出結尾頁（${sec}s）")
            markedShot(scr.bmp, "ad_unity_nudge", (scr.fullW * 0.93f).toInt(), (scr.fullH * 0.065f).toInt())
            tapCornersUntilLeft(scr, listOf(0.93f to 0.065f, 0.07f to 0.065f), sec)
            return
        }

        // AppLovin：關閉鈕會淡出看不到，每 10 秒點一下左上角把它叫出來（沒在倒數、廣告出現 30 秒後）
        if (sdk == "AppLovin" && now - adSeenAt >= AL_REVEAL_AFTER_MS && now - lastReveal >= AL_REVEAL_EVERY_MS
            && (lastCountdownAt == 0L || now - lastCountdownAt >= 15_000)) {
            lastReveal = now
            alReveals++
            // v1.058：每隔一次改點右上（12/30 實測關閉鈕是隱形的，在右上 (0.93,0.078)，原本要等畫面靜止 45 秒才點到）
            if (alReveals % 2 == 0) {
                env.log.line("  AppLovin：左上叫不出關閉鈕，試點右上角隱形關閉鈕（${sec}s）")
                markedShot(scr.bmp, "ad_applovin_reveal", (scr.fullW * 0.93f).toInt(), (scr.fullH * 0.078f).toInt())
                tapCornersUntilLeft(scr, listOf(0.93f to 0.078f, 0.93f to 0.065f), sec)
                return
            }
            val x = (scr.fullW * 0.098f).toInt(); val y = (scr.fullH * 0.045f).toInt()
            env.log.line("  AppLovin：點左上角 ($x,$y) 叫出淡出的關閉鈕（${sec}s）")
            markedShot(scr.bmp, "ad_applovin_reveal", x, y)
            env.tap(x, y)
            tapHistory.add("${sec}s AppLovin喚出($x,$y)")
            delay(600)
            return
        }

        if (now - lastDump > 15_000) {
            lastDump = now
            unknownDumps++
            env.log.line("  未辨識的廣告畫面（$pkg，${sec}s，廣告商=$sdk，RewardX=${"%.2f".format(rxScore)}，右上角=${"%.2f".format(bestCorner)}，畫面靜止 ${(now - staticSince) / 1000}s，距上次進展 ${(now - lastProgress) / 1000}s）：元件文字＝${nodes.summary.take(160)}")
            val name = env.log.shot(scr.bmp, "ad_unknown")
            env.log.text("ad_unknown_nodes", "截圖：$name\n套件：$pkg\n\n${nodes.dump}")
        }
        env.status("廣告中，尚未出現關閉鈕（${sec}s）")

        // 畫面靜止 45 秒（縮圖幾乎沒變）、且 15 秒內沒有倒數 → 先點四角常見關閉位置（不按返回，避免失去獎勵）
        if (!staticUpdatedThisTick) updateStatic(scr)
        val noCountdown = lastCountdownAt == 0L || now - lastCountdownAt >= 15_000
        if (now - staticSince >= 45_000 && noCountdown) {
            env.log.line("  畫面靜止 ${(now - staticSince) / 1000} 秒，點四角常見關閉位置（${sec}s）")
            env.log.shot(scr.bmp, "ad_static")
            tapCornersUntilLeft(scr, listOf(0.93f to 0.065f, 0.07f to 0.065f, 0.93f to 0.078f, 0.07f to 0.078f), sec)
            staticSince = now
            return
        }

        val stuck = now - lastProgress
        when {
            stallStep == 0 && stuck > STALL_FIRST_MS -> {
                if (sdk in NO_BACK_SDKS) {
                    env.log.line("  ${stuck / 1000} 秒認不出按鈕，保底 1/3：$sdk 按返回通常沒用，略過返回")
                } else {
                    env.log.line("  ${stuck / 1000} 秒認不出按鈕，保底 1/3：按返回（$sdk）")
                    env.back()
                }
                stallStep = 1; stallAt = now
            }
            stallStep == 1 && now - stallAt > STALL_STEP_MS -> {
                env.log.line("  保底 2/3：點右上、左上角常見關閉位置")
                tapCornersUntilLeft(scr, listOf(0.93f to 0.065f, 0.07f to 0.065f), sec)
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

    /** 更新畫面靜止計時（縮圖平均灰階差 > 2 視為有變化） */
    private var staticUpdatedThisTick = false
    /** 回傳這輪畫面是否有變化 */
    private fun updateStatic(scr: Matcher.Screen): Boolean {
        staticUpdatedThisTick = true
        val now = SystemClock.uptimeMillis()
        val sig = signature(scr.bmp)
        val prev = lastSig
        var changed = false
        if (prev != null) {
            var diff = 0L
            for (i in sig.indices) diff += kotlin.math.abs(sig[i] - prev[i])
            if (diff / sig.size > 20) { staticSince = now; changed = true }
        }
        lastSig = sig
        return changed
    }

    /**
     * Unity 試玩廣告右上角的 ▷|：白色三角形＋直槓，疊在半透明灰圈上，模板比對太小太淡抓不到，
     * 改成直接數白色像素：範圍 x 88.5%~95%、y 5%~8%，白點組成 18×18 左右的方塊、右邊是一條直槓、中間有空隙
     * 回傳（x, y, 白點數）
     */
    private fun findUnitySkip(bmp: android.graphics.Bitmap): Triple<Int, Int, Int>? {
        val w = bmp.width; val h = bmp.height
        val x0 = (w * 0.885f).toInt(); val x1 = (w * 0.95f).toInt()
        val y0 = (h * 0.05f).toInt(); val y1 = (h * 0.08f).toInt()
        val rw = x1 - x0; val rh = y1 - y0
        if (rw <= 0 || rh <= 0) return null
        val px = IntArray(rw * rh)
        bmp.getPixels(px, 0, rw, x0, y0, rw, rh)
        val white = BooleanArray(px.size)
        var n = 0; var minX = rw; var maxX = -1; var minY = rh; var maxY = -1
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xff; val g = (c shr 8) and 0xff; val b = c and 0xff
            val mn = minOf(r, g, b); val mx = maxOf(r, g, b)
            if (mn >= 210 && mx - mn <= 30) {
                white[i] = true; n++
                val x = i % rw; val y = i / rw
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
            }
        }
        val s = w / 720f
        if (n < 60 * s * s || n > 400 * s * s) return null
        val bw = maxX - minX + 1; val bh = maxY - minY + 1
        if (bw < 8 * s || bw > 30 * s || bh < 8 * s || bh > 30 * s) return null
        // 右邊 4 欄要有一條直槓
        var rightRows = 0
        for (y in minY..maxY) {
            var any = false
            for (x in maxOf(minX, maxX - 3)..maxX) if (white[y * rw + x]) { any = true; break }
            if (any) rightRows++
        }
        if (rightRows < 0.6f * bh) return null
        // 左半邊要有三角形
        var left = 0
        for (y in minY..maxY) for (x in minX until minX + bw / 2) if (white[y * rw + x]) left++
        if (left < 15 * s * s) return null
        // 三角形跟直槓中間要有空白欄
        var gap = false
        for (x in minX..maxX) {
            var any = false
            for (y in minY..maxY) if (white[y * rw + x]) { any = true; break }
            if (!any) { gap = true; break }
        }
        if (!gap) return null
        return Triple(x0 + (minX + maxX) / 2, y0 + (minY + maxY) / 2, n)
    }

    /** 最高分的「Reward granted ✕」：回傳（分數, ✕的x, ✕的y） */
    private fun findRewardX(scr: Matcher.Screen): Triple<Float, Int, Int> {
        var best = Triple(0f, 0, 0)
        for ((i, pair) in REWARD_XS.withIndex()) {
            val (t, off) = pair
            val h = scr.find("reward_granted_x$i", t)
            if (h.score > best.first) best = Triple(h.score, h.cx + (h.w * off).toInt(), h.cy)
        }
        return best
    }

    /**
     * 依序點角落，每點一下就確認還在不在廣告：已經回到遊戲（只剩 Game view）就停，
     * 不然剩下的角落會點到遊戲本身的按鈕（例：左上齒輪＝設定）
     */
    /** 前景還是廣告 SDK 的畫面（依前景類別名稱） */
    private fun adActivityNow(): Boolean {
        val a = (svc as? AutoService)?.lastActivity ?: return false
        val pkg = a.substringBefore('/')
        return pkg.isNotEmpty() && (svc as AutoService).isAdActivity(pkg)
    }

    private suspend fun tapCornersUntilLeft(scr: Matcher.Screen, pts: List<Pair<Float, Float>>, sec: Long) {
        val w = scr.fullW; val h = scr.fullH
        val wasAd = adActivityNow()
        for ((i, p) in pts.withIndex()) {
            val x = (w * p.first).toInt(); val y = (h * p.second).toInt()
            env.tap(x, y)
            tapHistory.add("${sec}s 角落($x,$y)")
            // 廣告關掉的動畫要一點時間：最多等 3.5 秒，每 0.5 秒看一次是不是已回到遊戲
            // （之前只等 1.2 秒，廣告其實已關，第二點就點到遊戲左上角的金幣 → 跳到商城）
            var left = false
            for (k in 0 until 7) {
                delay(500)
                left = (wasAd && !adActivityNow()) ||
                    try { isOnlyGameView(scanNodes().summary) } catch (e: Exception) { false }
                if (left) break
            }
            if (left) {
                env.log.line("  點角落 ($x,$y) 後已回到遊戲，停止點其他角落（第 ${i + 1}/${pts.size} 點）")
                return
            }
        }
    }

    /** 廣告完全關不掉：回桌面 → 結束遊戲背景程序 → 用清空工作的方式重新啟動遊戲（廣告畫面會一起被清掉） */
    private suspend fun restartGame(g: GameModule, scr: Matcher.Screen, sec: Long) {
        env.log.line("  ✖ $sdk 廣告連續 $fbStreak 次靠保底才結束，這則又 ${RESTART_IDLE_MS / 1000} 秒沒進展 → 重開遊戲（${sec}s）")
        env.log.shot(scr.bmp, "ad_restart_game")
        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        delay(1500)
        try {
            (svc.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).killBackgroundProcesses(g.pkg)
        } catch (e: Exception) {
            env.log.line("  結束遊戲背景程序失敗：${e.javaClass.simpleName}")
        }
        delay(1500)
        svc.packageManager.getLaunchIntentForPackage(g.pkg)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            try { svc.startActivity(it) } catch (e: Exception) { env.log.line("  重新啟動遊戲失敗：${e.javaClass.simpleName}") }
        }
        delay(5000)
        fbStreak = 0; restartArmed = false
        stallStep = 0
        finish("✖ 廣告關不掉，已重開遊戲（${sec}s）")
    }

    private fun bringToFront(pkg: String) {
        svc.packageManager.getLaunchIntentForPackage(pkg)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            try { svc.startActivity(it) } catch (_: Exception) {}
        }
    }

    private fun isOnlyGameView(summary: String): Boolean {
        val parts = summary.split(" | ").map { it.trim() }.filter { it.isNotEmpty() }
        return parts.isNotEmpty() && parts.all { it.equals("Game view", ignoreCase = true) }
    }

    /** 給 Env.isGameViewOnly() 用：即時掃一次元件 */
    fun gameViewOnly(): Boolean = try { isOnlyGameView(scanNodes().summary) } catch (e: Exception) { false }

    /** 用無障礙動作點擊元件（自己不能點就往上找可點的父元件） */
    private fun clickNode(n: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = n
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable) return try { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (e: Exception) { false }
            cur = cur.parent
            depth++
        }
        return false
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
        val closes: List<Triple<String, Rect, AccessibilityNodeInfo?>>,
        val summary: String, val dump: String,
        /** 右上角沒有任何標籤的小按鈕（很多廣告的 ✕／» 都是這種） */
        val cornerBtn: Rect?,
        /** 「Close Ad? You will lose your reward」對話框的 RESUME 鈕 */
        val resume: Rect?,
        /** 畫面上有「Reward granted／獎勵已發放」 */
        val granted: Boolean,
    )

    private fun scanNodes(): NodeScan {
        var waitText: String? = null
        var granted: Rect? = null
        var idClose: Triple<String, Rect, AccessibilityNodeInfo?>? = null
        val textCloses = ArrayList<Triple<String, Rect, AccessibilityNodeInfo?>>()
        var svgClose: Triple<String, Rect, AccessibilityNodeInfo?>? = null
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
            if (root.packageName?.toString() in IGNORE_PKGS) continue        // 略過系統截圖縮圖
            dump.append("== window type=${w.type} layer=${w.layer} pkg=${root.packageName} title=${w.title ?: ""} class=${root.className ?: ""}\n")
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
                            textCloses.add(Triple(s, Rect(r), node))
                        }
                    }
                    // 文字其實是 SVG 圖示的按鈕（例：IAInterstitial 結束畫面右上 ✕）→ 解碼看是不是「關閉」圖示
                    if (svgClose == null && node.isClickable && text.contains("svg+xml;base64,")
                        && r.width() in 20..400 && r.height() in 20..400 && isCloseSvg(text)) {
                        svgClose = Triple("SVG ✕", Rect(r), node)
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
                        idClose = Triple("id:${vid.substringAfterLast('/')}", Rect(r), node)
                    }
                }
                for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.add(it to depth + 1) }
            }
        }
        // 候選排序：越靠畫面上方越優先（真正的關閉鈕幾乎都在最上方；廣告圖裡的假 ✕ 常在中間）
        val all = ArrayList<Triple<String, Rect, AccessibilityNodeInfo?>>()
        all.addAll(textCloses)
        svgClose?.let { all.add(it) }
        idClose?.let { all.add(it) }
        val gr = granted
        if (all.isEmpty() && gr != null) {
            all.add(Triple("Reward granted ✕", Rect(gr.right + gr.height() / 2, gr.top, gr.right + gr.height() * 2, gr.bottom), null))
        }
        all.sortBy { it.second.centerY() }
        return NodeScan(waitText, all, texts.joinToString(" | "), dump.toString(), cornerBtn, if (loseDialog) resumeRect else null, granted != null)
    }
}
