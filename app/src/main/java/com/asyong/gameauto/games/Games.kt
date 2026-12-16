package com.asyong.gameauto.games

import com.asyong.gameauto.core.GameModule

/** 所有支援的遊戲（新增遊戲時加在這裡） */
object Games {
    val ALL: List<GameModule> = listOf(
        BerryFactory,
    )

    fun byPkg(pkg: String?): GameModule? = ALL.firstOrNull { it.pkg == pkg }
    fun byId(id: String): GameModule? = ALL.firstOrNull { it.id == id }
}
