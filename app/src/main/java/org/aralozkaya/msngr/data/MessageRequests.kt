package org.aralozkaya.msngr.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class MessageRequest(
    val email: String,
    val lastMessagePreview: String = "",
    val timestampMillis: Long = 0L,
    val unreadCount: Int = 1,
    val conversationId: String = email.trim().lowercase(Locale.ROOT),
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
    fun recordIncoming(
        email: String,
        preview: String,
        timestampMillis: Long,
        conversationId: String = email.trim().lowercase(Locale.ROOT),
    ) {
        val account = selectedAccount ?: return
        val normalizedEmail = email.trim()
        val key = normalizedEmail.lowercase(Locale.ROOT)
        if (key.isEmpty()) return
        val current = mutableRequests.value
        val previous = current[key]
        val resolvedConversationId = conversationId.trim().ifEmpty { previous?.conversationId ?: key }
        val next = MessageRequest(
            email = previous?.email ?: normalizedEmail,
            lastMessagePreview = preview.ifBlank { previous?.lastMessagePreview.orEmpty() },
            timestampMillis = maxOf(previous?.timestampMillis ?: Long.MIN_VALUE, timestampMillis),
            unreadCount = (previous?.unreadCount ?: 0) + 1,
            conversationId = resolvedConversationId,
        )
        writeRequest(account, key, next)
        val updated = current + (key to next)
        accounts[account] = updated
        mutableRequests.value = updated
    }

    private fun findKey(current: Map<String, MessageRequest>, identifier: String): String? {
        val normalized = identifier.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return null
        if (normalized in current) return normalized
        return current.entries.firstOrNull { (_, request) ->
            request.conversationId.equals(normalized, ignoreCase = true)
        }?.key
    }

    @Synchronized
    fun markRead(contactId: String) {
        val account = selectedAccount ?: return
        val key = findKey(mutableRequests.value, contactId) ?: return
        val existing = mutableRequests.value[key] ?: return
        if (existing.unreadCount == 0) return
        val next = existing.copy(unreadCount = 0)
        writeRequest(account, key, next)
        val updated = mutableRequests.value + (key to next)
        accounts[account] = updated
        mutableRequests.value = updated
    }

    @Synchronized
    fun remove(contactId: String): MessageRequest? {
        val account = selectedAccount ?: return null
        val key = findKey(mutableRequests.value, contactId) ?: return null
        val removed = mutableRequests.value[key] ?: return null
        writeRequest(account, key, null)
        val updated = mutableRequests.value - key
        accounts[account] = updated
        mutableRequests.value = updated
        return removed
    }

    @Synchronized
    fun restore(request: MessageRequest): Boolean {
        val account = selectedAccount ?: return false
        val key = request.id
        if (key.isEmpty()) return false
        val current = mutableRequests.value
        if (key in current) return false
        writeRequest(account, key, request)
        val updated = current + (key to request)
        accounts[account] = updated
        mutableRequests.value = updated
        return true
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
