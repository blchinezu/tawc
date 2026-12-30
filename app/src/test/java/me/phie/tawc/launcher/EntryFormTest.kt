package me.phie.tawc.launcher

import me.phie.tawc.PointerEmulation
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.battery.BatterySettings
import me.phie.tawc.terminal.SshRoute
import me.phie.tawc.terminal.SshSecrets
import me.phie.tawc.terminal.SshSlot
import me.phie.tawc.terminal.SshTile
import me.phie.tawc.terminal.TerminalChoices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [EntryForm]: the editor's load → edit → store-fields logic. */
class EntryFormTest {

    private val firefox = LauncherEntry(
        id = "firefox", name = "Web", comment = "", exec = "firefox", terminal = false,
        iconPath = "", icon = "firefox", source = LauncherEntry.Source.DESKTOP,
        overridden = setOf("name", "env"), packaged = mapOf("name" to "Firefox"),
        env = mapOf("MOZ" to "1"),
    )

    @Test
    fun loadsEffectiveValuesOfAScannedEntry() {
        val f = EntryForm.of(firefox)
        assertEquals("Web", f.name)
        assertEquals("firefox", f.exec)
        assertEquals("firefox", f.icon)
        assertNull(f.iconFile)
        assertEquals(listOf("MOZ" to "1"), f.env)
        assertNull(f.graphics)
        // An image in effect blanks the icon field.
        val img = EntryForm.of(firefox.copy(iconFile = "web.png", overridden = setOf("iconFile")))
        assertEquals("", img.icon)
        assertEquals("web.png", img.iconFile)
    }

    @Test
    fun overridesHoldOnlyWhatDiffersFromPackaged() {
        val f = EntryForm.of(firefox)
        // Unchanged form: the name override stays, nothing else appears.
        assertEquals(EntryFields(name = "Web", env = mapOf("MOZ" to "1")), f.overrides(firefox, EntryFields()))
        // Typing the packaged value, or blank, drops the override;
        // whitespace doesn't count.
        assertNull(f.copy(name = " Firefox ").overrides(firefox, EntryFields()).name)
        assertNull(f.copy(name = "").overrides(firefox, EntryFields()).name)
        assertNull(f.copy(exec = "firefox").overrides(firefox, EntryFields()).exec)
        assertEquals("firefox -P x", f.copy(exec = "firefox -P x").overrides(firefox, EntryFields()).exec)
        assertEquals(true, f.copy(terminal = true).overrides(firefox, EntryFields()).terminal)
        assertNull(f.copy(terminal = false).overrides(firefox, EntryFields()).terminal)
        assertNull(f.copy(env = emptyList()).overrides(firefox, EntryFields()).env)
    }

    @Test
    fun syncthingKeepsOnlyWhatDiffers() {
        val tile = LauncherEntry(
            id = "tawc:syncthing", name = "Syncthing", comment = "", exec = "", terminal = false,
            iconPath = "", source = LauncherEntry.Source.BUILTIN, builtin = LauncherEntry.Builtin.SYNCTHING,
        )
        val f = EntryForm.of(tile, web = WebApp.OWN)
        assertEquals(EntryFields(), f.overrides(tile, EntryFields()))
        assertEquals("hover", f.copy(pointer = PointerEmulation.HOVER).overrides(tile, EntryFields()).pointer)
        val web = WebApp("", browser = "firefox", reload = true)
        val changed = f.copy(name = "Files", web = web, keepScreenOn = true).overrides(tile, EntryFields(hidden = true))
        assertEquals(EntryFields(name = "Files", web = web, keepScreenOn = true, hidden = true), changed)
        // Edited again, it still knows its own name.
        val edited = tile.with(changed, "")
        assertEquals("Files", edited.name)
        assertEquals("Syncthing", edited.packagedValue("name"))
        assertEquals(setOf("name", "web", "keepScreenOn"), edited.overridden)
        assertEquals(changed, EntryForm.of(edited, web = web).overrides(edited, changed))
        assertNull(EntryForm.of(edited, web = web).copy(name = "Syncthing").overrides(edited, changed).name)
    }

