package com.asyong.gameauto.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.asyong.gameauto.BuildConfig
import com.asyong.gameauto.games.Games
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

class AutoService : AccessibilityService(), Env {

    companion object {
        val VERSION: String get() = BuildConfig.VERSION_NAME
        private val AD_ACTIVITY_HINTS = listOf(
            ".ads.", "adactivity", "applovin", "unity3d", "mbridge", "mintegral", "ironsource", "vungle", "liftoff",
            "bytedance", "pangle", "inmobi", "fyber", "inneractive", "moloco", "bigo", "chartboost", "facebook.ads",
            "audiencenetwork", "bidmachine", "yandex", "adcolony", "tapjoy",
        )
        @Volatile var instance: AutoService? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loopJob: Job? = null
    private var session = ""
    private val logs = HashMap<String, RunLog>()
    private var current: GameModule? = null
    private lateinit var ad: AdHandler
    private var lastWaitLog = 0L

    // 看門狗：記錄主迴圈目前在做什麼、上次完成一輪的時間；卡太久就重啟迴圈
    @Volatile var step: String = "閒置"
    @Volatile private var lastTickAt = 0L
    private var restarts = 0

    // 懸浮視窗
    private var overlay: LinearLayout? = null
    private var btn: Button? = null
    private var statusView: TextView? = null

    val isRunning: Boolean get() = loopJob?.isActive == true

    // 浮球顯示控制：只在支援的遊戲出現；按 ✕ 收起後，離開遊戲再回來才會再出現
    private var watchJob: Job? = null
    @Volatile private var manualHidden = false
    @Volatile private var overlayShown = false
    private var lastWasGame = false
    private var nonGameCount = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Matcher.init(this)
        Uploader.init(this)
        Pack.init(this)
        ad = AdHandler(this, this)
        showOverlay()
        setOverlayVisible(false)
        startWatcher()
    }

