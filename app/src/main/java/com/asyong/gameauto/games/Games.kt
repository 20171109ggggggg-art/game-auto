package com.asyong.gameauto.games

import com.asyong.gameauto.core.GameModule
import com.asyong.gameauto.core.Pack
import com.asyong.gameauto.core.PackGame

/**
 * 所有支援的遊戲：
 *  - 內建（有寫程式的）：BerryFactory、ScrewOut
 *  - 範本包定義的：manifest.json 的 games.<id> 有 name 和 pkg 就會自動加入（通用 PackGame，不用改程式）
 */
object Games {
    private val BUILTIN: List<GameModule> = listOf(
        BerryFactory,
        ScrewOut,
    )
    private val packGames = HashMap<String, PackGame>()

    val ALL: List<GameModule>
        get() {
            val extra = Pack.gameDefs().filter { d -> BUILTIN.none { it.id == d.id || it.pkg == d.pkg } }
                .map { d -> packGames.getOrPut(d.id) { PackGame(d.id, d.name, d.pkg, d.desc) } }
            return BUILTIN + extra
        }

    fun byPkg(pkg: String?): GameModule? = ALL.firstOrNull { it.pkg == pkg }
    fun byId(id: String): GameModule? = ALL.firstOrNull { it.id == id }
}