    @Test
    fun aWebsiteStartsWithoutPointerEmulation() {
        val site = EntryFields(name = "Site", web = WebApp("https://a.example"))
        val f = EntryForm.of(site, terminalDefault = false)
        assertEquals(PointerEmulation.NONE, f.pointer)
        assertEquals("none", f.shortcut(site).pointer)
        assertEquals(PointerEmulation.FULL, EntryForm.of(site.copy(pointer = "full"), terminalDefault = false).pointer)
        assertNull(EntryForm.of(EntryFields(exec = "x"), terminalDefault = false).pointer)
    }

    @Test
    fun theTerminalTileKeepsOnlyWhatDiffers() {
        val tile = LauncherEntry(
            id = "tawc:term", name = "Terminal", comment = "", exec = "", terminal = true,
            iconPath = "", source = LauncherEntry.Source.BUILTIN, builtin = LauncherEntry.Builtin.TERM,
        )
        val f = EntryForm.of(tile)
        assertEquals(EntryFields(), f.overrides(tile, EntryFields()))
        val look = TerminalChoices(hideBars = true)
        val changed = f.copy(term = look).overrides(tile, EntryFields(hidden = true))
        assertEquals(EntryFields(term = look, hidden = true), changed)
        assertEquals(look, EntryForm.of(tile.with(changed, ""), term = changed.term).term)
    }

    @Test
    fun anSshConnectionIsAShortcut() {
        val ssh = SshTile(SshRoute("ssh me@box"))
        val f = EntryForm.of(EntryFields(terminal = true), terminalDefault = false)
            .copy(name = "Box", exec = ssh.plainCommand(), ssh = ssh, term = TerminalChoices(keysBar = false))
        val battery = BatterySettings(afterMinutes = 5)
        val stored = f.shortcut(EntryFields(battery = battery))
        assertEquals(
            EntryFields(name = "Box", exec = "ssh -t me@box", terminal = true, ssh = ssh, term = TerminalChoices(keysBar = false), battery = battery),
            stored,
        )
        assertEquals(f, EntryForm.of(stored, terminalDefault = false))
        // A password counts as a change, though it isn't stored with the tile.
        val secret = f.copy(secrets = SshSecrets().with(false, SshSlot.MACHINE, ssh.direct, "hush"))
        assertNotEquals(f, secret)
        assertFalse(secret.toString().contains("hush"))
    }

    @Test
    fun keepScreenOnRoundTrips() {
        val f = EntryForm.of(firefox.copy(keepScreenOn = true))
        assertEquals(true, f.keepScreenOn)
        assertEquals(true, f.overrides(firefox, EntryFields()).keepScreenOn)
        assertEquals(true, f.shortcut(EntryFields()).keepScreenOn)
        // Off clears a stored value.
        assertNull(f.copy(keepScreenOn = false).overrides(firefox, EntryFields(keepScreenOn = true)).keepScreenOn)
        assertEquals(true, EntryForm.of(EntryFields(keepScreenOn = true), false).keepScreenOn)
        assertEquals(false, EntryForm.of(EntryFields(), false).keepScreenOn)
    }

    @Test
    fun theLockRoundTrips() {
        val f = EntryForm.of(firefox, locked = true)
        assertEquals(true, f.overrides(firefox, EntryFields()).locked)
        assertEquals(true, f.shortcut(EntryFields()).locked)
        assertNull(f.copy(locked = false).overrides(firefox, EntryFields(locked = true)).locked)
        assertNull(f.copy(locked = false).shortcut(EntryFields(locked = true)).locked)
        assertEquals(true, EntryForm.of(EntryFields(locked = true), false).locked)
        assertEquals(false, EntryForm.of(EntryFields(), false).locked)
        assertEquals(true, EntryFields.fromJson(EntryFields(locked = true).toJson()).locked)

        assertNull(f.shortcut(EntryFields(lockAgain = true)).lockAgain)
        val again = EntryForm.of(EntryFields(locked = true, lockAgain = true), false)
        assertEquals(EntryFields(locked = true, lockAgain = true), again.overrides(firefox, EntryFields()).let { EntryFields(locked = it.locked, lockAgain = it.lockAgain) })
        // Not without the lock.
        assertNull(again.copy(locked = false).shortcut(EntryFields(lockAgain = true)).lockAgain)
    }

