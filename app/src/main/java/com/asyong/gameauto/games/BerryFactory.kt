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
    override val desc = "倉庫畫面：綠色 ACCEPT 直接接、VIP 看廣告接、完成訂單點 GET、廣告載入失敗自動 TRY AGAIN、寶箱 CLAIM、物流辦公室 ACCEPT、叫醒堆高機"

    private const val REF = 1159f
    private val WAREHOUSE = Tpl("berry/tpl/warehouse", REF, floatArrayOf(0.40f, 0.07f, 0.85f, 0.15f))
    private val ACCEPT_GREEN = Tpl("berry/tpl/accept_green", REF, floatArrayOf(0.35f, 0.88f, 0.80f, 0.99f))
    private val ACCEPT_AD = Tpl("berry/tpl/accept_ad", REF, floatArrayOf(0.35f, 0.88f, 0.80f, 0.99f))
    private val GET_GREEN = Tpl("berry/tpl/get_green", REF, floatArrayOf(0.70f, 0.27f, 0.95f, 0.37f))
    private val LOGI_ACCEPT = Tpl("berry/tpl/logistics_accept", REF, floatArrayOf(0.65f, 0.33f, 0.97f, 0.50f))
    private val ASLEEP = Tpl("berry/tpl/forklift_asleep", REF, floatArrayOf(0.25f, 0.33f, 0.80f, 0.50f))
    private const val TH_ASLEEP = 0.72f
    private val CLAIM = Tpl("berry/tpl/claim", REF, floatArrayOf(0.20f, 0.72f, 0.80f, 0.92f))
    private val TRY_AGAIN = Tpl("berry/tpl/try_again", REF, floatArrayOf(0.20f, 0.50f, 0.80f, 0.68f))

    private const val TH_HOME = 0.75f
    private const val TH_BUTTON = 0.85f
    private const val TH_TRY = 0.80f
    private const val AD_START_GRACE_MS = 10_000L
    private const val TRY_AGAIN_MAX = 6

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
        nAccept = 0; nVip = 0; nGet = 0; nTry = 0; nClaim = 0; nLogi = 0; nWake = 0; tryInRow = 0; lastNotHomeLog = 0
    }

    override fun summary() = "一般訂單 $nAccept、VIP $nVip、領取 GET $nGet、TRY AGAIN $nTry、寶箱 CLAIM $nClaim、物流辦公室 ACCEPT $nLogi、叫醒堆高機 $nWake"

    private fun f(x: Float) = "%.2f".format(x)

    override fun isHome(scr: Matcher.Screen) = scr.find("warehouse", WAREHOUSE).score >= TH_HOME

    override suspend fun tick(env: Env, scr: Matcher.Screen) {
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
            val now = SystemClock.uptimeMillis()
            if (now - lastNotHomeLog > 120_000) {
                lastNotHomeLog = now
                env.log.line("  遊戲在前景但不是倉庫畫面（WAREHOUSE=${f(wh.score)}），等待中")
                env.log.shot(scr.bmp, "not_warehouse")
            }
            env.status("請打開倉庫（WAREHOUSE）畫面")
            return
        }

        // 影片沒載入（不在廣告模式時也可能出現，例如上次放棄後）
        val ta = scr.find("try_again", TRY_AGAIN)
        if (ta.score >= TH_TRY) {
            nTry++
            tryInRow = 0
            env.log.line("  影片沒載入（OOOPS），點 TRY AGAIN（${f(ta.score)}）")
            env.tap(ta.cx, ta.cy)
            env.startAd("TRY AGAIN 後等待廣告")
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
        val zz = scr.find("forklift_asleep", ASLEEP)
        if (zz.score >= TH_ASLEEP) {
            nWake++
            val x = zz.cx + (scr.fullW * 0.333f).toInt()
            val y = zz.cy + (scr.fullW * 0.013f).toInt()
            env.log.line("✔ 堆高機睡著了，點頭像叫醒（${f(zz.score)}）於 ($x,$y)　累計 $nWake")
            env.log.shot(scr.bmp, "forklift_asleep")
            env.tap(x, y)
            env.status("已叫醒堆高機（$nWake）")
            delay(1500)
            return
        }

        // 圖2：VIP（藍色 ▶ ACCEPT，要看廣告）— 先判斷，因為形狀跟綠色 ACCEPT 很像
        val vip = scr.find("accept_ad", ACCEPT_AD)
        if (vip.score >= TH_BUTTON && scr.isBlue(vip)) {
            nVip++
            tryInRow = 0
            env.log.line("▶ VIP 訂單，點「▶ ACCEPT」看廣告（${f(vip.score)}）於 (${vip.cx},${vip.cy})　累計 $nVip")
            env.log.shot(scr.bmp, "vip_order")
            env.tap(vip.cx, vip.cy)
            env.startAd("VIP 訂單")
            return
        }

        // 圖3：一般訂單（綠色 ACCEPT）
        val acc = scr.find("accept_green", ACCEPT_GREEN)
        if (acc.score >= TH_BUTTON && scr.isGreen(acc)) {
            nAccept++
            env.log.line("✔ 一般訂單，點 ACCEPT（${f(acc.score)}）於 (${acc.cx},${acc.cy})　累計 $nAccept")
            env.tap(acc.cx, acc.cy)
            env.status("已接一般訂單（$nAccept）")
            delay(1500)
            return
        }

        env.status("倉庫：等待新訂單…（接 $nAccept／VIP $nVip／GET $nGet）")
    }

    override suspend fun onHomeDuringAd(env: Env, scr: Matcher.Screen, sinceAdStartMs: Long): AdHome {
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
            env.log.line("  影片沒載入（OOOPS），點 TRY AGAIN 第 $tryInRow 次")
            env.tap(ta.cx, ta.cy)
            return AdHome.CONTINUE
        }
        if (sinceAdStartMs < AD_START_GRACE_MS) {
            env.status("等待廣告開始…")
            return AdHome.WAIT
        }
        tryInRow = 0
        return AdHome.DONE
    }
}
