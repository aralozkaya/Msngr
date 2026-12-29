package org.aralozkaya.msngr.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.aralozkaya.msngr.AccountPreferences
import org.aralozkaya.msngr.sha256Hex
import java.util.Locale

private const val CONTACT_PREFIX = "contact:"
private const val GROUP_PREFIX = "group:"

internal fun persistentDismissedRequestStore(context: Context): DismissedRequestStore {
    val appContext = context.applicationContext
    val preferences = mutableMapOf<String, SharedPreferences>()
    fun preferencesFor(account: String): SharedPreferences = preferences.getOrPut(account) {
        val key = account.sha256Hex()
        appContext.getSharedPreferences(
            "${AccountPreferences.DISMISSED_REQUESTS}_$key",
            Context.MODE_PRIVATE,
        )
    }
    return DismissedRequestStore(
        loadAccount = { account ->
            val contactRequests = mutableMapOf<String, String>()
            val groupInvitations = mutableMapOf<String, String>()
            preferencesFor(account).all.forEach { (prefKey, rawValue) ->
                val value = rawValue as? String ?: return@forEach
                when {
                    prefKey.startsWith(CONTACT_PREFIX) -> {
                        val id = prefKey.removePrefix(CONTACT_PREFIX).trim().lowercase(Locale.ROOT)
                        if (id.isNotEmpty()) contactRequests[id] = value
                    }
                    prefKey.startsWith(GROUP_PREFIX) -> {
                        val id = prefKey.removePrefix(GROUP_PREFIX).trim().lowercase(Locale.ROOT)
                        if (id.isNotEmpty()) groupInvitations[id] = value
                    }
                }
            }
            DismissedRequestsSnapshot(
                contactRequests = contactRequests.toMap(),
                groupInvitations = groupInvitations.toMap(),
            )
        },
        writeContactRequest = { account, key, membershipId ->
            val prefKey = "$CONTACT_PREFIX${key.trim().lowercase(Locale.ROOT)}"
            preferencesFor(account).edit {
                if (membershipId == null) remove(prefKey) else putString(prefKey, membershipId)
            }
        },
        writeGroupInvitation = { account, key, fingerprint ->
            val prefKey = "$GROUP_PREFIX${key.trim().lowercase(Locale.ROOT)}"
            preferencesFor(account).edit {
                if (fingerprint == null) remove(prefKey) else putString(prefKey, fingerprint)
            }
        },
        clearAccountStorage = { account ->
            preferencesFor(account).edit { clear() }
        },
    )
}