    @Test
    fun keyboardAtStartRoundTrips() {
        val f = EntryForm.of(firefox.copy(keyboardAtStart = true))
        assertEquals(true, f.keyboardAtStart)
        assertEquals(true, f.overrides(firefox, EntryFields()).keyboardAtStart)
        assertEquals(true, f.shortcut(EntryFields()).keyboardAtStart)
        // Off clears a stored value.
        assertNull(f.copy(keyboardAtStart = false).overrides(firefox, EntryFields(keyboardAtStart = true)).keyboardAtStart)
        assertEquals(true, EntryForm.of(EntryFields(keyboardAtStart = true), false).keyboardAtStart)
        assertEquals(false, EntryForm.of(EntryFields(), false).keyboardAtStart)
    }

    @Test
    fun graphicsRoundTrips() {
        val f = EntryForm.of(firefox.copy(graphics = "vulkan"))
        assertEquals(GraphicsChoice.Vulkan, f.graphics)
        assertEquals("vulkan", f.overrides(firefox, EntryFields()).graphics)
        assertEquals("vulkan", f.shortcut(EntryFields()).graphics)
        assertEquals(GraphicsChoice.Backend(GraphicsBackend.CPU), EntryForm.of(firefox.copy(graphics = "cpu")).graphics)
        // Default clears a stored choice.
        assertNull(f.copy(graphics = null).overrides(firefox, EntryFields(graphics = "cpu")).graphics)
        // Saving drops the old GPU checkbox: its meaning is in graphics now.
        assertNull(f.overrides(firefox, EntryFields(zinkGpu = true)).zinkGpu)
        assertNull(f.shortcut(EntryFields(zinkGpu = false)).zinkGpu)
    }

    @Test
    fun oldGpuCheckboxReadsAsAChoice() {
        val cpu = GraphicsChoice.Backend(GraphicsBackend.CPU)
        assertEquals(GraphicsChoice.Backend(GraphicsBackend.LIBHYBRIS_ZINK), EntryForm.of(firefox.copy(zinkGpu = true)).graphics)
        assertEquals(GraphicsChoice.Vulkan, EntryForm.of(firefox.copy(zinkGpu = true), chromium = true).graphics)
        // Unticked meant the Settings driver for Chromium, the default for others.
        assertEquals(cpu, EntryForm.of(firefox.copy(zinkGpu = false), chromium = true, settings = GraphicsBackend.CPU).graphics)
        assertNull(EntryForm.of(firefox.copy(zinkGpu = false)).graphics)
        // A stored choice wins over the old checkbox.
        assertEquals(cpu, EntryForm.of(firefox.copy(graphics = "cpu", zinkGpu = true), chromium = true).graphics)
        assertEquals(GraphicsChoice.Vulkan, EntryForm.of(EntryFields(zinkGpu = true), false, chromium = true).graphics)
        assertNull(EntryForm.of(EntryFields(), false).graphics)
    }

    @Test
    fun keyboardButtonRoundTrips() {
        val f = EntryForm.of(firefox.copy(keyboardButton = "never"))
        assertEquals(KeyboardButtonMode.NEVER, f.keyboardButton)
        assertEquals("never", f.overrides(firefox, EntryFields()).keyboardButton)
        assertEquals("always", f.copy(keyboardButton = KeyboardButtonMode.ALWAYS).shortcut(EntryFields()).keyboardButton)
        // Automatic clears a stored setting.
        assertNull(f.copy(keyboardButton = null).overrides(firefox, EntryFields(keyboardButton = "always")).keyboardButton)
        assertNull(EntryForm.of(EntryFields(keyboardButton = "nonsense"), false).keyboardButton)
        assertEquals(KeyboardButtonMode.ALWAYS, KeyboardButtonMode.defaultFor("org.remmina.Remmina.desktop", false))
        assertNull(KeyboardButtonMode.defaultFor("firefox.desktop", false))
        // The GTK module serves Chromium; it just connects late.
        assertEquals(KeyboardButtonMode.NEVER, KeyboardButtonMode.defaultFor("chromium.desktop", true))
    }

    @Test
    fun graphicsChoiceKeys() {
        assertEquals(GraphicsChoice.Vulkan, GraphicsChoice.fromKeyOrNull("vulkan"))
        assertEquals("vulkan", GraphicsChoice.Vulkan.key)
        assertEquals("cpu", GraphicsChoice.Backend(GraphicsBackend.CPU).key)
        assertNull(GraphicsChoice.fromKeyOrNull(null))
        assertNull(GraphicsChoice.fromKeyOrNull("no-such-backend"))
    }

