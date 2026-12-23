package com.asyong.gameauto.core

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 遠端範本包：不用重裝 App 就能更新圖案範本與按鈕規則。
 *
 * GitHub repo 的 packs/ 資料夾：
 *   packs/manifest.json  —— 版本號、檔案清單、廣告關閉鈕、各遊戲的按鈕規則與解謎參數
 *   packs/<路徑>.png     —— 範本圖
 *
 * App 啟動（按開始）時、之後每 6 小時檢查一次 manifest 版本，有新版就下載到 App 內部空間，
 * Matcher 讀範本時優先用下載的版本，沒有才用 App 內建的 assets。
 *
 * manifest.json 格式：
 * {
 *   "version": 3,
 *   "files": ["common/tpl/x_new.png", "screwout/tpl/play.png"],
 *   "corner": [ {"label":"右上 ✕","path":"common/tpl/x_new","ref":720,"region":[0.75,0,1,0.12],"th":0.85} ],
 *   "games": {
 *     "screwout": {
 *       "rules":  [ {"name":"PLAY","kind":"tap","path":"screwout/tpl/play","ref":720,"region":[0.2,0.8,0.8,0.95],"th":0.85} ],
 *       "solver": { "enabled": false, ... }
 *     }
 *   }
 * }
 * 規則 kind：close＝關掉充值/活動彈窗、tap＝流程按鈕（開始/下一關/繼續）、ad＝看廣告拿獎勵、
 *           coin＝花金幣（卡關才用）、level＝關卡中的畫面標記、home＝其他遊戲畫面標記（不點）
 */
