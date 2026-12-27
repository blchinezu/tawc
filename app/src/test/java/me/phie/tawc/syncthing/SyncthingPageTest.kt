package me.phie.tawc.syncthing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncthingPageTest {
    @Test
    fun loadsAgainOnlyWhenTheLoginMayBeOver() {
        assertTrue(SyncthingPage.loginMayBeOver(null, 5_000, 600))
        assertFalse(SyncthingPage.loginMayBeOver(5_000, 5_000, 600))
        assertFalse(SyncthingPage.loginMayBeOver(5_000, 604_999, 600))
        assertTrue(SyncthingPage.loginMayBeOver(5_000, 605_000, 600))
    }

    @Test
    fun knowsWhosePageAWindowIs() {
        assertEquals("work", SyncthingPage.installOf("work", "tawc:syncthing"))
        // In another distro's browser.
        assertEquals("work", SyncthingPage.installOf("home", "tawc:syncthing:work"))
        assertNull(SyncthingPage.installOf("home", "tawc:app:syncthing"))
        assertNull(SyncthingPage.installOf("home", "syncthing-ui"))
    }
}
