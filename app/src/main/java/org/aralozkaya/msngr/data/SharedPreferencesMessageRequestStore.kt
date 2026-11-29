package org.aralozkaya.msngr.data

import android.content.Context
import android.content.SharedPreferences
import org.aralozkaya.msngr.sha256Hex
import org.json.JSONObject
import java.util.Locale

internal fun persistentMessageRequestStore(context: Context): MessageRequestStore {
    val appContext = context.applicationContext
    val preferences = mutableMapOf<String, SharedPreferences>()
    fun preferencesFor(account: String): SharedPreferences = preferences.getOrPut(account) {
        val key = account.sha256Hex()
        appContext.getSharedPreferences("message_requests_$key", Context.MODE_PRIVATE)
    }
    return MessageRequestStore(
        loadAccount = { account ->
            preferencesFor(account).all.mapNotNull { (key, value) ->
                val raw = value as? String ?: return@mapNotNull null
                val json = runCatching { JSONObject(raw) }.getOrNull() ?: return@mapNotNull null
                val email = json.optString("email").trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val normalizedKey = key.trim().lowercase(Locale.ROOT)
                val conversationId = json.optString("conversationId").trim().ifEmpty { normalizedKey }
                normalizedKey to MessageRequest(
                    email = email,
                    lastMessagePreview = json.optString("preview", ""),
                    timestampMillis = json.optLong("timestamp", 0L),
                    unreadCount = json.optInt("unreadCount", 0).coerceAtLeast(0),
                    conversationId = conversationId,
                )
            }.toMap()
        },
        writeRequest = { account, key, request ->
            preferencesFor(account).edit().apply {
                if (request == null) {
                    remove(key)
                } else {
                    val json = JSONObject()
                        .put("email", request.email)
                        .put("preview", request.lastMessagePreview)
                        .put("timestamp", request.timestampMillis)
                        .put("unreadCount", request.unreadCount)
                        .put("conversationId", request.conversationId)
                    putString(key, json.toString())
                }
            }.apply()
        },
        clearAccountStorage = { account ->
            preferencesFor(account).edit().clear().apply()
        },
    )
}