object Pack {
    /** 依序嘗試：GitHub raw → jsDelivr CDN（raw 連不上時的備援） */
    private val BASES = listOf(
        "https://raw.githubusercontent.com/20171109ggggggg-art/game-auto/main/packs/",
        "https://cdn.jsdelivr.net/gh/20171109ggggggg-art/game-auto@main/packs/",
    )
    @Volatile private var baseIdx = 0
    @Volatile private var lastCheckWall = 0L
    fun lastCheckText(): String = if (lastCheckWall == 0L) "" else
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(lastCheckWall))
    private const val CHECK_EVERY_MS = 6 * 3600_000L

    data class Rule(
        val name: String,
        val kind: String,
        val tpl: Tpl,
        val th: Float,
        /** 額外檢查按鈕顏色：green / blue / red，空白＝不檢查 */
        val color: String,
        /** 同一條規則兩次點擊至少間隔多久 */
        val cooldownMs: Long,
        /** 每關最多幾次（0＝不限） */
        val maxPerLevel: Int,
        /** 點了這個按鈕＝開始新的一關（每關次數歸零） */
        val newLevel: Boolean,
        /** 要等另一條規則這關已經點了 afterCount 次才可以點（例：看廣告 3 次都沒用才花金幣） */
        val after: String,
        val afterCount: Int,
        /** 點了這個按鈕後，把這些規則（逗號分隔）的本關次數歸零（例：花金幣後，看廣告次數重新算 3 次） */
        val resets: List<String> = emptyList(),
    )

    private lateinit var dir: File
    @Volatile var version = 0; private set
    @Volatile private var manifest = JSONObject()
    @Volatile private var lastCheck = 0L
    @Volatile var lastMessage = ""; private set

    @Synchronized
    fun init(ctx: Context) {
        if (::dir.isInitialized) return
        dir = File(ctx.filesDir, "packs").apply { mkdirs() }
        load()
    }

    /** 下載的範本檔（沒有就回傳 null，改用內建 assets） */
    fun file(relPath: String): File? {
        if (!::dir.isInitialized) return null
        val f = File(dir, relPath)
        return if (f.isFile && f.length() > 0) f else null
    }

    private fun load() {
        try {
            val f = File(dir, "manifest.json")
            if (f.isFile) {
                manifest = JSONObject(f.readText())
                version = manifest.optInt("version", 0)
            }
        } catch (e: Exception) {
            Log.w(RunLog.TAG, "範本包讀取失敗：$e")
        }
    }

    /** 檢查並下載新版；回傳 true＝有更新。在背景執行緒呼叫。 */
    fun refreshIfDue(force: Boolean = false): Boolean {
        if (!::dir.isInitialized) return false
        val now = System.currentTimeMillis()
        if (!force && now - lastCheck < CHECK_EVERY_MS) return false
        lastCheck = now
        lastCheckWall = now
        return try {
            val remote = JSONObject(get("manifest.json").toString(Charsets.UTF_8))
            val rv = remote.optInt("version", 0)
            if (rv <= version) { lastMessage = "範本包 v$version 已是最新"; return false }
            val files = remote.optJSONArray("files") ?: JSONArray()
            for (i in 0 until files.length()) {
                val rel = files.getString(i)
                if (rel.contains("..")) continue
                val out = File(dir, rel)
                out.parentFile?.mkdirs()
                val tmp = File(out.path + ".tmp")
                tmp.writeBytes(get(rel))
                tmp.renameTo(out)
            }
            File(dir, "manifest.json").writeText(remote.toString())
            manifest = remote
            val old = version
            version = rv
            Matcher.clearCache()
            lastMessage = "範本包更新 v$old → v$rv（${files.length()} 個檔案）"
            true
        } catch (e: Exception) {
            lastMessage = "範本包檢查失敗（1 分鐘後重試）：${e.javaClass.simpleName} ${e.message ?: ""}"
            lastCheck = now - CHECK_EVERY_MS + 60_000      // 失敗不要等 6 小時，1 分鐘後再試
            false
        }
    }

    /** 先用上次成功的來源，失敗就換下一個 */
    private fun get(rel: String): ByteArray {
        var err: Exception? = null
        for (k in BASES.indices) {
            val idx = (baseIdx + k) % BASES.size
            try {
                val c = (URL(BASES[idx] + rel + "?t=" + System.currentTimeMillis() / 60000).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000; readTimeout = 20000
                    setRequestProperty("Cache-Control", "no-cache")
                }
                try {
                    if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode} $rel")
                    val b = c.inputStream.use { it.readBytes() }
                    baseIdx = idx
                    return b
                } finally { c.disconnect() }
            } catch (e: Exception) { err = e }
        }
        throw err ?: IllegalStateException("無法下載 $rel")
    }

    private fun tplOf(o: JSONObject): Tpl {
        val r = o.optJSONArray("region")
        val reg = if (r != null && r.length() == 4) FloatArray(4) { r.getDouble(it).toFloat() } else floatArrayOf(0f, 0f, 1f, 1f)
        return Tpl(o.getString("path"), o.optDouble("ref", 720.0).toFloat(), reg)
    }

    /**
     * 程式內建範本的覆寫："tpl_override": { "berry/tpl/get_green": { "ref": 1159, "region": [..4..], "th_adjust": 0.03 } }
     * 圖檔本身要換的話，把同路徑的 png 放進 files 就會優先用範本包的版本。
     * th_adjust：比對分數加減（正數＝更容易過門檻），用來微調程式裡寫死的門檻。
     */
    @Volatile private var ovCacheVer = -1
    private var ovCache: Map<String, Triple<Float?, FloatArray?, Float>> = emptyMap()
    fun override(path: String): Triple<Float?, FloatArray?, Float>? {
        val v = version
        if (v != ovCacheVer) {
            ovCache = try {
                val o = manifest.optJSONObject("tpl_override") ?: JSONObject()
                o.keys().asSequence().associateWith { k ->
                    val e = o.getJSONObject(k)
                    val r = e.optJSONArray("region")
                    Triple(
                        if (e.has("ref")) e.getDouble("ref").toFloat() else null,
                        if (r != null && r.length() == 4) FloatArray(4) { r.getDouble(it).toFloat() } else null,
                        e.optDouble("th_adjust", 0.0).toFloat(),
                    )
                }
            } catch (e: Exception) { emptyMap() }
            ovCacheVer = v
        }
        return ovCache[path]
    }

    /** 範本包裡額外的廣告關閉鈕（label, 模板, 門檻） */
    fun corner(): List<Triple<String, Tpl, Float>> = try {
        val a = manifest.optJSONArray("corner") ?: JSONArray()
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Triple(o.optString("label", "範本包按鈕"), tplOf(o), o.optDouble("th", 0.85).toFloat())
        }
    } catch (e: Exception) { emptyList() }

    fun rules(game: String): List<Rule> = try {
        val a = manifest.optJSONObject("games")?.optJSONObject(game)?.optJSONArray("rules") ?: JSONArray()
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Rule(
                o.optString("name", o.getString("path").substringAfterLast('/')),
                o.optString("kind", "tap"),
                tplOf(o),
                o.optDouble("th", 0.85).toFloat(),
                o.optString("color", ""),
                o.optLong("cooldown_ms", 4000L),
                o.optInt("max_per_level", 0),
                o.optBoolean("new_level", false),
                o.optString("after", ""),
                o.optInt("after_count", 0),
                o.optString("resets", "").split(',').map { it.trim() }.filter { it.isNotEmpty() },
            )
        }
    } catch (e: Exception) { emptyList() }

    data class GameDef(val id: String, val name: String, val pkg: String, val desc: String)

    /** 範本包定義的遊戲（有 name 與 pkg 的 games.<id>） */
    fun gameDefs(): List<GameDef> = try {
        val g = manifest.optJSONObject("games") ?: JSONObject()
        g.keys().asSequence().mapNotNull { id ->
            val o = g.optJSONObject(id) ?: return@mapNotNull null
            val pkg = o.optString("pkg", ""); val name = o.optString("name", "")
            if (pkg.isEmpty() || name.isEmpty()) null
            else GameDef(id, name, pkg, o.optString("desc", "範本包定義的遊戲：學習模式＋自動關彈窗／流程按鈕／廣告"))
        }.toList()
    } catch (e: Exception) { emptyList() }

    /** 遊戲的其他參數（例如解謎設定） */
    fun config(game: String, key: String): JSONObject? =
        manifest.optJSONObject("games")?.optJSONObject(game)?.optJSONObject(key)
}
