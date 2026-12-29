package org.aralozkaya.msngr.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.aralozkaya.msngr.sha256Hex
import java.util.Locale

data class DismissedRequestsSnapshot(
    val contactRequests: Map<String, String> = emptyMap(),
    val groupInvitations: Map<String, String> = emptyMap(),
)

internal fun groupInvitationFingerprint(invitation: GroupInvitation): String =
    "${invitation.inviterEmail.orEmpty().trim().lowercase(Locale.ROOT)}\u0000${invitation.message.orEmpty().trim()}".sha256Hex()

/** Persists locally dismissed contact requests and group invitations per authenticated account. */
class DismissedRequestStore(
    private val loadAccount: (String) -> DismissedRequestsSnapshot = { DismissedRequestsSnapshot() },
    private val writeContactRequest: (accountId: String, key: String, membershipId: String?) -> Unit = { _, _, _ -> },
    private val writeGroupInvitation: (accountId: String, key: String, fingerprint: String?) -> Unit = { _, _, _ -> },
    private val clearAccountStorage: (accountId: String) -> Unit = {},
) {
    private var selectedAccount: String? = null
    private val mutableState = MutableStateFlow(DismissedRequestsSnapshot())
    val state = mutableState.asStateFlow()

    @Synchronized
    fun selectAccount(accountId: String) {
        val account = accountId.trim().lowercase(Locale.ROOT)
        if (selectedAccount == account) return
        val loaded = loadAccount(account)
        selectedAccount = account
        mutableState.value = loaded
    }

    @Synchronized
    fun deselectAccount() {
        selectedAccount = null
        mutableState.value = DismissedRequestsSnapshot()
    }

    @Synchronized
    fun clearAll() {
        val account = selectedAccount ?: return
        clearAccount(account)
    }

    @Synchronized
    fun clearAccount(accountId: String) {
        val account = accountId.trim().lowercase(Locale.ROOT)
        if (account.isEmpty()) return
        clearAccountStorage(account)
        if (selectedAccount == account) {
            mutableState.value = DismissedRequestsSnapshot()
        }
    }

    @Synchronized
    fun reloadSelectedAccount() {
        val account = selectedAccount ?: return
        mutableState.value = loadAccount(account)
    }

    @Synchronized
    fun dismissContactRequest(request: ContactRequest): Boolean {
        val account = selectedAccount ?: return false
        val key = request.id.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return false
        val current = mutableState.value
        if (current.contactRequests[key] == request.membershipId) return false
        writeContactRequest(account, key, request.membershipId)
        mutableState.value = current.copy(contactRequests = current.contactRequests + (key to request.membershipId))
        return true
    }

    @Synchronized
    fun restoreContactRequest(request: ContactRequest): Boolean {
        val account = selectedAccount ?: return false
        val key = request.id.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return false
        val current = mutableState.value
        if (current.contactRequests[key] != request.membershipId) return false
        writeContactRequest(account, key, null)
        mutableState.value = current.copy(contactRequests = current.contactRequests - key)
        return true
    }

    @Synchronized
    fun clearContactRequest(contactId: String) {
        val account = selectedAccount ?: return
        val key = contactId.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return
        val current = mutableState.value
        if (key !in current.contactRequests) return
        writeContactRequest(account, key, null)
        mutableState.value = current.copy(contactRequests = current.contactRequests - key)
    }

    @Synchronized
    fun retainActiveContactRequests(active: List<ContactRequest>) {
        val account = selectedAccount ?: return
        val activePairs = active.mapTo(HashSet()) {
            it.id.trim().lowercase(Locale.ROOT) to it.membershipId
        }
        val current = mutableState.value
        val removedKeys = current.contactRequests.filter { (key, membershipId) ->
            (key to membershipId) !in activePairs
        }.keys
        if (removedKeys.isEmpty()) return
        removedKeys.forEach { key -> writeContactRequest(account, key, null) }
        mutableState.value = current.copy(contactRequests = current.contactRequests - removedKeys)
    }

    @Synchronized
    fun dismissGroupInvitation(invitation: GroupInvitation): Boolean {
        val account = selectedAccount ?: return false
        val key = invitation.id.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return false
        val fingerprint = groupInvitationFingerprint(invitation)
        val current = mutableState.value
        if (current.groupInvitations[key] == fingerprint) return false
        writeGroupInvitation(account, key, fingerprint)
        mutableState.value = current.copy(groupInvitations = current.groupInvitations + (key to fingerprint))
        return true
    }

    @Synchronized
    fun restoreGroupInvitation(invitation: GroupInvitation): Boolean {
        val account = selectedAccount ?: return false
        val key = invitation.id.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return false
        val fingerprint = groupInvitationFingerprint(invitation)
        val current = mutableState.value
        if (current.groupInvitations[key] != fingerprint) return false
        writeGroupInvitation(account, key, null)
        mutableState.value = current.copy(groupInvitations = current.groupInvitations - key)
        return true
    }

    @Synchronized
    fun clearGroupInvitation(groupId: String) {
        val account = selectedAccount ?: return
        val key = groupId.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return
        val current = mutableState.value
        if (key !in current.groupInvitations) return
        writeGroupInvitation(account, key, null)
        mutableState.value = current.copy(groupInvitations = current.groupInvitations - key)
    }

    @Synchronized
    fun retainActiveGroupInvitations(active: List<GroupInvitation>) {
        val account = selectedAccount ?: return
        val activePairs = active.mapTo(HashSet()) {
            it.id.trim().lowercase(Locale.ROOT) to groupInvitationFingerprint(it)
        }
        val current = mutableState.value
        val removedKeys = current.groupInvitations.filter { (key, fingerprint) ->
            (key to fingerprint) !in activePairs
        }.keys
        if (removedKeys.isEmpty()) return
        removedKeys.forEach { key -> writeGroupInvitation(account, key, null) }
        mutableState.value = current.copy(groupInvitations = current.groupInvitations - removedKeys)
    }
}