    @Test
    fun startFullscreenRoundTrips() {
        val e = firefox.copy(fullscreen = "app")
        val f = EntryForm.of(e)
        assertEquals(StartFullscreen.APP, f.fullscreen)
        assertEquals("app", f.overrides(e, EntryFields()).fullscreen)
        assertEquals("bars", f.copy(fullscreen = StartFullscreen.BARS).shortcut(EntryFields()).fullscreen)
        // Off clears a stored value.
        assertNull(f.copy(fullscreen = null).overrides(e, EntryFields(fullscreen = "app")).fullscreen)
        assertEquals(StartFullscreen.BARS, EntryForm.of(EntryFields(fullscreen = "bars"), false).fullscreen)
        assertNull(EntryForm.of(EntryFields(fullscreen = "nonsense"), false).fullscreen)
    }

    @Test
    fun overridesKeepFieldsTheFormDoesNotEdit() {
        val old = EntryFields(comment = "C", hidden = true, extra = mapOf("x" to "1"), graphics = "cpu")
        val o = EntryForm.of(firefox).overrides(firefox, old)
        assertEquals("C", o.comment)
        assertEquals(true, o.hidden)
        assertEquals(mapOf("x" to "1"), o.extra)
        // The form's (unset) graphics pick wins over the stored one.
        assertNull(o.graphics)
    }

    @Test
    fun imageReplacesIconTextAndViceVersa() {
        val f = EntryForm.of(firefox).copy(icon = "", iconFile = "web.png")
        var o = f.overrides(firefox, EntryFields())
        assertEquals("web.png", o.iconFile)
        assertNull(o.icon)
        // A just-stored import takes the new file name.
        o = f.copy(iconFile = null, pendingIcon = IconImport.Result(byteArrayOf(1), "new")).overrides(firefox, EntryFields(), newIcon = "new.png")
        assertEquals("new.png", o.iconFile)
        // A name instead: no file, and only a differing name is an override.
        o = f.copy(iconFile = null, icon = "firefox").overrides(firefox, EntryFields())
        assertNull(o.iconFile)
        assertNull(o.icon)
        assertEquals("other", f.copy(iconFile = null, icon = "other").overrides(firefox, EntryFields()).icon)
    }

    @Test
    fun shortcutStoresTheWholeForm() {
        val f = EntryForm(exec = " htop ", name = "", icon = " utilities-system-monitor ", terminal = true)
        assertEquals(
            EntryFields(exec = "htop", terminal = true, icon = "utilities-system-monitor"),
            f.shortcut(EntryFields()),
        )
        val g = f.copy(name = "Top", icon = "", iconFile = "top.png", env = listOf("A" to "1"), graphics = GraphicsChoice.Backend(GraphicsBackend.LIBHYBRIS))
        assertEquals(
            EntryFields(
                name = "Top", exec = "htop", terminal = true, iconFile = "top.png",
                env = mapOf("A" to "1"), graphics = "libhybris", hidden = true,
            ),
            g.shortcut(EntryFields(hidden = true)),
        )
    }

    @Test
    fun loadsAShortcutWithTerminalDefault() {
        val stored = EntryFields(exec = "htop", iconFile = "top.png", icon = "ignored")
        val f = EntryForm.of(stored, terminalDefault = false)
        assertEquals("htop", f.exec)
        assertEquals("", f.icon)
        assertEquals("top.png", f.iconFile)
        assertEquals(false, f.terminal)
        assertEquals(true, EntryForm.of(EntryFields(), terminalDefault = true).terminal)
        assertEquals(false, EntryForm.of(EntryFields(terminal = false), terminalDefault = true).terminal)
    }

    @Test
    fun badEnvNamesAreInvalidOrRepeated() {
        val f = EntryForm(env = listOf("A" to "1", "1X" to "2", "B" to "3", "B" to "4", "" to "5"))
        assertEquals(setOf("1X", "B", ""), f.badEnvNames())
        assertEquals(emptySet<String>(), EntryForm(env = listOf("A" to "1", "B" to "2")).badEnvNames())
    }

    @Test
    fun packagedTerminalReadsTheScannedValue() {
        assertEquals(false, firefox.packagedTerminal)
        assertEquals(true, firefox.copy(terminal = true).packagedTerminal)
        assertEquals(true, firefox.copy(terminal = false, packaged = mapOf("terminal" to "true")).packagedTerminal)
    }
}
