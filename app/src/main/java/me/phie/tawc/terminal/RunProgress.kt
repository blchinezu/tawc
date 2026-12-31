package me.phie.tawc.terminal

/** How far an install or update is, read off what it prints. */
internal data class RunProgress(
    /** 0..100, or null when it doesn't say. */
    val percent: Int? = null,
    /** "3 of 50". */
    val step: Int = 0,
    val steps: Int = 0,
    /** What it is at: the app being installed, or its last line. */
    val at: String = "",
) {
    companion object {
        /** apt's bar at the bottom of the screen. */
        private val APT = Regex("""Progress: \[\s*(\d{1,3})%]""")
        /** apt while it downloads: `42% [3 firefox 12.3 MB/...`. */
        private val DOWNLOAD = Regex("""^\s*(\d{1,3})% \[""")
        /** pacman: `( 31/50) upgrading foo   [####] 100%`, `Total ( 3/50) ...  42%`. */
        private val PACMAN = Regex("""\(\s*(\d+)/(\d+)\)""")
        private val PERCENT = Regex("""\s(\d{1,3})%\s*$""")
        /** run.sh of the catalog: `==> [1/3] Firefox`. */
        private val APP = Regex("""^==> \[(\d+)/(\d+)] (.+)""")
        private val ESCAPES = Regex("\u001b\\[[0-9;?]*[A-Za-z]")

        /** [lines]: the end of its output, the latest last. */
        fun of(lines: List<String>): RunProgress {
            val clean = lines.map { it.replace(ESCAPES, "").trimEnd() }.filter { it.isNotBlank() }
            val app = clean.lastOrNull { APP.containsMatchIn(it) }?.let { APP.find(it)!!.groupValues }
            // Only what came after the last heading is about that app.
            val since = clean.indexOfLast { APP.containsMatchIn(it) }
            val tail = clean.drop(since + 1)
            var percent: Int? = null
            var step = 0
            var steps = 0
            for (line in tail.asReversed()) {
                val apt = APT.find(line) ?: DOWNLOAD.find(line)
                if (apt != null) {
                    percent = apt.groupValues[1].toInt()
                    break
                }
                val pacman = PACMAN.find(line) ?: continue
                step = pacman.groupValues[1].toIntOrNull() ?: 0
                steps = pacman.groupValues[2].toIntOrNull() ?: 0
                if (steps <= 0 || step > steps) {
                    step = 0
                    steps = 0
                    continue
                }
                // A step counts as far as its own bar is.
                val own = PERCENT.find(line)?.groupValues?.get(1)?.toInt()?.coerceAtMost(100) ?: 100
                percent = ((step - 1) * 100 + own) / steps
                break
            }
            if (app != null) {
                val at = app[1].toIntOrNull() ?: 0
                val of = app[2].toIntOrNull() ?: 0
                // Several apps: how far among them, with the one it is at.
                val all = if (of > 1) ((at - 1) * 100 + (percent ?: 0)) / of else percent
                return RunProgress(all?.coerceIn(0, 100), if (of > 1) at else 0, if (of > 1) of else 0, app[3].trim())
            }
            return RunProgress(percent?.coerceIn(0, 100), step, steps, tail.lastOrNull()?.trim().orEmpty())
        }
    }
}
