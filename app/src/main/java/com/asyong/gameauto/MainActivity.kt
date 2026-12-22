package com.asyong.gameauto

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.asyong.gameauto.core.AutoService
import com.asyong.gameauto.core.Uploader
import android.widget.EditText
import com.asyong.gameauto.games.Games

class MainActivity : Activity() {

    private lateinit var statusTv: TextView
    private lateinit var startBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "遊戲自動 v${AutoService.VERSION}"
            textSize = 22f
            setTextColor(Color.BLACK)
        })
        statusTv = TextView(this).apply {
            textSize = 15f
            setPadding(0, pad, 0, pad)
        }
        root.addView(statusTv)

        root.addView(Button(this).apply {
            text = "開啟無障礙設定（啟用「遊戲自動點擊」）"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        startBtn = Button(this).apply {
            text = "顯示懸浮按鈕（回到遊戲時出現）"
            setOnClickListener {
                val s = AutoService.instance ?: return@setOnClickListener
                s.unhideOverlay()
                android.widget.Toast.makeText(this@MainActivity, "回到遊戲時懸浮按鈕就會出現", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(startBtn)

        // 記錄自動傳到電腦（Tailscale）
        Uploader.init(this)
        root.addView(TextView(this).apply {
            text = "記錄自動傳到電腦（Tailscale）"
            textSize = 17f
            setTextColor(Color.BLACK)
            setPadding(0, pad, 0, pad / 2)
        })
        val hostEt = EditText(this).apply {
            setText(Uploader.host())
            hint = "電腦 Tailscale IP:埠，例 ${Uploader.DEFAULT_HOST}（留空＝不上傳）"
            textSize = 14f
            setSingleLine()
        }
        root.addView(hostEt)
        val upStatus = TextView(this).apply { textSize = 13f }
        root.addView(Button(this).apply {
            text = "儲存並測試連線"
            setOnClickListener {
                val h = hostEt.text.toString()
                Uploader.setHost(h)
                if (h.isBlank()) { upStatus.text = "已關閉上傳"; return@setOnClickListener }
                upStatus.text = "測試中…"
                Thread {
                    val r = Uploader.ping(h)
                    upStatus.post { upStatus.text = r }
                }.start()
            }
        })
        root.addView(upStatus)
        root.addView(TextView(this).apply {
            textSize = 12f
            text = "電腦要先執行 log_receiver.py；記錄會存到電腦的 ad_closer\\ad_closer\\GameAuto\\GameAuto\\"
        })

        // 範本包：手動檢查更新＋顯示結果
        com.asyong.gameauto.core.Pack.init(this)
        root.addView(TextView(this).apply {
            text = "範本包（遊戲按鈕與廣告範本，從 GitHub 自動更新）"
            textSize = 17f
            setTextColor(Color.BLACK)
            setPadding(0, pad, 0, pad / 2)
        })
        val packStatus = TextView(this).apply { textSize = 13f; text = packText() }
        root.addView(Button(this).apply {
            text = "立即檢查範本包更新"
            setOnClickListener {
                packStatus.text = "檢查中…（目前 v${com.asyong.gameauto.core.Pack.version}）"
                Thread {
                    com.asyong.gameauto.core.Pack.refreshIfDue(force = true)
                    packStatus.post { packStatus.text = packText() }
                }.start()
            }
        })
        root.addView(packStatus)

        root.addView(TextView(this).apply {
            text = "支援的遊戲"
            textSize = 17f
            setTextColor(Color.BLACK)
            setPadding(0, pad, 0, pad / 2)
        })
        for (g in Games.ALL) {
            root.addView(Button(this).apply {
                text = "開啟 ${g.name}"
                setOnClickListener {
                    AutoService.instance?.unhideOverlay()
                    packageManager.getLaunchIntentForPackage(g.pkg)?.let { startActivity(it) }
                }
            })
            root.addView(TextView(this).apply {
                text = g.desc
                textSize = 13f
                setPadding(0, 0, 0, pad / 2)
            })
        }

        root.addView(TextView(this).apply {
            textSize = 14f
            setPadding(0, pad, 0, 0)
            text = """
                使用方式：
                1. 按「開啟無障礙設定」，在「已下載的應用程式」找到「遊戲自動點擊」並開啟。
                   （HyperOS 若顯示「受限設定」：設定→應用程式→遊戲自動→右上角⋮→允許受限設定，再回來開啟）
                2. 打開支援的遊戲，左側會自動出現懸浮按鈕「▶ 開始 ✕」，拖曳下方文字可移動位置。
                3. 按「▶ 開始」。程式會依前景遊戲自動切換對應模組。
                   開始後浮球縮成一顆小紅色 ✕：輕點＝停止，按住拖曳＝移動位置（會記住）。

                懸浮按鈕：
                • 只在支援的遊戲裡出現，離開遊戲自動隱藏（執行中會自動停止；看廣告跳到商店時不受影響）
                • 按「✕」收起並停止；離開遊戲再回來就會再出現

                廣告處理（所有遊戲共用）：
                • 「Reward in xx seconds」倒數中 → 等倒數完
                • Close／Skip／✕／關閉／跳過、「Reward granted ✕」→ 自動點
                • 跳到商店或瀏覽器 → 自動返回
                • 150 秒認不出 → 依序：返回 → 點角落 → 返回並切回遊戲

                記錄位置：下載/GameAuto/<遊戲>/<開始時間>/
                  run.log（文字記錄）、*.jpg（截圖）、*_nodes.txt（廣告畫面元件）
                出問題時把整個資料夾傳給我即可。

                建議：設定→電池→本 App 設為「無限制」，避免背景被系統關掉。
            """.trimIndent()
        })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun packText(): String {
        val p = com.asyong.gameauto.core.Pack
        return "目前範本包 v${p.version}" + (if (p.lastMessage.isNotEmpty()) "\n${p.lastCheckText()} ${p.lastMessage}" else "\n（這次開 App 還沒檢查過）")
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val svc = AutoService.instance
        statusTv.text = when {
            !isServiceEnabled() || svc == null -> "狀態：❌ 無障礙服務未啟用"
            svc.isRunning -> "狀態：✅ 執行中\n${svc.lastStatus}"
            else -> "狀態：⏸ 服務已啟用，尚未開始"
        }
        startBtn.isEnabled = svc != null
        if (Uploader.host().isNotEmpty()) {
            statusTv.append("\n上傳到電腦：成功 ${Uploader.okCount}、失敗 ${Uploader.failCount}" +
                if (Uploader.lastError.isNotEmpty()) "（${Uploader.lastError}）" else "")
            statusTv.append("\n範本包：v${com.asyong.gameauto.core.Pack.version}" +
                com.asyong.gameauto.core.Pack.lastMessage.let { if (it.isNotEmpty()) "（$it）" else "" })
            statusTv.append("\n待補傳：${Uploader.pendingCount} 個" +
                if (Uploader.droppedCount > 0) "（超過上限已丟棄 ${Uploader.droppedCount} 個）" else "")
        }
    }

    private fun isServiceEnabled(): Boolean {
        val target = ComponentName(this, AutoService::class.java).flattenToString()
        val list = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val sp = TextUtils.SimpleStringSplitter(':').apply { setString(list) }
        for (s in sp) if (s.equals(target, ignoreCase = true)) return true
        return false
    }
}
