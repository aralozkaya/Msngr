package org.aralozkaya.msngr.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class MessageRequest(
    val email: String,
    val lastMessagePreview: String = "",
    val timestampMillis: Long = 0L,
    val unreadCount: Int = 1,
) {
    val id: String get() = email.trim().lowercase(Locale.ROOT)
}

/** A notification must belong to a successfully authenticated account, including its server. */
data class MessageRequestInbox(
    val accountId: String? = null,
    val requests: List<MessageRequest> = emptyList(),
)

/** Keeps pending message requests from people outside the user's contact list per account. */
class MessageRequestStore(
    private val loadAccount: (String) -> Map<String, MessageRequest> = { emptyMap() },
    private val writeRequest: (accountId: String, key: String, request: MessageRequest?) -> Unit = { _, _, _ -> },
    private val clearAccountStorage: (accountId: String) -> Unit = {},
) {
    private val accounts = mutableMapOf<String, Map<String, MessageRequest>>()
    private var selectedAccount: String? = null
    private val mutableRequests = MutableStateFlow<Map<String, MessageRequest>>(emptyMap())
    val requests = mutableRequests.asStateFlow()

    @Synchronized
    fun selectAccount(accountId: String) {
        val account = accountId.trim().lowercase(Locale.ROOT)
        if (selectedAccount == account) return
        val existing = accounts.getOrPut(account) { loadAccount(account) }
        selectedAccount = account
        mutableRequests.value = existing
    }

    @Synchronized
    fun recordIncoming(email: String, preview: String, timestampMillis: Long) {
        val account = selectedAccount ?: return
        val normalizedEmail = email.trim()
        val key = normalizedEmail.lowercase(Locale.ROOT)
        if (key.isEmpty()) return
        val current = mutableRequests.value
        val previous = current[key]
        val next = MessageRequest(
            email = previous?.email ?: normalizedEmail,
            lastMessagePreview = preview.ifBlank { previous?.lastMessagePreview.orEmpty() },
            timestampMillis = maxOf(previous?.timestampMillis ?: Long.MIN_VALUE, timestampMillis),
            unreadCount = (previous?.unreadCount ?: 0) + 1,
        )
        writeRequest(account, key, next)
        val updated = current + (key to next)
        accounts[account] = updated
        mutableRequests.value = updated
    }

    @Synchronized
    fun markRead(contactId: String) {
        val account = selectedAccount ?: return
        val key = contactId.trim().lowercase(Locale.ROOT)
        val existing = mutableRequests.value[key] ?: return
        if (existing.unreadCount == 0) return
        val next = existing.copy(unreadCount = 0)
        writeRequest(account, key, next)
        val updated = mutableRequests.value + (key to next)
        accounts[account] = updated
        mutableRequests.value = updated
    }

    @Synchronized
    fun remove(contactId: String) {
        val account = selectedAccount ?: return
        val key = contactId.trim().lowercase(Locale.ROOT)
        if (key !in mutableRequests.value) return
        writeRequest(account, key, null)
        val updated = mutableRequests.value - key
        accounts[account] = updated
        mutableRequests.value = updated
    }

    @Synchronized
    fun clearAll() {
        val account = selectedAccount ?: return
        clearAccountStorage(account)
        accounts[account] = emptyMap()
        mutableRequests.value = emptyMap()
    }

    @Synchronized
    fun deselectAccount() {
        selectedAccount = null
        mutableRequests.value = emptyMap()
    }
}
