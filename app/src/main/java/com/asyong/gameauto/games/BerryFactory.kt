package com.asyong.gameauto.games

import com.asyong.gameauto.core.AdHome
import com.asyong.gameauto.core.Env
import com.asyong.gameauto.core.GameModule
import com.asyong.gameauto.core.Matcher
import com.asyong.gameauto.core.Tpl
import android.os.SystemClock
import kotlinx.coroutines.delay

/**
 * Berry Factory Tycoon（com.mysterytag.berryfactory）倉庫訂單畫面：
 *  - 倒數「Until new orders」→ 不動作（下方「GET ▶」看廣告立即取單不點）
 *  - 綠色 ACCEPT → 直接接單
 *  - 藍色「▶ ACCEPT」VIP → 點下去看廣告
 *  - 上方訂單完成的綠色 GET → 領取
 *  - 「OOOPS! Video did not finish loading」→ 點 TRY AGAIN（連續 6 次失敗就放棄這張）
 * 模板都從 1159 寬的截圖切出。
 */
object BerryFactory : GameModule() {
    override val id = "berry"
    override val name = "Berry Factory Tycoon"
    override val pkg = "com.mysterytag.berryfactory"
    override val desc = "倉庫畫面：綠色 ACCEPT 直接接、VIP 看廣告接、完成訂單點 GET、廣告載入失敗自動 TRY AGAIN、寶箱 CLAIM、物流辦公室 ACCEPT、叫醒堆高機；新訂單優先選金幣／鈔票以外的獎勵、看廣告 REWARD X2；等新訂單時到物流辦公室看廣告 SKIP 5 MIN、材料齊了點 BUILD；AUTO ORDER 自動維持 ON"

    private const val REF = 1159f
    private val WAREHOUSE = Tpl("berry/tpl/warehouse", REF, floatArrayOf(0.40f, 0.07f, 0.85f, 0.15f))
    private val ACCEPT_GREEN = Tpl("berry/tpl/accept_green", REF, floatArrayOf(0.35f, 0.88f, 0.80f, 0.99f))
    private val ACCEPT_AD = Tpl("berry/tpl/accept_ad", REF, floatArrayOf(0.35f, 0.88f, 0.80f, 0.99f))
    // v1.037：倉庫上方多了活動橫幅（Stage 2\\10 BerryVerse Logistics）時，下面整排會往下移約 140px，搜尋範圍往下放寬
    private val GET_GREEN = Tpl("berry/tpl/get_green", REF, floatArrayOf(0.70f, 0.27f, 0.95f, 0.45f))
    private val LOGI_ACCEPT = Tpl("berry/tpl/logistics_accept", REF, floatArrayOf(0.65f, 0.33f, 0.97f, 0.58f))
    private val ASLEEP = Tpl("berry/tpl/forklift_asleep", REF, floatArrayOf(0.25f, 0.33f, 0.80f, 0.58f))
    private const val TH_ASLEEP = 0.72f
    /** 打瞌睡的頭像（右側）：浮球面板常蓋住左邊那行字，所以頭像也認 */
    private val ASLEEP_FACE = Tpl("berry/tpl/forklift_face", 720f, floatArrayOf(0.70f, 0.30f, 0.97f, 0.58f))
    /** 右下角 3 個訂單頭像，獎勵小圖示在頭像右下（1159 寬座標）；金幣＋鈔票圖示 = 金錢獎勵 */
    private val SLOT_AVATAR_Y = intArrayOf(2090, 2255, 2420)
    private const val SLOT_AVATAR_X = 998
    private const val SLOT_BADGE_DY = 43
    private const val TH_MONEY = 0.70f
    private const val PICK_GUARD_MS = 20_000L
    private var lastPickAt = 0L
    private var nPick = 0
    private fun moneyTpl(i: Int): Tpl {
        val cy = (SLOT_AVATAR_Y[i] + SLOT_BADGE_DY) / 2576f
        return Tpl("berry/tpl/money_badge", REF, floatArrayOf(960f / REF, cy - 80f / 2576f, 1120f / REF, cy + 80f / 2576f))
    }

