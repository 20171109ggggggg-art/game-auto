package com.asyong.gameauto.core

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import kotlin.math.abs

/**
 * 通用「範本包驅動」遊戲模組——新增遊戲不一定要寫程式：
 *  - 在範本包 manifest.json 的 games.<id> 加上 name / pkg / rules，App 下次更新範本包就會自動多出這款遊戲
 *  - 規則還沒做好之前是「學習模式」：畫面有變化就截圖上傳到電腦，給每日排程任務分析、做範本
 *  - 每一輪照規則：先關充值／活動彈窗（close）→ 看廣告拿獎勵（ad）→ 流程按鈕（tap）
 *  - 關卡中（level 規則比對成功）呼叫 onLevel()，需要自動玩法的遊戲（例如 ScrewOut）覆寫它
 *  - 廣告一律交給共用的 AdHandler（所有遊戲共用同一套廣告關閉鈕範本，任何遊戲學到的新廣告其他遊戲也受惠）
 */
open class PackGame(
    override val id: String,
    override val name: String,
    override val pkg: String,
    override val desc: String,
) : GameModule() {

    // ───── 統計 ─────
    protected val counts = LinkedHashMap<String, Int>()
    protected fun inc(k: String) { counts[k] = (counts[k] ?: 0) + 1 }

    // ───── 狀態 ─────
    protected val lastRuleTap = HashMap<String, Long>()
    protected val perLevel = HashMap<String, Int>()
    private var lastLearnShot = 0L
    private var learnShots = 0
    private var lastSig: IntArray? = null
    private var lastUnknownShot = 0L
    protected var inLevel = false
    protected var levelSince = 0L
    /** 關閉彈窗防呆：按鈕被變暗先不點、連點沒效就停用並按返回（見 CloseGuard） */
    protected val closeGuard = CloseGuard()

    companion object {
        private const val LEARN_EVERY_MS = 5_000L
        private const val LEARN_MAX = 800
        private const val UNKNOWN_EVERY_MS = 10_000L
    }

    override fun reset() {
        counts.clear(); lastRuleTap.clear(); perLevel.clear()
        lastLearnShot = 0; learnShots = 0; lastSig = null; lastUnknownShot = 0
        inLevel = false; levelSince = 0
        closeGuard.reset()
    }

    override fun summary(): String = counts.entries.joinToString("、") { "${it.key} ${it.value}" }.ifEmpty { "（沒有動作）" }

    protected fun ruleHit(scr: Matcher.Screen, r: Pack.Rule): Hit? {
        val h = scr.find(r.name, r.tpl)
        if (h.score < r.th) return null
        when (r.color) {
            "green" -> if (!scr.isGreen(h)) return null
            "blue" -> if (!scr.isBlue(h)) return null
            "red" -> if (!scr.isRed(h)) return null
        }
        return h
    }

    /** 廣告結束後會回到的畫面：範本包任何一條規則比對成功都算（沒有規則時交給共用廣告處理的「只剩 Game view」判斷） */
    override fun isHome(scr: Matcher.Screen): Boolean =
        Pack.rules(id).any { ruleHit(scr, it) != null }

    override suspend fun onHomeDuringAd(env: Env, scr: Matcher.Screen, sinceAdStartMs: Long, adSeen: Boolean): AdHome {
        // 點了看廣告但廣告還沒出來：最多等 20 秒
        if (!adSeen && sinceAdStartMs < 20_000) return AdHome.WAIT
        return AdHome.DONE
    }

    override suspend fun tick(env: Env, scr: Matcher.Screen) {
        val now = SystemClock.uptimeMillis()
        // 遊戲裡跳出廣告 SDK 畫面（不論是自動或手動點的看廣告）→ 交給共用廣告處理
        if (env.isAdActivity(pkg)) {
            env.log.line("▶ 偵測到廣告畫面，交給廣告處理")
            env.startAd("偵測到廣告畫面")
            return
        }
        val rules = Pack.rules(id)
        val screenChanged = changed(scr.bmp)

        // 1) 依序：close（彈窗）→ ad（看廣告拿獎勵）→ tap（流程按鈕）
        for (kind in listOf("close", "back", "ad", "tap")) {
            for (r in rules) {
                if (r.kind != kind) continue
                if (now - (lastRuleTap[r.name] ?: 0) < r.cooldownMs) continue
                if (kind == "close" && closeGuard.blocked(r, now)) continue
                val ov = ruleOverride(env, scr, r)
                if (ov == false) continue
                if (ov != true) {
                    if (r.maxPerLevel > 0 && (perLevel[r.name] ?: 0) >= r.maxPerLevel) continue
                    if (r.after.isNotEmpty() && (perLevel[r.after] ?: 0) < r.afterCount) continue
                }
                val h = ruleHit(scr, r) ?: continue
                if (kind == "close") {
                    if (closeGuard.dimSkip(env, scr, h, r)) continue
                    if (closeGuard.beforeTap(env, scr, r, now)) { lastRuleTap[r.name] = now; return }
                } else closeGuard.other()
                lastRuleTap[r.name] = now
                perLevel[r.name] = (perLevel[r.name] ?: 0) + 1
                for (n in r.resets) perLevel[n] = 0
                val what = when (kind) { "close" -> "關閉彈窗"; "back" -> "按返回離開"; "ad" -> "看廣告"; else -> "點" }
                env.log.line("${if (kind == "ad") "▶" else "✔"} $what「${r.name}」（${"%.2f".format(h.score)}）${if (kind == "back") "" else "於 (${h.cx},${h.cy})"}")
                env.log.shot(scr.bmp, "${kind}_${r.name}")
                if (kind == "back") env.back() else env.tap(h.cx, h.cy)
                inc(when (kind) { "close" -> "關彈窗"; "ad" -> "看廣告"; else -> r.name })
                if (kind == "ad") env.startAd(r.name)
                // 過關／開始下一關：每關計數歸零
                if (r.newLevel) newLevel()
                env.status("$what：${r.name}")
                return
            }
        }

        // 2) 關卡中？
        val levelHit = rules.firstOrNull { it.kind == "level" && ruleHit(scr, it) != null }
        if (levelHit != null) {
            if (!inLevel) { inLevel = true; levelSince = now; closeGuard.other(); env.log.line("▶ 進入關卡"); onEnterLevel(now) }
            if (!onLevel(env, scr, now)) {
                learn(env, scr, now, screenChanged, "learn_level")
                env.status("學習模式：關卡畫面截圖中（$learnShots 張）")
            }
            return
        }
        inLevel = false

        // 3) 其他已知畫面（home）：只學習
        if (rules.any { it.kind == "home" && ruleHit(scr, it) != null }) {
            learn(env, scr, now, screenChanged, "learn_home")
            env.status("學習模式：已知畫面")
            return
        }

        // 4) 認不出的畫面：截圖上傳（每 10 秒最多一張、畫面有變才存）
        if (screenChanged && now - lastUnknownShot >= UNKNOWN_EVERY_MS && learnShots < LEARN_MAX) {
            lastUnknownShot = now
            learnShots++
            val name = env.log.shot(scr.bmp, "unknown_screen")
            env.log.line("  未知畫面已截圖：$name（範本包 v${Pack.version}，規則 ${rules.size} 條）")
        }
        env.status("學習模式：等待範本（已截 $learnShots 張）")
    }

    /** 開始新的一關（點了流程按鈕後） */
    protected open fun newLevel() { perLevel.clear() }

    protected fun learn(env: Env, scr: Matcher.Screen, now: Long, changed: Boolean, tag: String) {
        if (!changed || now - lastLearnShot < LEARN_EVERY_MS || learnShots >= LEARN_MAX) return
        lastLearnShot = now
        learnShots++
        env.log.shot(scr.bmp, tag)
    }

    /** 縮圖簽名比對：畫面有沒有明顯變化 */
    private fun changed(bmp: Bitmap): Boolean {
        val w = 24; val h = 52
        val s = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h); s.getPixels(px, 0, w, 0, 0, w, h); s.recycle()
        val sig = IntArray(px.size) { val c = px[it]; (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10 }
        val prev = lastSig
        lastSig = sig
        if (prev == null) return true
        var d = 0L
        for (i in sig.indices) d += abs(sig[i] - prev[i])
        return d / sig.size > 6
    }

    /**
     * 遊戲模組可以臨時改變某條規則能不能點：null＝照範本包的 max_per_level／after 判斷；
     * false＝這輪不點；true＝可以點（略過 max_per_level／after，冷卻照算）
     */
    protected open fun ruleOverride(env: Env, scr: Matcher.Screen, r: Pack.Rule): Boolean? = null

    /** 進入關卡時呼叫 */
    protected open fun onEnterLevel(now: Long) {}

    /** 關卡中每輪呼叫；回傳 false＝沒有自動玩法（改成學習截圖） */
    protected open suspend fun onLevel(env: Env, scr: Matcher.Screen, now: Long): Boolean = false
}
