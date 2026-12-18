package com.asyong.gameauto.core

import android.content.Context
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * 把記錄／截圖透過 Tailscale 傳到電腦上的 log_receiver.py。
 * 電腦位址存在設定裡（例：100.98.87.55:8770），留空就不上傳。
 * 傳不出去不影響手機本機的記錄（手機上一樣有一份）。
 */
object Uploader {
    private const val PREFS = "uploader"
    private const val KEY_HOST = "host"
    const val DEFAULT_HOST = "100.98.87.55:8770"

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var appCtx: Context

    @Volatile var okCount = 0; private set
    @Volatile var failCount = 0; private set
    @Volatile var lastError: String = ""; private set
    @Volatile private var offlineUntil = 0L

    fun init(ctx: Context) { appCtx = ctx.applicationContext }

    fun host(): String = appCtx.getSharedPreferences(PREFS, 0).getString(KEY_HOST, DEFAULT_HOST)?.trim().orEmpty()

    fun setHost(h: String) {
        appCtx.getSharedPreferences(PREFS, 0).edit().putString(KEY_HOST, h.trim()).apply()
        offlineUntil = 0
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** relPath = 遊戲/開始時間/檔名 */
    fun send(gameId: String, session: String, name: String, bytes: ByteArray) {
        if (!::appCtx.isInitialized) return
        val h = host()
        if (h.isEmpty()) return
        io.execute {
            // 電腦連不上時，60 秒內不再嘗試，避免每張截圖都卡 5 秒
            if (System.currentTimeMillis() < offlineUntil) { failCount++; return@execute }
            var conn: HttpURLConnection? = null
            try {
                val url = URL("http://$h/upload/${enc(gameId)}/${enc(session)}/${enc(name)}")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    connectTimeout = 4000
                    readTimeout = 8000
                    doOutput = true
                    setFixedLengthStreamingMode(bytes.size)
                    setRequestProperty("Content-Type", "application/octet-stream")
                }
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                if (code == 200) {
                    okCount++
                    lastError = ""
                } else {
                    failCount++
                    lastError = "HTTP $code"
                }
            } catch (e: Exception) {
                failCount++
                lastError = "${e.javaClass.simpleName}: ${e.message}"
                offlineUntil = System.currentTimeMillis() + 60_000
                Log.w(RunLog.TAG, "上傳失敗 $name：$lastError")
            } finally {
                conn?.disconnect()
            }
        }
    }

    /** 測試連線（主畫面按鈕用），回傳結果文字 */
    fun ping(h: String): String = try {
        val conn = (URL("http://${h.trim()}/ping").openConnection() as HttpURLConnection).apply {
            connectTimeout = 4000; readTimeout = 4000
        }
        val code = conn.responseCode
        val body = conn.inputStream.bufferedReader().readText()
        conn.disconnect()
        if (code == 200) "✅ 連線成功（$body）" else "❌ HTTP $code"
    } catch (e: Exception) {
        "❌ 連不上：${e.javaClass.simpleName} ${e.message ?: ""}"
    }
}
