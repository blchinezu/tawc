package me.phie.tawc.apk

import me.phie.tawc.R
import org.junit.Assert.assertEquals
import org.junit.Test

class ApkErrorsTest {
    @Test
    fun androidsReasons() {
        assertEquals(R.string.apk_error_signer, ApkErrors.text("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package a.b signatures do not match newer version; ignoring!]"))
        assertEquals(R.string.apk_error_broken, ApkErrors.text("Failure [INSTALL_PARSE_FAILED_NO_CERTIFICATES: Failed to collect certificates]"))
        assertEquals(R.string.apk_failed, ApkErrors.text("Failure [INSTALL_FAILED_SOMETHING_NEW]"))
    }
}
