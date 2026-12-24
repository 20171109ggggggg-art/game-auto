package com.asyong.gameauto.core

/** 遊戲模組可以使用的共用功能（由 AutoService 提供） */
interface Env {
    val log: RunLog
    /** 點擊螢幕座標（原始解析度） */
    suspend fun tap(x: Int, y: Int): Boolean
    /** 更新懸浮視窗狀態文字 */
    fun status(s: String)
    /** 進入廣告模式：之後交給共用的廣告處理，直到模組的 isHome() 再度成立 */
    fun startAd(reason: String)
    /** 返回鍵 */
    fun back()
    /** 目前畫面的元件是否只有遊戲本身（Game view），沒有任何廣告元件 */
    fun isGameViewOnly(): Boolean
    /** 前景是不是遊戲裡的廣告 SDK 畫面（例如 Google AdActivity） */
    fun isAdActivity(gamePkg: String): Boolean = false
    /** 滑動（原始解析度座標），用來旋轉 3D 模型等 */
    suspend fun swipe(x0: Int, y0: Int, x1: Int, y1: Int, ms: Long = 350): Boolean = false
    /** 馬上再截一張圖（例：等動畫結束後確認結果）；呼叫的人負責 recycle()；失敗回傳 null */
    suspend fun freshShot(): android.graphics.Bitmap? = null
}

/** 廣告模式中回到遊戲主畫面時，模組的判斷結果 */
enum class AdHome {
    /** 廣告結束 */
    DONE,
    /** 模組做了處理（例如點 TRY AGAIN），廣告模式繼續並重新計時 */
    CONTINUE,
    /** 還在等廣告開始，廣告模式繼續、不重新計時 */
    WAIT,
    /** 放棄這次廣告 */
    GIVE_UP,
}

/**
 * 每款遊戲一個模組。新增遊戲：
 *  1. 在 games/ 新增一個繼承 GameModule 的 object
 *  2. 模板圖放 assets/<id>/tpl/ 資料夾（png）
 *  3. 加進 Games.BUILTIN；或不寫程式，直接在範本包 manifest.json 的 games.<id> 加 name／pkg／rules（通用 PackGame）
 */
abstract class GameModule {
    /** 英數代號，也是 assets 與記錄資料夾名稱 */
    abstract val id: String
    /** 顯示名稱 */
    abstract val name: String
    /** 遊戲套件名稱 */
    abstract val pkg: String
    /** 一行說明（顯示在主畫面） */
    abstract val desc: String
    /** 每輪間隔 */
    open val tickMs: Long = 2000L

    /** 是否為「廣告結束後會回到的」遊戲畫面 */
    abstract fun isHome(scr: Matcher.Screen): Boolean

    /** 遊戲在前景、且不在廣告模式時，每輪呼叫一次 */
    abstract suspend fun tick(env: Env, scr: Matcher.Screen)

    /**
     * 廣告模式中偵測到遊戲畫面時呼叫。
     * sinceAdStartMs = 進入廣告模式（或上次 CONTINUE）經過的毫秒；
     * adSeen = 這段期間是否真的離開過遊戲畫面（＝廣告有出現）。
     */
    open suspend fun onHomeDuringAd(env: Env, scr: Matcher.Screen, sinceAdStartMs: Long, adSeen: Boolean): AdHome = AdHome.DONE

    /** 每次開始時重設統計 */
    open fun reset() {}

    /** 停止時寫進 log 的統計 */
    open fun summary(): String = ""
}
