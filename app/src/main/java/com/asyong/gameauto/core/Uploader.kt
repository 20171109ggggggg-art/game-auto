package com.asyong.gameauto.core

import android.content.Context
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 把記錄／截圖透過 Tailscale 傳到電腦上的 log_receiver.py。
 * 電腦位址存在設定裡（例：100.98.87.55:8770），留空就不上傳。
 *
 * 傳不出去的檔案會排隊（最多 300 個／60MB，超過丟最舊的），
 * 連不上時每 60 秒重試一次，連上後依序補傳。手機本機一樣有完整記錄。
 */
object Uploader {
    private const val PREFS = "uploader"
    private const val KEY_HOST = "host"
    const val DEFAULT_HOST = "100.98.87.55:8770"
    private const val MAX_ITEMS = 300
    private const val MAX_BYTES = 60L * 1024 * 1024
    private const val RETRY_MS = 60_000L

    private class Item(val game: String, val session: String, val name: String, val bytes: ByteArray)

    private lateinit var appCtx: Context
    /** 排隊中的檔案（依加入順序）；key = 遊戲/開始時間/檔名，同名（例如 run.log）只留最新一份 */
    private val queue = LinkedHashMap<String, Item>()
    private var queuedBytes = 0L
    private val lock = Object()
    private var worker: Thread? = null

    @Volatile var okCount = 0; private set
    @Volatile var failCount = 0; private set
    @Volatile var droppedCount = 0; private set
    @Volatile var lastError: String = ""; private set

    val pendingCount: Int get() = synchronized(lock) { queue.size }

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        synchronized(lock) {
            if (worker == null) {
                worker = Thread({ loop() }, "GameAutoUploader").apply { isDaemon = true; start() }
            }
        }
    }

    fun host(): String = appCtx.getSharedPreferences(PREFS, 0).getString(KEY_HOST, DEFAULT_HOST)?.trim().orEmpty()

    fun setHost(h: String) {
        appCtx.getSharedPreferences(PREFS, 0).edit().putString(KEY_HOST, h.trim()).apply()
        synchronized(lock) { lock.notifyAll() }      // 換位址後立刻重試
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** 排入上傳；relPath = 遊戲/開始時間/檔名 */
    fun send(gameId: String, session: String, name: String, bytes: ByteArray) {
        if (!::appCtx.isInitialized || host().isEmpty()) return
        val key = "$gameId/$session/$name"
        synchronized(lock) {
            queue.remove(key)?.let { queuedBytes -= it.bytes.size }
            queue[key] = Item(gameId, session, name, bytes)
            queuedBytes += bytes.size
            // 超過上限丟最舊的
            val it = queue.entries.iterator()
            while ((queue.size > MAX_ITEMS || queuedBytes > MAX_BYTES) && it.hasNext()) {
                val e = it.next()
                queuedBytes -= e.value.bytes.size
                it.remove()
                droppedCount++
            }
            lock.notifyAll()
        }
    }

    private fun loop() {
        while (true) {
            val entry: Map.Entry<String, Item>
            synchronized(lock) {
                while (queue.isEmpty() || host().isEmpty()) lock.wait()
                entry = queue.entries.first()
            }
            val item = entry.value
            val ok = put(item)
            synchronized(lock) {
                if (ok) {
                    // 上傳期間若同名檔（run.log）又更新過，保留新的那份
                    if (queue[entry.key] === item) {
                        queue.remove(entry.key)
                        queuedBytes -= item.bytes.size
                    }
                } else {
                    // 連不上：等 60 秒（或換位址）再試，檔案留在隊伍最前面
                    lock.wait(RETRY_MS)
                }
            }
        }
    }

    private fun put(item: Item): Boolean {
        val h = host()
        if (h.isEmpty()) return false
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://$h/upload/${enc(item.game)}/${enc(item.session)}/${enc(item.name)}")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                connectTimeout = 4000
                readTimeout = 10000
                doOutput = true
                setFixedLengthStreamingMode(item.bytes.size)
                setRequestProperty("Content-Type", "application/octet-stream")
            }
            conn.outputStream.use { it.write(item.bytes) }
            val code = conn.responseCode
            if (code == 200) {
                okCount++
                lastError = ""
                true
            } else if (code in 400..499) {
                // 伺服器拒收（路徑不合法、太大）：重試也沒用，直接丟掉這個檔
                failCount++
                lastError = "HTTP $code（${item.name} 已略過）"
                true   // 讓 loop 把它移出隊伍
            } else {
                failCount++
                lastError = "HTTP $code"
                false
            }
        } catch (e: Exception) {
            failCount++
            lastError = "${e.javaClass.simpleName}: ${e.message}"
            Log.w(RunLog.TAG, "上傳失敗 ${item.name}：$lastError")
            false
        } finally {
            conn?.disconnect()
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
        if (code == 200) {
            synchronized(lock) { lock.notifyAll() }   // 連得上就立刻開始補傳
            "✅ 連線成功（$body）"
        } else "❌ HTTP $code"
    } catch (e: Exception) {
        "❌ 連不上：${e.javaClass.simpleName} ${e.message ?: ""}"
    }
}
