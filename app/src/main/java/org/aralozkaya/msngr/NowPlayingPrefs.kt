package org.aralozkaya.msngr

import android.content.Context
import androidx.core.content.edit

internal enum class NowPlayingSourceMode(val storageValue: String) {
    AllApps("all_apps"),
    SelectedAppsOnly("selected_apps_only"),
    ;

    companion object {
        fun fromStorageValue(value: String?): NowPlayingSourceMode? =
            entries.firstOrNull { it.storageValue == value }
    }
}

internal data class NowPlayingSettings(
    val enabled: Boolean = false,
    val sourceMode: NowPlayingSourceMode? = null,
    val selectedPackages: Set<String> = emptySet(),
) {
    /** True when sharing was enabled in an older version before a source mode was chosen. */
    val requiresSourceSetup: Boolean get() = enabled && sourceMode == null

    /** True once the user has explicitly confirmed a source mode on this device. */
    val isConfigured: Boolean get() = sourceMode != null
}

object NowPlayingPrefs {
    private const val PROFILE_PREFS = "msngr_profile"
    private const val KEY_SHARE_NOW_PLAYING = "share_what_im_listening_to"
    private const val KEY_SOURCE_MODE = "share_what_im_listening_to_mode"
    private const val KEY_SELECTED_PACKAGES = "share_what_im_listening_to_packages"

    internal fun read(
        context: Context,
        account: AccountIdentity? = SessionPrefs.preferenceAccount(context),
    ): NowPlayingSettings {
        val target = account ?: return NowPlayingSettings()
        val prefs = AccountPreferences.forAccount(context, PROFILE_PREFS, target)
        val enabled = prefs.getBoolean(KEY_SHARE_NOW_PLAYING, false)
        val mode = NowPlayingSourceMode.fromStorageValue(prefs.getString(KEY_SOURCE_MODE, null))
        val packages = normalizePackageSet(prefs.getStringSet(KEY_SELECTED_PACKAGES, null).orEmpty())
        return NowPlayingSettings(
            enabled = enabled,
            sourceMode = mode,
            selectedPackages = packages,
        )
    }

    internal fun save(
        context: Context,
        settings: NowPlayingSettings,
        account: AccountIdentity? = SessionPrefs.preferenceAccount(context),
    ) {
        val target = account ?: return
        val normalizedPackages = LinkedHashSet(normalizePackageSet(settings.selectedPackages))
        AccountPreferences.forAccount(context, PROFILE_PREFS, target).edit {
            putBoolean(KEY_SHARE_NOW_PLAYING, settings.enabled)
            if (settings.sourceMode != null) {
                putString(KEY_SOURCE_MODE, settings.sourceMode.storageValue)
            } else {
                remove(KEY_SOURCE_MODE)
            }
            putStringSet(KEY_SELECTED_PACKAGES, normalizedPackages)
        }
    }

    fun isEnabled(
        context: Context,
        account: AccountIdentity? = SessionPrefs.preferenceAccount(context),
    ): Boolean = read(context, account).enabled

    fun setEnabled(
        context: Context,
        enabled: Boolean,
        account: AccountIdentity? = SessionPrefs.preferenceAccount(context),
    ) {
        val target = account ?: return
        val current = read(context, target)
        save(context, current.copy(enabled = enabled), target)
    }

    private fun normalizePackageSet(packages: Iterable<String>): Set<String> =
        packages.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()
}