    /** 有訂單可接時：3 個訂單裡若有「金幣／鈔票以外」的獎勵，先點選它（由上往下第一個）；回傳 true 表示這輪已點選 */
    private suspend fun pickNonMoney(env: Env, scr: Matcher.Screen): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - lastPickAt < PICK_GUARD_MS) return false
        val scores = (0..2).map { scr.find("money_badge", moneyTpl(it)).score }
        val pick = scores.indexOfFirst { it < TH_MONEY }
        if (pick < 0) {
            lastPickAt = now
            env.log.line("  3 個訂單都是金幣／鈔票獎勵（${scores.joinToString("/") { f(it) }}），接目前這張")
            return false
        }
        lastPickAt = now
        nPick++
        val k = scr.fullW / REF
        val x = (SLOT_AVATAR_X * k).toInt()
        val y = (SLOT_AVATAR_Y[pick] * k).toInt()
        env.log.line("▶ 選非金錢獎勵：第 ${pick + 1} 個訂單（金錢吻合度 ${scores.joinToString("/") { f(it) }}）於 ($x,$y)")
        env.log.shot(scr.bmp, "pick_reward")
        env.tap(x, y)
        env.status("已選第 ${pick + 1} 個訂單（非金幣獎勵）")
        delay(1500)
        return true
    }

    // REWARD X2（訂單面板裡的藍色 ▶ REWARD X2，看廣告獎勵加倍）
    private val REWARD_X2 = Tpl("berry/tpl/reward_x2", REF, floatArrayOf(0.35f, 0.80f, 0.80f, 0.93f))
    private var x2Used = false
    private var nX2 = 0

    // 等待新訂單時：倉庫 ✕ → 主畫面錘子 → 物流辦公室看廣告 SKIP 5 MIN → ✕ → 主畫面倉庫按鈕 → 倉庫
    private val MAIN_HAMMER = Tpl("berry/tpl/main_hammer", REF, floatArrayOf(0.10f, 0.88f, 0.40f, 1.0f))
    private val MAIN_WAREHOUSE = Tpl("berry/tpl/main_warehouse", REF, floatArrayOf(0.60f, 0.88f, 0.90f, 1.0f))
    private val OFFICE_TITLE = Tpl("berry/tpl/office_title", REF, floatArrayOf(0.15f, 0.09f, 0.85f, 0.18f))
    private val OFFICE_BUILD = Tpl("berry/tpl/office_build", REF, floatArrayOf(0.15f, 0.60f, 0.85f, 0.73f))
    private val AUTO_ORDER_OFF = Tpl("berry/tpl/auto_order_off", REF, floatArrayOf(0.65f, 0.47f, 0.92f, 0.62f))
    private var lastBuildAt = 0L
    private var lastAutoOnAt = 0L
    private var nBuild = 0
    private var nAutoOn = 0
    private fun isRed(scr: Matcher.Screen, h: com.asyong.gameauto.core.Hit): Boolean {
        val c = scr.meanRgb(h.cx, h.cy, h.w / 2, h.h / 2)
        return c[0] > c[1] + 50 && c[0] > c[2] + 50
    }
    private val SKIP5 = Tpl("berry/tpl/skip5", REF, floatArrayOf(0.15f, 0.60f, 0.55f, 0.73f))
    private const val WH_CLOSE_X = 1066; private const val WH_CLOSE_Y = 308
    private const val OFFICE_CLOSE_X = 1042; private const val OFFICE_CLOSE_Y = 347
    private const val SKIP_TRIP_INTERVAL_MS = 150_000L
    private const val NAV_TIMEOUT_MS = 60_000L
    private enum class Nav { NONE, TO_HAMMER, IN_OFFICE, TO_WAREHOUSE }
    private var nav = Nav.NONE
    private var navAt = 0L
    private var navTries = 0
    /** 上一次 tick 的時間：看廣告時不會呼叫 tick，中間停掉的時間不算進物流辦公室流程的 60 秒（v1.055） */
    private var lastTickAt = 0L
    private var lastSkipTrip = 0L
    private var nSkip = 0

    private fun setNav(n: Nav) { nav = n; navAt = SystemClock.uptimeMillis(); navTries = 0 }
    private suspend fun tapRef(env: Env, scr: Matcher.Screen, x: Int, y: Int) {
        val k = scr.fullW / REF
        env.tap((x * k).toInt(), (y * k).toInt())
    }

    /** 物流辦公室畫面 */
    private suspend fun handleOffice(env: Env, scr: Matcher.Screen) {
        if (nav == Nav.NONE) { env.status("物流辦公室（不在自動流程中，不動作）"); return }
        // 建築材料齊了：綠色 BUILD
        val bd = scr.find("office_build", OFFICE_BUILD)
        val now = SystemClock.uptimeMillis()
        if (bd.score >= TH_BUTTON && scr.isGreen(bd) && now - lastBuildAt > 10_000) {
            lastBuildAt = now
            nBuild++
            env.log.line("✔ 物流辦公室：材料齊了，點 BUILD（${f(bd.score)}）於 (${bd.cx},${bd.cy})　累計 $nBuild")
            env.log.shot(scr.bmp, "office_build")
            env.tap(bd.cx, bd.cy)
            env.status("已點 BUILD（$nBuild）")
            delay(2000)
            return
        }
        val sk = scr.find("skip5", SKIP5)
        if (sk.score >= TH_BUTTON && scr.isGreen(sk) && nav != Nav.TO_WAREHOUSE) {
            nSkip++
            env.log.line("▶ 物流辦公室：點「▶ SKIP 5 MIN」看廣告加速（${f(sk.score)}）於 (${sk.cx},${sk.cy})　累計 $nSkip")
            env.log.shot(scr.bmp, "office_skip")
            env.tap(sk.cx, sk.cy)
            setNav(Nav.TO_WAREHOUSE)          // 廣告看完回到這裡就關掉回倉庫
            arm("SKIP 5 MIN", SKIP5, blue = false)
            env.startAd("物流辦公室 SKIP 5 MIN")
            return
        }
        env.log.line("  物流辦公室：${if (nav == Nav.TO_WAREHOUSE) "加速完成" else "SKIP 5 MIN 目前不能按（冷卻中或沒有進行中的訂單）"}，點 ✕ 回主畫面")
        tapRef(env, scr, OFFICE_CLOSE_X, OFFICE_CLOSE_Y)
        setNav(Nav.TO_WAREHOUSE)
        env.status("返回主畫面…")
        delay(1500)
    }

    /** 主畫面（底下有錘子、倉庫按鈕） */
    private suspend fun handleMain(env: Env, scr: Matcher.Screen, ham: com.asyong.gameauto.core.Hit) {
        if (nav == Nav.TO_HAMMER || (nav == Nav.IN_OFFICE && navTries < 3)) {
            if (nav == Nav.IN_OFFICE) navTries++ else { nav = Nav.IN_OFFICE; navAt = SystemClock.uptimeMillis(); navTries = 1 }
            env.log.line("  主畫面：點錘子進物流辦公室（${f(ham.score)}）於 (${ham.cx},${ham.cy})")
            env.tap(ham.cx, ham.cy)
            env.status("進入物流辦公室…")
            delay(2000)
            return
        }
        // 其他情況（流程結束、或手動回到主畫面）→ 回倉庫
        val wb = scr.find("main_warehouse", MAIN_WAREHOUSE)
        env.log.line("  主畫面：點倉庫按鈕回倉庫（${f(wb.score)}）")
        if (wb.score >= TH_BUTTON) env.tap(wb.cx, wb.cy) else tapRef(env, scr, 868, 2455)
        setNav(Nav.TO_WAREHOUSE)
        env.status("回到倉庫…")
        delay(2000)
    }

    // 遊戲重開後的畫面：WELCOME BACK 對話框（點 ✕）、Loading（等）
    private val WELCOME_X = Tpl("berry/tpl/welcome_x", 1220f, floatArrayOf(0.75f, 0.20f, 1.0f, 0.35f))
    private val LOADING = Tpl("berry/tpl/loading", 1220f, floatArrayOf(0.30f, 0.80f, 0.70f, 0.90f))

    private val CLAIM = Tpl("berry/tpl/claim", REF, floatArrayOf(0.20f, 0.72f, 0.80f, 0.92f))
    private val TRY_AGAIN = Tpl("berry/tpl/try_again", REF, floatArrayOf(0.20f, 0.50f, 0.80f, 0.68f))

    private const val TH_HOME = 0.75f
    private const val TH_BUTTON = 0.85f
    private const val TH_TRY = 0.80f
    private const val AD_START_GRACE_MS = 10_000L
    private const val TRY_AGAIN_MAX = 6

    // 廣告確認：點了會跳廣告的按鈕後，若回到遊戲畫面卻從沒看到廣告，按鈕還在就重點（最多 3 次）
    private class AdTrigger(val name: String, val tpl: Tpl, val blue: Boolean)
    private var adTrigger: AdTrigger? = null
    private var adRetry = 0
    private const val AD_RETRY_MAX = 3
    /** 點了廣告按鈕後，等多久沒出現廣告才重點（太快重點會排進第二則廣告） */
    private const val AD_RETRY_GRACE_MS = 20_000L
    /** 遊戲在前景但畫面認不出來（不是倉庫／辦公室／主畫面…）連續幾輪，就當成廣告交給廣告處理 */
    private const val UNKNOWN_AS_AD_TICKS = 2
    private var unknownTicks = 0
    private fun arm(name: String, tpl: Tpl, blue: Boolean) { adTrigger = AdTrigger(name, tpl, blue).also { lastArmed = it }; adRetry = 0; afterTry = false }
    /** 最後一次點過的廣告按鈕（廣告處理外出現 OOOPS 時，用來知道 TRY AGAIN 後要重點哪顆） */
    private var lastArmed: AdTrigger? = null
    /** 剛點過 TRY AGAIN：只等 5 秒就重點廣告按鈕（TRY AGAIN 本身不會播廣告） */
    private var afterTry = false
    private const val AFTER_TRY_GRACE_MS = 5_000L

    private var nAccept = 0
    private var nVip = 0
    private var nGet = 0
    private var nTry = 0
    private var nClaim = 0
    private var nLogi = 0
    private var nWake = 0
    private var tryInRow = 0
    private var lastNotHomeLog = 0L

    override fun reset() {
        nAccept = 0; nVip = 0; nGet = 0; nTry = 0; nClaim = 0; nLogi = 0; nWake = 0; nPick = 0; lastPickAt = 0; x2Used = false; nX2 = 0; nav = Nav.NONE; lastSkipTrip = 0; nSkip = 0; nBuild = 0; nAutoOn = 0; lastBuildAt = 0; lastAutoOnAt = 0; tryInRow = 0; lastNotHomeLog = 0; lastArmed = null; afterTry = false; lastTickAt = 0
        closeGuard.reset()
    }

    override fun summary() = "一般訂單 $nAccept、VIP $nVip、領取 GET $nGet、TRY AGAIN $nTry、寶箱 CLAIM $nClaim、物流辦公室 ACCEPT $nLogi、叫醒堆高機 $nWake、選非金錢獎勵 $nPick、REWARD X2 $nX2、辦公室加速 $nSkip、BUILD $nBuild、AUTO ORDER 改 ON $nAutoOn"

    private fun f(x: Float) = "%.2f".format(x)

    /** 廣告結束會回到的畫面：倉庫、物流辦公室、主畫面 */
    override fun isHome(scr: Matcher.Screen) =
        scr.find("warehouse", WAREHOUSE).score >= TH_HOME ||
        scr.find("office_title", OFFICE_TITLE).score >= TH_BUTTON ||
        scr.find("main_hammer", MAIN_HAMMER).score >= TH_BUTTON ||
        scr.find("welcome_x", WELCOME_X).score >= TH_BUTTON ||
        scr.find("loading", LOADING).score >= 0.80f ||
        scr.find("claim", CLAIM).let { it.score >= TH_BUTTON && scr.isGreen(it) } ||
        packHome(scr)

    // 範本包 games.berry.rules：新彈窗 ✕（close）、其他要點的按鈕（tap），每日排程任務可以直接加，不用改程式
    private val packTapAt = HashMap<String, Long>()
    private val closeGuard = com.asyong.gameauto.core.CloseGuard()
    private fun packRuleHit(scr: Matcher.Screen, r: com.asyong.gameauto.core.Pack.Rule): com.asyong.gameauto.core.Hit? {
        val h = scr.find(r.name, r.tpl)
        if (h.score < r.th) return null
        when (r.color) {
            "green" -> if (!scr.isGreen(h)) return null
            "blue" -> if (!scr.isBlue(h)) return null
            "red" -> if (!scr.isRed(h)) return null
        }
        return h
    }
    private suspend fun packRules(env: Env, scr: Matcher.Screen): Boolean {
        val now = SystemClock.uptimeMillis()
        for (r in com.asyong.gameauto.core.Pack.rules(id)) {
            if (r.kind != "close" && r.kind != "tap") continue
            if (now - (packTapAt[r.name] ?: 0L) < r.cooldownMs) continue
            if (r.kind == "close" && closeGuard.blocked(r, now)) continue
            val h = packRuleHit(scr, r) ?: continue
            if (r.kind == "close") {
                if (closeGuard.dimSkip(env, scr, h, r)) continue
                if (closeGuard.beforeTap(env, scr, r, now)) { packTapAt[r.name] = now; delay(1500); return true }
            } else closeGuard.other()
            packTapAt[r.name] = now
            env.log.line("✔ 範本包規則「${r.name}」（${f(h.score)}）於 (${h.cx},${h.cy})")
            env.log.shot(scr.bmp, "pack_${r.name}")
            env.tap(h.cx, h.cy)
            env.status("範本包：${r.name}")
            delay(1500)
            return true
        }
        return false
    }
    private fun packHome(scr: Matcher.Screen) = com.asyong.gameauto.core.Pack.rules(id).any { packRuleHit(scr, it) != null }

    override suspend fun tick(env: Env, scr: Matcher.Screen) {
        val tNow = SystemClock.uptimeMillis()
        if (lastTickAt > 0 && tNow - lastTickAt > 8_000 && nav != Nav.NONE) navAt += tNow - lastTickAt
        lastTickAt = tNow
        if (packRules(env, scr)) return
        val wh = scr.find("warehouse", WAREHOUSE)
        if (wh.score < TH_HOME) {
            // 寶箱開完的 REWARD OVERVIEW → 綠色 CLAIM
            val cl = scr.find("claim", CLAIM)
            if (cl.score >= TH_BUTTON && scr.isGreen(cl)) {
                nClaim++
                env.log.line("✔ 寶箱獎勵，點 CLAIM（${f(cl.score)}）於 (${cl.cx},${cl.cy})　累計 $nClaim")
                env.tap(cl.cx, cl.cy)
                env.status("已領取寶箱（$nClaim）")
                delay(1500)
                return
            }
            val wx = scr.find("welcome_x", WELCOME_X)
            if (wx.score >= TH_BUTTON) {
                env.log.line("✔ 遊戲重開：WELCOME BACK，點 ✕ 關閉（${f(wx.score)}）於 (${wx.cx},${wx.cy})")
                env.tap(wx.cx, wx.cy)
                env.status("關閉 WELCOME BACK")
                delay(1500)
                return
            }
            if (scr.find("loading", LOADING).score >= 0.80f) {
                env.status("遊戲載入中…")
                return
            }
            val now = SystemClock.uptimeMillis()
            val off0 = scr.find("office_title", OFFICE_TITLE).score >= TH_BUTTON
            val ham0 = scr.find("main_hammer", MAIN_HAMMER).score >= TH_BUTTON
            if (!off0 && !ham0) {
                // 不是任何認得的遊戲畫面 → 多半是廣告還沒結束（例如連續兩則廣告），交給廣告處理
                unknownTicks++
                if (unknownTicks >= UNKNOWN_AS_AD_TICKS && env.isGameViewOnly()) {
                    // 只有 Game view：是遊戲自己的畫面（不是廣告），不要當廣告處理
                    if (unknownTicks == UNKNOWN_AS_AD_TICKS) {
                        env.log.line("  遊戲畫面認不出來，但只有 Game view（是遊戲本身），不當廣告處理")
                        env.log.shot(scr.bmp, "unknown_game_view")
                    }
                    env.status("遊戲畫面（未知），等待…")
                    if (unknownTicks > 30) { unknownTicks = 0; env.back() }   // 卡 1 分鐘按一次返回
                    return
                }
                if (unknownTicks >= UNKNOWN_AS_AD_TICKS) {
                    unknownTicks = 0
                    adTrigger = null
                    env.log.line("  遊戲畫面認不出來（WAREHOUSE=${f(wh.score)}），當作廣告處理")
                    env.log.shot(scr.bmp, "unknown_as_ad")
                    env.startAd("不明畫面（可能是廣告）")
                    return
                }
                env.status("確認畫面中…")
                return
            }
            unknownTicks = 0
            if (nav != Nav.NONE && now - navAt > NAV_TIMEOUT_MS) {
                env.log.line("⚠ 物流辦公室流程 ${NAV_TIMEOUT_MS / 1000} 秒沒完成，放棄這趟")
                env.log.shot(scr.bmp, "nav_timeout")
                setNav(Nav.TO_WAREHOUSE)
            }
            val off = scr.find("office_title", OFFICE_TITLE)
            if (off.score >= TH_BUTTON) { handleOffice(env, scr); return }
            val ham = scr.find("main_hammer", MAIN_HAMMER)
            if (ham.score >= TH_BUTTON) { handleMain(env, scr, ham); return }
            if (now - lastNotHomeLog > 120_000) {
                lastNotHomeLog = now
                env.log.line("  遊戲在前景但不是倉庫畫面（WAREHOUSE=${f(wh.score)}），等待中")
                env.log.shot(scr.bmp, "not_warehouse")
            }
            env.status("請打開倉庫（WAREHOUSE）畫面")
            return
        }

        unknownTicks = 0
        if (nav != Nav.NONE) {
            if (nav == Nav.TO_WAREHOUSE) env.log.line("  已回到倉庫")
            nav = Nav.NONE
        }

        // 影片沒載入（不在廣告模式時也可能出現，例如上次放棄後）
        val ta = scr.find("try_again", TRY_AGAIN)
        if (ta.score >= TH_TRY) {
            nTry++
            tryInRow = 0
            val last = lastArmed
            env.log.line("  影片沒載入（OOOPS），點 TRY AGAIN（${f(ta.score)}）${if (last != null) "，5 秒後重點「${last.name}」" else ""}")
            env.tap(ta.cx, ta.cy)
            adTrigger = last
            adRetry = 0
            afterTry = last != null
            env.startAd("TRY AGAIN 後等待廣告")
            return
        }

        // AUTO ORDER 是 OFF（紅色）→ 點一下改成 ON
        val ao = scr.find("auto_order_off", AUTO_ORDER_OFF)
        if (ao.score >= TH_BUTTON && isRed(scr, ao) && SystemClock.uptimeMillis() - lastAutoOnAt > 10_000) {
            lastAutoOnAt = SystemClock.uptimeMillis()
            nAutoOn++
            env.log.line("✔ AUTO ORDER 是 OFF，點一下改成 ON（${f(ao.score)}）於 (${ao.cx},${ao.cy})　累計 $nAutoOn")
            env.log.shot(scr.bmp, "auto_order_off")
            env.tap(ao.cx, ao.cy)
            env.status("AUTO ORDER 改成 ON")
            delay(1500)
            return
        }

        // 圖4：完成的訂單 → GET（只看上方 CURRENT ORDERS 區域）
        val get = scr.find("get_green", GET_GREEN)
        if (get.score >= TH_BUTTON && scr.isGreen(get)) {
            nGet++
            env.log.line("✔ 訂單完成，點 GET（${f(get.score)}）於 (${get.cx},${get.cy})　累計 $nGet")
            env.tap(get.cx, get.cy)
            env.status("已領取 GET（$nGet）")
            delay(1500)
            return
        }

        // 物流辦公室訂單（中間區塊右側綠色 ACCEPT）
        val logi = scr.find("logistics_accept", LOGI_ACCEPT)
        if (logi.score >= TH_BUTTON && scr.isGreen(logi)) {
            nLogi++
            env.log.line("✔ 物流辦公室訂單，點 ACCEPT（${f(logi.score)}）於 (${logi.cx},${logi.cy})　累計 $nLogi")
            env.tap(logi.cx, logi.cy)
            env.status("已接物流辦公室訂單（$nLogi）")
            delay(1500)
            return
        }

        // 堆高機睡著（THE FORKLIFT FELL ASLEEP! WAKE IT UP）→ 點右邊打瞌睡的頭像
        val face = scr.find("forklift_face", ASLEEP_FACE)
        val zz = scr.find("forklift_asleep", ASLEEP)
        if (face.score >= TH_BUTTON || zz.score >= TH_ASLEEP) {
            nWake++
            // 優先用頭像位置（不會被浮球擋住）；只認到文字時才用文字推算頭像位置
            val x = if (face.score >= TH_BUTTON) face.cx else zz.cx + (scr.fullW * 0.333f).toInt()
            val y = if (face.score >= TH_BUTTON) face.cy else zz.cy + (scr.fullW * 0.013f).toInt()
            env.log.line("✔ 堆高機睡著了，點頭像叫醒（頭像 ${f(face.score)}／文字 ${f(zz.score)}）於 ($x,$y)　累計 $nWake")
            env.log.shot(scr.bmp, "forklift_asleep")
            env.tap(x, y)
            env.status("已叫醒堆高機（$nWake）")
            delay(1500)
            return
        }

        // 下方有新訂單可接 → 先依獎勵挑訂單（金幣／鈔票以外優先）
        val vip0 = scr.find("accept_ad", ACCEPT_AD)
        val acc0 = scr.find("accept_green", ACCEPT_GREEN)
        if ((vip0.score >= TH_BUTTON && scr.isBlue(vip0)) || (acc0.score >= TH_BUTTON && scr.isGreen(acc0))) {
            if (pickNonMoney(env, scr)) return
        }

        // 一般訂單的「▶ REWARD X2」：每張訂單看一次廣告把獎勵加倍
        if (acc0.score >= TH_BUTTON && scr.isGreen(acc0) && !x2Used) {
            val x2 = scr.find("reward_x2", REWARD_X2)
            if (x2.score >= TH_BUTTON && scr.isBlue(x2)) {
                x2Used = true
                nX2++
                env.log.line("▶ 點「REWARD X2」看廣告（${f(x2.score)}）於 (${x2.cx},${x2.cy})　累計 $nX2")
                env.log.shot(scr.bmp, "reward_x2")
                env.tap(x2.cx, x2.cy)
                arm("REWARD X2", REWARD_X2, blue = true)
                env.startAd("REWARD X2")
                return
            }
        }

        // 圖2：VIP（藍色 ▶ ACCEPT，要看廣告）— 先判斷，因為形狀跟綠色 ACCEPT 很像
        val vip = scr.find("accept_ad", ACCEPT_AD)
        if (vip.score >= TH_BUTTON && scr.isBlue(vip)) {
            nVip++
            tryInRow = 0
            x2Used = false
            env.log.line("▶ VIP 訂單，點「▶ ACCEPT」看廣告（${f(vip.score)}）於 (${vip.cx},${vip.cy})　累計 $nVip")
            env.log.shot(scr.bmp, "vip_order")
            env.tap(vip.cx, vip.cy)
            arm("VIP ▶ ACCEPT", ACCEPT_AD, blue = true)
            env.startAd("VIP 訂單")
            return
        }

        // 圖3：一般訂單（綠色 ACCEPT）
        val acc = scr.find("accept_green", ACCEPT_GREEN)
        if (acc.score >= TH_BUTTON && scr.isGreen(acc)) {
            nAccept++
            x2Used = false
            env.log.line("✔ 一般訂單，點 ACCEPT（${f(acc.score)}）於 (${acc.cx},${acc.cy})　累計 $nAccept")
            env.tap(acc.cx, acc.cy)
            env.status("已接一般訂單（$nAccept）")
            delay(1500)
            return
        }

        // 沒事可做（等新訂單）→ 每 2.5 分鐘去物流辦公室看廣告加速一次
        val now = SystemClock.uptimeMillis()
        if (now - lastSkipTrip > SKIP_TRIP_INTERVAL_MS) {
            lastSkipTrip = now
            env.log.line("▶ 等待新訂單中，去物流辦公室看廣告加速：點倉庫 ✕ 回主畫面")
            tapRef(env, scr, WH_CLOSE_X, WH_CLOSE_Y)
            setNav(Nav.TO_HAMMER)
            env.status("前往物流辦公室…")
            delay(2000)
            return
        }
        env.status("倉庫：等待新訂單…（接 $nAccept／VIP $nVip／GET $nGet）")
    }

    override suspend fun onHomeDuringAd(env: Env, scr: Matcher.Screen, sinceAdStartMs: Long, adSeen: Boolean): AdHome {
        val ta = scr.find("try_again", TRY_AGAIN)
        if (ta.score >= TH_TRY) {
            tryInRow++
            nTry++
            if (tryInRow > TRY_AGAIN_MAX) {
                env.log.shot(scr.bmp, "tryagain_giveup")
                env.log.line("  TRY AGAIN 已連續 $TRY_AGAIN_MAX 次仍載不出廣告")
                tryInRow = 0
                return AdHome.GIVE_UP
            }
            env.log.line("  影片沒載入（OOOPS），點 TRY AGAIN 第 $tryInRow 次${adTrigger?.let { "，5 秒後重點「${it.name}」" } ?: ""}")
            env.tap(ta.cx, ta.cy)
            afterTry = adTrigger != null
            return AdHome.CONTINUE
        }
        val grace = when {
            afterTry && adTrigger != null -> AFTER_TRY_GRACE_MS
            !adSeen && adTrigger != null -> AD_RETRY_GRACE_MS
            else -> AD_START_GRACE_MS
        }
        if (sinceAdStartMs < grace) {
            env.status("等待廣告開始…")
            return AdHome.WAIT
        }
        val t = adTrigger
        if (!adSeen && t != null) {
            val h = scr.find(t.name, t.tpl)
            val colorOk = if (t.blue) scr.isBlue(h) else scr.isGreen(h)
            if (h.score >= TH_BUTTON && colorOk) {
                if (adRetry < AD_RETRY_MAX) {
                    adRetry++
                    env.log.line(if (afterTry) "▶ TRY AGAIN 後 ${sinceAdStartMs / 1000} 秒，重點「${t.name}」（第 $adRetry 次）"
                                 else "⚠ 點了「${t.name}」${sinceAdStartMs / 1000} 秒廣告都沒出來，按鈕還在，再點一次（第 $adRetry 次）")
                    afterTry = false
                    env.log.shot(scr.bmp, "ad_not_shown")
                    env.tap(h.cx, h.cy)
                    env.status("廣告沒出來，重點「${t.name}」（$adRetry/$AD_RETRY_MAX）")
                    return AdHome.CONTINUE
                }
                env.log.line("✖ 「${t.name}」連續 $AD_RETRY_MAX 次廣告都沒出來，先跳過")
                adTrigger = null
                tryInRow = 0
                return AdHome.GIVE_UP
            }
            env.log.line("  沒看到廣告畫面，但「${t.name}」按鈕已消失，視為完成")
        }
        adTrigger = null
        afterTry = false
        tryInRow = 0
        return AdHome.DONE
    }
}
