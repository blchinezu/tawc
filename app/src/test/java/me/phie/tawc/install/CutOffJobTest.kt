package me.phie.tawc.install

import me.phie.tawc.install.Installation.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [InstallationService.isCutOff]: which distros are marked failed when TAWC starts. */
class CutOffJobTest {
    private fun distro(state: State) = Installation.fromJson(
        """{"id": "arch", "arch": "arm64-v8a", "state": "${state.name}"}""",
    )

    @Test
    fun aCreationImportOrDeletionOfAnEarlierProcessIsCutOff() {
        // An import is recorded as INSTALLING too.
        for (state in listOf(State.INSTALLING, State.UNINSTALLING)) {
            assertTrue("$state", InstallationService.isCutOff(distro(state), emptySet()))
            assertTrue("$state", InstallationService.isCutOff(distro(state), setOf("debian")))
        }
    }

    /** App installs, migrations, exports and bind changes leave a finished distro READY. */
    @Test
    fun everyOtherStateIsLeftAlone() {
        val others = State.values().toList() - listOf(State.INSTALLING, State.UNINSTALLING)
        assertEquals(setOf(State.READY, State.FAILED, State.CORRUPT), others.toSet())
        for (state in others) {
            assertFalse("$state", InstallationService.isCutOff(distro(state), emptySet()))
        }
        // Records older than the state field are finished distros.
        assertFalse(
            InstallationService.isCutOff(Installation.fromJson("""{"id": "arch", "arch": "arm64-v8a"}"""), emptySet()),
        )
    }

    @Test
    fun aJobOfThisProcessIsNotCutOff() {
        for (state in State.values()) {
            assertFalse("$state", InstallationService.isCutOff(distro(state), setOf("arch")))
        }
    }
}
