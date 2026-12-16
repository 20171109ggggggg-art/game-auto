package com.asyong.gameauto.core

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * 執行記錄：每個遊戲、每次按「開始」各一個資料夾
 *   Download/GameAuto/<遊戲id>/<yyyyMMdd_HHmmss>/run.log
 *   Download/GameAuto/<遊戲id>/<yyyyMMdd_HHmmss>/0001_<tag>.jpg   （關鍵畫面截圖）
 *   Download/GameAuto/<遊戲id>/<yyyyMMdd_HHmmss>/0002_<tag>.txt   （廣告畫面的元件樹）
 * 用 MediaStore 寫入，不需要儲存權限。
 */
class RunLog(private val ctx: Context, gameId: String, session: String) {
    val relDir = "Download/GameAuto/$gameId/$session/"
    private val io = Executors.newSingleThreadExecutor()
    private var logOut: OutputStream? = null
    private var n = 0
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private fun bg(r: () -> Unit) {
        try { io.execute(r) } catch (_: RejectedExecutionException) {}
    }

    private fun create(name: String, mime: String): Uri? = try {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
        }
        ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
    } catch (e: Exception) {
        Log.e(TAG, "建立檔案失敗 $name", e); null
    }

    fun line(msg: String) {
        val s = "[${timeFmt.format(Date())}] $msg"
        Log.i(TAG, s)
        bg {
            try {
                if (logOut == null) {
                    logOut = create("run.log", "text/plain")?.let { ctx.contentResolver.openOutputStream(it, "w") }
                }
                logOut?.let { it.write((s + "\n").toByteArray()); it.flush() }
            } catch (e: Exception) {
                Log.e(TAG, "寫入 log 失敗", e)
            }
        }
    }

    /** 存截圖（會複製一份，呼叫端仍可繼續使用原 bitmap）；回傳檔名 */
    fun shot(src: Bitmap, tag: String): String {
        n++
        val name = String.format(Locale.US, "%04d_%s.jpg", n, tag)
        val bmp = src.copy(Bitmap.Config.ARGB_8888, false) ?: return name
        bg {
            try {
                create(name, "image/jpeg")?.let { u ->
                    ctx.contentResolver.openOutputStream(u)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "存截圖失敗", e)
            } finally {
                bmp.recycle()
            }
        }
        return name
    }

    fun text(tag: String, content: String) {
        n++
        val name = String.format(Locale.US, "%04d_%s.txt", n, tag)
        bg {
            try {
                create(name, "text/plain")?.let { u ->
                    ctx.contentResolver.openOutputStream(u)?.use { it.write(content.toByteArray()) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "存文字失敗", e)
            }
        }
    }

    fun close() {
        bg { try { logOut?.close() } catch (_: Exception) {}; logOut = null }
        io.shutdown()
    }

    companion object { const val TAG = "GameAuto" }
}