    /** 最近一次前景切換的「套件/類別」（用來判斷廣告商） */
    @Volatile var lastActivity: String = ""

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = e.packageName?.toString() ?: return
        val cls = e.className?.toString() ?: return
        if (pkg == packageName || pkg == "com.android.systemui" || pkg.contains("screenshot") || !cls.contains('.')) return
        lastActivity = "$pkg/$cls"
    }
    override fun onInterrupt() {}

    override fun onDestroy() {
        watchJob?.cancel()
        stopLoop("服務關閉")
        removeOverlay()
        scope.cancel()
        instance = null
        super.onDestroy()
    }

    // ───────────── Env ─────────────

    override val log: RunLog
        get() {
            val id = current?.id ?: "general"
            return logs.getOrPut(id) {
                RunLog(this, id, session).also { it.line("遊戲自動 v$VERSION 開始（${current?.name ?: "一般"}，記錄資料夾：${it.relDir}）") }
            }
        }

    override suspend fun tap(x: Int, y: Int): Boolean {
        if (!waitHeadsUpGone(x, y)) return false
        val prev = step
        step = "點擊 ($x,$y)"
        val r = withTimeoutOrNull(5000) { tapRaw(x, y) }
        step = prev
        if (r == null) log.line("⚠ 點擊 ($x,$y) 5 秒沒有回應，略過")
        return r ?: false
    }

    // ───── 頂端通知橫幅（heads-up）防呆（v1.058）─────
    // 2026/12/30：要點遊戲右上角的 ✕ 時，剛好跳出蝦皮通知橫幅蓋在上面，點到通知就跳去蝦皮。
    // 點螢幕上方之前，先看 systemui 有沒有一個比狀態列高很多的視窗蓋住這個點（＝通知橫幅或下拉選單）；
    // 有的話等它收起（最多 6 秒），還在就這次不點。
    private var huSkips = 0
    private var huDisabled = false

    private fun statusBarPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else (24 * resources.displayMetrics.density).toInt()
    }

    /** systemui 有比狀態列高很多（但不到半個螢幕）的視窗蓋住 (x,y)：通知橫幅 */
    private fun headsUpCovers(x: Int, y: Int): Boolean = try {
        val sb = statusBarPx()
        val screenH = resources.displayMetrics.heightPixels
        val r = android.graphics.Rect()
        windows.any { w ->
            if (w.type != AccessibilityWindowInfo.TYPE_SYSTEM) return@any false
            w.getBoundsInScreen(r)
            if (!r.contains(x, y) || r.height() <= sb * 3 / 2 || r.height() >= screenH / 2) return@any false
            w.root?.packageName?.toString() == "com.android.systemui"
        }
    } catch (e: Exception) { false }

    /** 回傳 false＝通知橫幅一直蓋著，這次不要點 */
    private suspend fun waitHeadsUpGone(x: Int, y: Int): Boolean {
        if (huDisabled || y > resources.displayMetrics.heightPixels * 3 / 10) return true
        if (!headsUpCovers(x, y)) return true
        log.line("  頂端有通知橫幅蓋住 ($x,$y)，等它收起再點")
        var waited = 0
        while (waited < 6000) {
            delay(500); waited += 500
            if (!headsUpCovers(x, y)) { huSkips = 0; log.line("  通知橫幅收起了（${waited / 1000.0} 秒），繼續點"); return true }
        }
        huSkips++
        // 保險：連續 3 次等不到收起，可能是這支手機的 systemui 視窗本來就長這樣，這次執行就不再檢查
        if (huSkips >= 3) {
            huDisabled = true
            log.line("  ⚠ 連續 3 次頂端都被 systemui 視窗蓋住，可能是手機本身的版面，這次執行不再檢查通知橫幅")
            return true
        }
        log.line("  通知橫幅 6 秒都沒收起，這次不點 ($x,$y)")
        return false
    }

    private suspend fun tapRaw(x: Int, y: Int): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val p = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p, 0, 60))
                .build()
            val ok = dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                override fun onCancelled(d: GestureDescription?) { if (cont.isActive) cont.resume(false) }
            }, null)
            if (!ok && cont.isActive) cont.resume(false)
        }
    }

    /** 最新狀態文字（浮球縮小時看不到，主畫面會顯示這個） */
    @Volatile var lastStatus: String = ""
        private set

    override fun status(s: String) {
        lastStatus = s
        statusView?.post { statusView?.text = s }
    }

    override fun startAd(reason: String) {
        current?.let { ad.start(it, reason) }
    }

    /** 目前畫面的元件是否只有遊戲本身（Unity 的「Game view」）——是的話就不是廣告 */
    override fun isGameViewOnly(): Boolean = ad.gameViewOnly()

    override suspend fun swipe(x0: Int, y0: Int, x1: Int, y1: Int, ms: Long): Boolean {
        val r = withTimeoutOrNull(ms + 5000) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    val p = Path().apply { moveTo(x0.toFloat(), y0.toFloat()); lineTo(x1.toFloat(), y1.toFloat()) }
                    val g = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(p, 0, ms))
                        .build()
                    val ok = dispatchGesture(g, object : GestureResultCallback() {
                        override fun onCompleted(d: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                        override fun onCancelled(d: GestureDescription?) { if (cont.isActive) cont.resume(false) }
                    }, null)
                    if (!ok && cont.isActive) cont.resume(false)
                }
            }
        }
        return r ?: false
    }

    override fun back() {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    override suspend fun freshShot(): Bitmap? {
        withContext(Dispatchers.Main) { overlay?.alpha = 0f }
        delay(80)
        return try { withTimeoutOrNull(5000) { screenshot() } }
               finally { withContext(Dispatchers.Main) { overlay?.alpha = 1f } }
    }

    // ───────────── 開始／停止 ─────────────

    fun startLoop() {
        if (isRunning) return
        session = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        logs.clear()
        huSkips = 0; huDisabled = false
        current = null
        ad.cancel()
        Games.ALL.forEach { it.reset() }
        restarts = 0
        launchLoop()
        updateOverlay("執行中：請切到支援的遊戲")
        checkPack(force = true)
    }

    /** 背景檢查範本包（開始時、之後每 6 小時） */
    private fun checkPack(force: Boolean = false) {
        scope.launch(Dispatchers.IO) {
            val before = Pack.lastMessage
            val updated = Pack.refreshIfDue(force)
            if (updated || force || (Pack.lastMessage != before && Pack.lastMessage.contains("失敗"))) log.line(if (updated) "📦 ${Pack.lastMessage}" else "  ${Pack.lastMessage}")
        }
    }

    private fun launchLoop() {
        lastTickAt = SystemClock.uptimeMillis()
        loopJob = scope.launch {
            while (isActive) {
                val t0 = SystemClock.uptimeMillis()
                try {
                    tick()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    log.line("⚠ 例外：${e.javaClass.simpleName} ${e.message}")
                }
                lastTickAt = SystemClock.uptimeMillis()
                checkPack()
                step = "等待下一輪"
                val interval = current?.tickMs ?: 2000L
                delay((interval - (SystemClock.uptimeMillis() - t0)).coerceAtLeast(300))
            }
        }
    }

    /** 看門狗：主迴圈 30 秒沒完成一輪 → 記錄卡在哪一步並重啟迴圈 */
    private fun checkWatchdog() {
        if (!isRunning) return
        val stuck = SystemClock.uptimeMillis() - lastTickAt
        if (stuck < 30_000) return
        restarts++
        log.line("⚠ 主迴圈 ${stuck / 1000} 秒沒有動作（卡在：$step），自動重啟迴圈（第 $restarts 次）")
        loopJob?.cancel()
        launchLoop()
    }

    fun stopLoop(reason: String = "手動停止") {
        loopJob?.cancel()
        loopJob = null
        ad.cancel()
        for ((id, lg) in logs) {
            val g = Games.byId(id)
            lg.line("■ $reason${g?.summary()?.let { if (it.isNotEmpty()) "：$it" else "" } ?: ""}")
            lg.close()
        }
        // 不清掉 logs：停止後還在收尾的那一輪若再寫記錄，會寫進已關閉的記錄（直接丟棄），
        // 不會用同一個資料夾重開一份新的 run.log 去覆蓋電腦上的完整記錄。下次「開始」才清掉。
        updateOverlay("已停止")
    }

    // ───────────── 主迴圈 ─────────────

    private suspend fun tick() {
        step = "讀取前景 App"
        val pkg = topAppPackage()
        step = "截圖"
        // 截圖前先把浮球變透明，避免浮球蓋住遊戲按鈕／文字造成認不出來
        withContext(Dispatchers.Main) { overlay?.alpha = 0f }
        delay(80)
        val bmp = try { withTimeoutOrNull(5000) { screenshot() } }
                  finally { withContext(Dispatchers.Main) { overlay?.alpha = 1f } }
        if (bmp == null) {
            status("截圖失敗")
            log.line("⚠ 截圖失敗或 5 秒沒有回應，略過這一輪")
            return
        }
        try {
            step = "影像比對"
            val scr = Matcher.Screen(bmp)
            if (ad.active) {
                step = "廣告處理"
                ad.tick(pkg, scr)
                return
            }
            val g = Games.byPkg(pkg)
            if (g == null) {
                status("等待支援的遊戲在前景（目前：${pkg ?: "未知"}）")
                return
            }
            current = g
            step = "${g.name} 判斷"
            g.tick(this, scr)
        } finally {
            bmp.recycle()
        }
    }

    private fun topAppPackage(): String? = try {
        windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .maxByOrNull { it.layer }?.root?.packageName?.toString()
            ?: rootInActiveWindow?.packageName?.toString()
    } catch (e: Exception) {
        rootInActiveWindow?.packageName?.toString()
    }

    private suspend fun screenshot(): Bitmap? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val hb = result.hardwareBuffer
                        val bmp = try {
                            Bitmap.wrapHardwareBuffer(hb, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            hb.close()
                        }
                        if (cont.isActive) cont.resume(bmp)
                    }
                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                })
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    // ───────────── 浮球自動顯示／隱藏 ─────────────

    /** 每秒看一次前景：在支援的遊戲 → 顯示；離開遊戲（連續 2 秒）→ 隱藏並停止（廣告處理中除外） */
    private fun startWatcher() {
        watchJob?.cancel()
        watchJob = scope.launch {
            while (isActive) {
                try {
                    val pkg = withContext(Dispatchers.Main) { topAppPackage() }
                    val isGame = Games.byPkg(pkg) != null
                    if (isGame) {
                        nonGameCount = 0
                        if (!lastWasGame) manualHidden = false      // 重新進入遊戲 → 取消手動隱藏
                        lastWasGame = true
                        if (!manualHidden && !overlayShown) setOverlayVisible(true)
                    } else if (pkg == packageName) {
                        // 在「遊戲自動」主畫面：算離開遊戲，回到遊戲時浮球會重新出現（不停止、不影響廣告處理）
                        nonGameCount = 0
                        lastWasGame = false
                    } else if (pkg != null && !ad.active && isRunning && lastWasGame && !isLauncher(pkg)) {
                        // 從遊戲跳到其他 App 但不是桌面（多半是廣告開的商店／瀏覽器／廣告 SDK 畫面）：
                        // 不停止、浮球照樣顯示，交給廣告處理；真的 2 分鐘都沒回遊戲才停止
                        nonGameCount++
                        if (nonGameCount == 1) {
                            log.line("  前景從遊戲跳到 $pkg（${lastActivity}），不是桌面，當作廣告處理")
                            current?.let { ad.start(it, "前景跳到 $pkg") }
                        }
                        if (!manualHidden && !overlayShown) setOverlayVisible(true)
                        if (nonGameCount >= 120) {
                            lastWasGame = false
                            stopLoop("離開遊戲 2 分鐘，自動停止（最後前景：$pkg）")
                            if (overlayShown) setOverlayVisible(false)
                        }
                    } else if (pkg != null && ad.active) {
                        nonGameCount = 0
                        if (!manualHidden && !overlayShown) setOverlayVisible(true)   // 廣告處理中浮球不收起
                    } else if (pkg != null) {
                        nonGameCount++
                        if (nonGameCount >= 2) {
                            lastWasGame = false
                            if (isRunning) stopLoop("離開遊戲（回到桌面：$pkg），自動停止")
                            if (overlayShown) setOverlayVisible(false)
                        }
                    }
                    checkWatchdog()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                }
                delay(1000)
            }
        }
    }

    private var launcherPkgs: Set<String>? = null
    /** 是不是手機桌面（使用者主動離開遊戲） */
    private fun isLauncher(pkg: String): Boolean {
        val set = launcherPkgs ?: try {
            val i = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME)
            packageManager.queryIntentActivities(i, 0).map { it.activityInfo.packageName }.toSet() +
                setOf("com.miui.home", "com.mi.android.globallauncher", "com.android.launcher3", "com.google.android.apps.nexuslauncher")
        } catch (e: Exception) { setOf("com.miui.home", "com.android.launcher3") }.also { launcherPkgs = it }
        return pkg in set || pkg == "com.android.systemui"
    }

    /** 其他 App 裡的廣告畫面（例：Meta 廣告在 com.facebook.katana 的 AudienceNetworkRemoteActivity 播放） */
    fun isForeignAdActivity(pkg: String): Boolean {
        val a = lastActivity
        if (!a.startsWith("$pkg/")) return false
        val c = a.substringAfter('/').lowercase()
        return AD_ACTIVITY_HINTS.any { c.contains(it) }
    }

    /** 遊戲畫面上是不是廣告 SDK 的畫面（前景類別名稱判斷） */
    override fun isAdActivity(gamePkg: String): Boolean {
        val a = lastActivity
        if (!a.startsWith("$gamePkg/")) return false
        val c = a.substringAfter('/').lowercase()
        return AD_ACTIVITY_HINTS.any { c.contains(it) }
    }

    /** 讓主畫面的「顯示懸浮按鈕」使用：取消手動隱藏，回到遊戲時就會出現 */
    fun unhideOverlay() {
        manualHidden = false
        lastWasGame = false
    }

    private fun setOverlayVisible(v: Boolean) {
        overlayShown = v
        overlay?.post { overlay?.visibility = if (v) android.view.View.VISIBLE else android.view.View.GONE }
    }

    private fun hideByUser() {
        if (isRunning) stopLoop("按 ✕ 收起浮球，自動停止")
        manualHidden = true
        setOverlayVisible(false)
    }

    // ───────────── 懸浮視窗 ─────────────

    private var panel: LinearLayout? = null
    private var mini: TextView? = null

    /** 執行中：只留一顆小 ✕（點了停止）；停止時：完整面板 */
    private fun updateOverlay(s: String) {
        lastStatus = s
        btn?.post {
            val running = isRunning
            btn?.text = if (running) "■ 停止" else "▶ 開始"
            btn?.setBackgroundColor(if (running) Color.parseColor("#D32F2F") else Color.parseColor("#2E7D32"))
            statusView?.text = s
            panel?.visibility = if (running) android.view.View.GONE else android.view.View.VISIBLE
            mini?.visibility = if (running) android.view.View.VISIBLE else android.view.View.GONE
        }
    }

    private fun savePos(x: Int, y: Int) {
        getSharedPreferences("overlay", 0).edit().putInt("x", x).putInt("y", y).apply()
    }

    private fun showOverlay() {
        if (overlay != null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dp = resources.displayMetrics.density
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val pnl = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#B3000000"))
            setPadding((6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt())
        }
        // 執行中只顯示的小 ✕（半透明紅色圓形）
        val mn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.parseColor("#B3D32F2F"))
            }
            visibility = android.view.View.GONE
        }
        val b = Button(this).apply {
            text = "▶ 開始"
            setTextColor(Color.WHITE)
            textSize = 13f
            setBackgroundColor(Color.parseColor("#2E7D32"))
            setOnClickListener { if (isRunning) stopLoop() else startLoop() }
        }
        val t = TextView(this).apply {
            text = "遊戲自動 v$VERSION"
            setTextColor(Color.WHITE)
            textSize = 11f
            maxWidth = (200 * dp).toInt()
        }
        val close = Button(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 14f
            setBackgroundColor(Color.parseColor("#616161"))
            setOnClickListener { hideByUser() }
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(b, LinearLayout.LayoutParams((100 * dp).toInt(), (40 * dp).toInt()))
        row.addView(close, LinearLayout.LayoutParams((40 * dp).toInt(), (40 * dp).toInt()).apply { leftMargin = (4 * dp).toInt() })
        pnl.addView(row)
        pnl.addView(t)
        layout.addView(pnl)
        layout.addView(mn, LinearLayout.LayoutParams((36 * dp).toInt(), (36 * dp).toInt()))
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val pref = getSharedPreferences("overlay", 0)
            x = pref.getInt("x", (8 * dp).toInt())
            y = pref.getInt("y", (220 * dp).toInt())
        }
        // 拖曳文字區移動懸浮視窗
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f
        t.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = sx + (e.rawX - tx).toInt(); lp.y = sy + (e.rawY - ty).toInt()
                    try { wm.updateViewLayout(layout, lp) } catch (_: Exception) {}
                }
                MotionEvent.ACTION_UP -> savePos(lp.x, lp.y)
            }
            true
        }
        // 小 ✕：拖曳移動、輕點停止
        var mx = 0; var my = 0; var mtx = 0f; var mty = 0f; var moved = false
        mn.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { mx = lp.x; my = lp.y; mtx = e.rawX; mty = e.rawY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - mtx; val dy = e.rawY - mty
                    if (kotlin.math.abs(dx) > 10 * dp || kotlin.math.abs(dy) > 10 * dp) moved = true
                    if (moved) {
                        lp.x = mx + dx.toInt(); lp.y = my + dy.toInt()
                        try { wm.updateViewLayout(layout, lp) } catch (_: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP -> if (moved) savePos(lp.x, lp.y) else stopLoop()
            }
            true
        }
        try {
            wm.addView(layout, lp)
            overlay = layout; btn = b; statusView = t; panel = pnl; mini = mn
        } catch (_: Exception) {}
    }

    private fun removeOverlay() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        overlay?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        overlay = null; btn = null; statusView = null; panel = null; mini = null
    }
}
