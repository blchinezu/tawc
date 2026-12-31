package me.phie.tawc.levels

/** What has a row of its own on a [RunPage]: one [RunSetting], or a few that are one thing to the user. */
class RunLine(vararg settings: RunSetting<*>) {
    val settings: List<RunSetting<*>> = settings.toList()
    val main: RunSetting<*> get() = settings.first()
    val id: String get() = main.id
    val page: RunPage get() = main.page

    fun isFor(kind: TileKind?): Boolean = main.isFor(kind)

    /** Something of it is set at the level of [chain] itself. */
    fun isOwn(chain: Chain): Boolean = settings.any(chain::isOwn)

    /** What of it [choices] set. */
    fun isIn(choices: Choices): Boolean = settings.any { it.get(choices) != null }

    companion object {
        val SCALE = RunLine(RunSetting.SCALE, RunSetting.SCALE_DESK, RunSetting.SCALE_MONITOR)
        val AFTER = RunLine(RunSetting.AFTER, RunSetting.AFTER_MINUTES)

        val all: List<RunLine> = listOf(
            SCALE, RunLine(RunSetting.TEXT), RunLine(RunSetting.FULLSCREEN), RunLine(RunSetting.DESK_FULLSCREEN),
            RunLine(RunSetting.SCREEN_ON), RunLine(RunSetting.RESOLUTION), RunLine(RunSetting.MIN_RATE), RunLine(RunSetting.GRAPHICS),
            RunLine(RunSetting.BLUR),
            RunLine(RunSetting.KEYBOARD_BUTTON), RunLine(RunSetting.KEYBOARD_START), RunLine(RunSetting.TOUCH), RunLine(RunSetting.PEN),
            RunLine(RunSetting.FOREGROUND), RunLine(RunSetting.BACKGROUND), AFTER, RunLine(RunSetting.FORCE_CLOSE), RunLine(RunSetting.CHARGING),
        )

        fun of(id: String): RunLine? = all.firstOrNull { it.id == id }

        fun on(page: RunPage, kind: TileKind?): List<RunLine> = all.filter { it.page == page && it.isFor(kind) }
    }
}
