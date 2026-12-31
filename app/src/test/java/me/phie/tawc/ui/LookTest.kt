package me.phie.tawc.ui

import me.phie.tawc.install.DistroColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Everything that is read can be read, in the three looks. */
class LookTest {
    private fun colors(file: String): Map<String, Int> =
        Regex("""<color name="tawc_(\w+)">#([0-9A-Fa-f]{6,8})</color>""").findAll(File("src/main/res/$file").readText())
            .associate { it.groupValues[1] to it.groupValues[2].let { hex -> (if (hex.length == 6) "FF$hex" else hex).toLong(16).toInt() } }

    private val light = colors("values/colors.xml").filterKeys { !it.startsWith("black_") }
    private val dark = colors("values-night/colors.xml")
    private val black = colors("values/colors.xml").filterKeys { it.startsWith("black_") }.mapKeys { it.key.removePrefix("black_") }
    private val looks = mapOf("light" to light, "dark" to dark, "black" to black)

    private fun check(what: String, text: Int, behind: Int, least: Double) {
        val contrast = Mix.contrast(text, behind)
        assertTrue("$what: ${"%.2f".format(contrast)}", contrast >= least)
    }

    @Test
    fun eachLookHasEveryColor() {
        assertEquals(light.keys, dark.keys)
        assertEquals(light.keys, black.keys)
        assertEquals(15, light.size)
        assertEquals(0xFF000000.toInt(), black.getValue("bg"))
    }

    @Test
    fun textOnThePageAndOnCards() {
        for ((name, c) in looks) for (text in listOf("ink", "muted", "accent_text", "ok", "warn", "bad")) for (behind in listOf("bg", "card")) {
            check("$name $text on $behind", c.getValue(text), c.getValue(behind), 4.5)
        }
    }

    @Test
    fun textOnButtonsAndChips() {
        for ((name, c) in looks) {
            check("$name on accent", c.getValue("on_accent"), c.getValue("accent"), 4.5)
            check("$name on bad", c.getValue("on_bad"), c.getValue("bad"), 4.5)
            check("$name selected", c.getValue("ink"), c.getValue("accent_soft"), 4.5)
            check("$name accent text selected", c.getValue("accent_text"), c.getValue("accent_soft"), 4.5)
            check("$name plain button", c.getValue("ink"), c.getValue("card2"), 4.5)
        }
    }

    @Test
    fun distroColors() {
        for ((name, c) in looks) for (color in DistroColor.entries) {
            val t = color.tones(dark = name != "light", black = name == "black")
            // The letter on the badge has the page's color.
            check("$name $color letter", c.getValue("bg"), t.main, 4.5)
            check("$name $color text", t.ink, t.soft, 4.5)
            check("$name $color badge on a card", t.main, c.getValue("card"), 3.0)
        }
        // The notification's: a white letter.
        for (color in DistroColor.entries) check("notification $color", 0xFFFFFFFF.toInt(), color.tones(dark = false, black = false).main, 4.5)
    }

    @Test
    fun aNewDistroGetsAColorOfItsOwn() {
        val taken = ArrayList<DistroColor>()
        repeat(DistroColor.entries.size) { taken += DistroColor.next(taken) }
        assertEquals(DistroColor.entries.toSet(), taken.toSet())
        assertEquals(DistroColor.entries.first(), DistroColor.next(taken))
        for (color in DistroColor.entries) assertEquals(color, DistroColor.fromKeyOrNull(color.key))
    }

    @Test
    fun theLetterOnABadge() {
        assertEquals("P", DoorDrawable.letterOf("personal"))
        assertEquals("2", DoorDrawable.letterOf(" (2) test"))
        assertEquals("Ä", DoorDrawable.letterOf("ärger"))
        assertEquals("?", DoorDrawable.letterOf("..."))
        assertEquals("?", DoorDrawable.letterOf(""))
    }
}
