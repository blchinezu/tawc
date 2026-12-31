package me.phie.tawc.apk

import androidx.annotation.StringRes
import me.phie.tawc.R

/** Android's reasons for not installing an app, for people. */
internal object ApkErrors {
    private val KNOWN = listOf(
        "INSTALL_FAILED_UPDATE_INCOMPATIBLE" to R.string.apk_error_signer,
        "INSTALL_FAILED_SHARED_USER_INCOMPATIBLE" to R.string.apk_error_signer,
        "INSTALL_FAILED_VERSION_DOWNGRADE" to R.string.apk_error_older,
        "INSTALL_FAILED_INSUFFICIENT_STORAGE" to R.string.apk_error_storage,
        "INSTALL_FAILED_NO_MATCHING_ABIS" to R.string.apk_other_processor,
        "INSTALL_FAILED_OLDER_SDK" to R.string.apk_error_android_older,
        "INSTALL_FAILED_DEPRECATED_SDK_VERSION" to R.string.apk_error_android_newer,
        "INSTALL_FAILED_MISSING_SPLIT" to R.string.apk_error_parts,
        "INSTALL_FAILED_VERIFICATION_FAILURE" to R.string.apk_error_google,
        "INSTALL_FAILED_USER_RESTRICTED" to R.string.apk_error_restricted,
        "INSTALL_FAILED_INVALID_APK" to R.string.apk_error_broken,
        "INSTALL_PARSE_FAILED" to R.string.apk_error_broken,
    )

    @StringRes
    fun text(reason: String): Int = KNOWN.firstOrNull { it.first in reason }?.second ?: R.string.apk_failed
}
