package org.aralozkaya.msngr

import androidx.compose.runtime.saveable.SaverScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.aralozkaya.msngr.data.AddressBookSnapshot
import org.aralozkaya.msngr.data.AuthoritativeRequestSnapshot
import org.aralozkaya.msngr.data.Contact
import org.aralozkaya.msngr.data.ContactRequest
import org.aralozkaya.msngr.data.DismissedRequestStore
import org.aralozkaya.msngr.data.DismissedRequestsSnapshot
import org.aralozkaya.msngr.data.GroupInvitation
import org.aralozkaya.msngr.data.InMemoryConversationHistoryStore
import org.aralozkaya.msngr.data.LiveMsnp18Client
import org.aralozkaya.msngr.data.MessageRequest
import org.aralozkaya.msngr.data.MessageRequestStore
import org.aralozkaya.msngr.data.MessengerEvent
import org.aralozkaya.msngr.data.MessengerMemberships
import org.aralozkaya.msngr.data.MessengerRepository
import org.aralozkaya.msngr.data.MockMsnp18Client
import org.aralozkaya.msngr.data.MsnpClient
import org.aralozkaya.msngr.data.SignInRequest
import org.aralozkaya.msngr.data.SsoToken
import org.aralozkaya.msngr.data.StorageProfile
import org.aralozkaya.msngr.data.groupInvitationFingerprint
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.protocol.MsnpCommand
import org.aralozkaya.msngr.protocol.MsnpTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.io.StringWriter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlinx.coroutines.channels.Channel

class DismissedRequestsTest {
    private val owner = "owner@example.test"
    private val peer = "peer@example.test"
    private val stranger = "stranger@example.test"
    private val groupGuid = "00000000-0000-0000-0009-123456789abc"
    private val groupId = "$groupGuid@live.com"
    private val config = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())

    @Test
    fun dismissedRequestStoreEnforcesGuardsFingerprintsRetentionAndCleanAccountLifecycle() {
        val persistedContacts = mutableMapOf<String, MutableMap<String, String>>()
        val persistedGroups = mutableMapOf<String, MutableMap<String, String>>()
        fun newStore() = DismissedRequestStore(
            loadAccount = { account ->
                DismissedRequestsSnapshot(
                    contactRequests = persistedContacts[account]?.toMap().orEmpty(),
                    groupInvitations = persistedGroups[account]?.toMap().orEmpty(),
                )
            },
            writeContactRequest = { account, key, membershipId ->
                val map = persistedContacts.getOrPut(account) { mutableMapOf() }
                if (membershipId == null) map.remove(key) else map[key] = membershipId
            },
            writeGroupInvitation = { account, key, fingerprint ->
                val map = persistedGroups.getOrPut(account) { mutableMapOf() }
                if (fingerprint == null) map.remove(key) else map[key] = fingerprint
            },
            clearAccountStorage = { account ->
                persistedContacts.remove(account)
                persistedGroups.remove(account)
            },
        )

        val store = newStore()
        val contactReq = ContactRequest("Peer@Example.Test", "Pending/1")
        val groupInv = GroupInvitation(groupId.uppercase(), "Weekend Plans", "Friend@Example.Test", "Alex", "  Join us!  ")

        // No-account guards.
        assertFalse(store.dismissContactRequest(contactReq))
        assertFalse(store.restoreContactRequest(contactReq))
        assertFalse(store.dismissGroupInvitation(groupInv))
        assertFalse(store.restoreGroupInvitation(groupInv))
        store.reloadSelectedAccount()
        assertEquals(DismissedRequestsSnapshot(), store.state.value)
        assertTrue(persistedContacts.isEmpty() && persistedGroups.isEmpty())

        // Blank-ID guards.
        store.selectAccount("  ACC-1  ")
        assertFalse(store.dismissContactRequest(ContactRequest("   ", "Pending/blank")))
        assertFalse(store.dismissGroupInvitation(GroupInvitation("   ", "Blank group")))

        // Contact request dismiss, membershipId update, and restore matching.
        assertTrue(store.dismissContactRequest(contactReq))
        assertEquals(mapOf(peer to "Pending/1"), store.state.value.contactRequests)
        assertFalse(store.restoreContactRequest(contactReq.copy(membershipId = "Pending/other")))
        assertEquals(mapOf(peer to "Pending/1"), store.state.value.contactRequests)
        assertTrue(store.dismissContactRequest(contactReq.copy(membershipId = "Pending/2")))
        assertEquals(mapOf(peer to "Pending/2"), store.state.value.contactRequests)
        assertTrue(store.restoreContactRequest(contactReq.copy(membershipId = "Pending/2")))
        assertTrue(store.state.value.contactRequests.isEmpty())

        // Group invitation dismiss and fingerprint normalization/mismatch matching.
        assertTrue(store.dismissGroupInvitation(groupInv))
        val expectedFingerprint = groupInvitationFingerprint(groupInv)
        assertEquals(mapOf(groupId to expectedFingerprint), store.state.value.groupInvitations)
        assertFalse(store.restoreGroupInvitation(groupInv.copy(inviterEmail = "other@example.test")))
        assertFalse(store.restoreGroupInvitation(groupInv.copy(message = "Changed message")))
        assertTrue(
            store.restoreGroupInvitation(
                groupInv.copy(inviterEmail = "  friend@example.test  ", message = "Join us!"),
            ),
        )
        assertTrue(store.state.value.groupInvitations.isEmpty())

        // Retain active prunes withdrawn or changed items while keeping matching ones.
        assertTrue(store.dismissContactRequest(contactReq))
        assertTrue(store.dismissContactRequest(ContactRequest("withdrawn@example.test", "Pending/w")))
        assertTrue(store.dismissGroupInvitation(groupInv))
        assertTrue(store.dismissGroupInvitation(GroupInvitation("withdrawn@live.com", "Old group", peer, message = "hi")))
        store.retainActiveContactRequests(
            listOf(
                contactReq,
                ContactRequest("changed@example.test", "Pending/new"),
            ),
        )
        store.retainActiveGroupInvitations(
            listOf(
                groupInv.copy(inviterEmail = "friend@example.test", message = "Join us!"),
                GroupInvitation("other@live.com", "Other", peer, message = "new"),
            ),
        )
        assertEquals(mapOf(peer to "Pending/1"), store.state.value.contactRequests)
        assertEquals(mapOf(groupId to expectedFingerprint), store.state.value.groupInvitations)

        // Deselecting and clearing storage never leaves stale in-memory cache across re-selection.
        store.deselectAccount()
        assertEquals(DismissedRequestsSnapshot(), store.state.value)
        persistedContacts["acc-1"]?.clear()
        store.selectAccount("acc-1")
        assertTrue(store.state.value.contactRequests.isEmpty())
        assertEquals(mapOf(groupId to expectedFingerprint), store.state.value.groupInvitations)

        // External storage update is picked up by reloadSelectedAccount().
        persistedContacts.getOrPut("acc-1") { mutableMapOf() }[peer] = "Pending/reloaded"
        store.reloadSelectedAccount()
        assertEquals(mapOf(peer to "Pending/reloaded"), store.state.value.contactRequests)

        // Clearing a different account preserves the currently selected account; clearing selected resets state.
        persistedContacts.getOrPut("acc-2") { mutableMapOf() }["other@example.test"] = "Pending/acc2"
        store.clearAccount("acc-2")
        assertFalse("acc-2" in persistedContacts)
        assertEquals(mapOf(peer to "Pending/reloaded"), store.state.value.contactRequests)

        store.clearAccount("ACC-1")
        assertEquals(DismissedRequestsSnapshot(), store.state.value)
        assertFalse("acc-1" in persistedContacts)
        assertFalse("acc-1" in persistedGroups)

        // clearAll clears currently selected account only.
        store.selectAccount("acc-2")
        assertTrue(store.dismissContactRequest(contactReq))
        store.clearAll()
        assertEquals(DismissedRequestsSnapshot(), store.state.value)
        assertFalse("acc-2" in persistedContacts)
    }

    @Test
    fun messageRequestStoreRemoveReturnsRemovedItemAndRestoreSkipsNewerIncoming() {
        val persisted = mutableMapOf<String, MutableMap<String, MessageRequest>>()
        val store = MessageRequestStore(
            loadAccount = { account -> persisted[account]?.toMap().orEmpty() },
            writeRequest = { account, key, request ->
                val map = persisted.getOrPut(account) { mutableMapOf() }
                if (request == null) map.remove(key) else map[key] = request
            },
            clearAccountStorage = { account -> persisted.remove(account) },
        )

        val fallbackReq = MessageRequest(stranger, "Hello", 100L, 1, "conv-stranger")
        assertNull(store.remove(stranger))
        assertFalse(store.restore(fallbackReq))

        store.selectAccount("acc-1")
        assertFalse(store.restore(MessageRequest("  ", "Blank", 10L, 1)))

        store.recordIncoming(stranger, "First message", 100L, conversationId = "conv-stranger")
        val removed = store.remove("conv-stranger")
        assertEquals(
            MessageRequest(stranger, "First message", 100L, 1, "conv-stranger"),
            removed,
        )
        assertNull(store.remove(stranger))
        assertTrue(store.requests.value.isEmpty())
        assertTrue(persisted["acc-1"].orEmpty().isEmpty())

        assertTrue(store.restore(removed!!))
        assertEquals(removed, store.requests.value[stranger])
        assertEquals(removed, persisted["acc-1"]?.get(stranger))

        // Remove again, then receive a newer incoming message before Undo: restore must not overwrite.
        val removedBeforeNewer = store.remove(stranger)!!
        store.recordIncoming(stranger, "Newer incoming", 200L, conversationId = "conv-stranger")
        assertFalse(store.restore(removedBeforeNewer))
        val current = store.requests.value.getValue(stranger)
        assertEquals("Newer incoming", current.lastMessagePreview)
        assertEquals(200L, current.timestampMillis)
        assertEquals(1, current.unreadCount)
    }

    @Test
    fun dismissingDropsAllInboxesWithoutServerMutationBlockingOrHistoryLoss(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val contactReq = ContactRequest(peer, "Pending/1", "Peer")
        val groupInv = GroupInvitation(groupId, "Weekend plans", "friend@example.test", "Friend", "Join us")
        val client = MockMsnp18Client(
            signInDelayMillis = 0L,
            contactRequestDelayMillis = 0L,
            requestFixtures = { if (it.equals(owner, true)) listOf(contactReq) else emptyList() },
            groupInvitationFixtures = { if (it.equals(owner, true)) listOf(groupInv) else emptyList() },
        )
        val historyStore = InMemoryConversationHistoryStore()
        val messageStore = MessageRequestStore()
        val dismissedStore = DismissedRequestStore()
        val readNotifications = CopyOnWriteArrayList<String>()
        val repository = MessengerRepository(
            client = client,
            scope = scope,
            historyStore = historyStore,
            onConversationRead = { readNotifications += it },
            useMockServer = true,
            messageRequestStore = messageStore,
            dismissedRequestStore = dismissedStore,
        )
        try {
            // Signed-out dismiss/restore calls are safe no-ops.
            assertFalse(repository.dismissContactRequest(contactReq))
            assertFalse(repository.restoreContactRequest(contactReq))
            assertFalse(repository.dismissGroupInvitation(groupInv))
            assertFalse(repository.restoreGroupInvitation(groupInv))
            assertNull(repository.dismissMessageRequest(stranger))
            assertFalse(repository.restoreMessageRequest(MessageRequest(stranger, "hi", 1L, 1)))

            repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            client.deliverIncomingMessage(stranger, "Hello outside contact list")
            withTimeout(2_000) {
                repository.messageRequests.first { it.any { req -> req.id == stranger } }
            }
            withTimeout(2_000) {
                repository.contactRequestInbox.first { it.requests == listOf(contactReq) }
                repository.groupInvitationInbox.first { it.invitations == listOf(groupInv) }
                repository.messageRequestInbox.first { it.requests.size == 1 }
            }

            // Dismiss contact request: hidden from repository flows/inbox, untouched on client/contacts, notifies banner clear once.
            readNotifications.clear()
            assertTrue(repository.dismissContactRequest(contactReq))
            assertFalse(repository.dismissContactRequest(contactReq))
            assertEquals(listOf(peer), readNotifications.toList())
            assertTrue(repository.contactRequests.value.isEmpty())
            withTimeout(2_000) {
                repository.contactRequestInbox.first { it.requests.isEmpty() }
            }
            assertEquals(listOf(contactReq), client.contactRequests.value)
            assertTrue(repository.contacts.value.none { it.id == peer })

            // Dismiss group invitation: hidden from repository flows/inbox, untouched on client/contacts, notifies banner clear once.
            readNotifications.clear()
            assertTrue(repository.dismissGroupInvitation(groupInv))
            assertFalse(repository.dismissGroupInvitation(groupInv))
            assertEquals(listOf(groupId), readNotifications.toList())
            assertTrue(repository.groupInvitations.value.isEmpty())
            withTimeout(2_000) {
                repository.groupInvitationInbox.first { it.invitations.isEmpty() }
            }
            assertEquals(listOf(groupInv), client.groupInvitations.value)
            assertTrue(repository.contacts.value.none { it.id == groupId })

            // Dismiss message request: clears messageRequest + inbox + triggers onConversationRead, keeps history & non-contact status.
            readNotifications.clear()
            val dismissedMsg = repository.dismissMessageRequest(stranger)
            assertEquals(stranger, dismissedMsg?.id)
            assertTrue(repository.messageRequests.value.isEmpty())
            withTimeout(2_000) {
                repository.messageRequestInbox.first { it.requests.isEmpty() }
            }
            assertEquals(listOf(stranger), readNotifications.toList())
            val storedMessages = withTimeout(2_000) {
                historyStore.messages.first { map ->
                    map[stranger].orEmpty().any { it.text == "Hello outside contact list" }
                }
            }
            assertTrue(storedMessages[stranger].orEmpty().any { it.text == "Hello outside contact list" })
            val nonContact = repository.contacts.value.single { it.id == stranger }
            assertFalse(nonContact.isBlocked)
            assertFalse(nonContact.isForwardListContact)
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun dismissedRequestsPersistAcrossReconnectAndStoreReloadAndIsolateAccounts(): Unit = runBlocking {
        val persistedContacts = mutableMapOf<String, MutableMap<String, String>>()
        val persistedGroups = mutableMapOf<String, MutableMap<String, String>>()
        val persistedMessages = mutableMapOf<String, MutableMap<String, MessageRequest>>()
        fun newDismissedStore() = DismissedRequestStore(
            loadAccount = { account ->
                DismissedRequestsSnapshot(
                    contactRequests = persistedContacts[account]?.toMap().orEmpty(),
                    groupInvitations = persistedGroups[account]?.toMap().orEmpty(),
                )
            },
            writeContactRequest = { account, key, membershipId ->
                val map = persistedContacts.getOrPut(account) { mutableMapOf() }
                if (membershipId == null) map.remove(key) else map[key] = membershipId
            },
            writeGroupInvitation = { account, key, fingerprint ->
                val map = persistedGroups.getOrPut(account) { mutableMapOf() }
                if (fingerprint == null) map.remove(key) else map[key] = fingerprint
            },
            clearAccountStorage = { account ->
                persistedContacts.remove(account)
                persistedGroups.remove(account)
            },
        )
        fun newMessageStore() = MessageRequestStore(
            loadAccount = { account -> persistedMessages[account]?.toMap().orEmpty() },
            writeRequest = { account, key, request ->
                val map = persistedMessages.getOrPut(account) { mutableMapOf() }
                if (request == null) map.remove(key) else map[key] = request
            },
            clearAccountStorage = { account -> persistedMessages.remove(account) },
        )

        val ownerContactReq = ContactRequest(peer, "Pending/1", "Peer")
        val ownerGroupInv = GroupInvitation(groupId, "Weekend plans", "friend@example.test", "Friend", "Join")
        val secondAccount = "second@example.test"

        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client1 = MockMsnp18Client(
            signInDelayMillis = 0L,
            requestFixtures = { listOf(ownerContactReq) },
            groupInvitationFixtures = { listOf(ownerGroupInv) },
        )
        val repo1 = MessengerRepository(
            client = client1,
            scope = scope1,
            useMockServer = true,
            messageRequestStore = newMessageStore(),
            dismissedRequestStore = newDismissedStore(),
        )
        try {
            repo1.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            client1.deliverIncomingMessage(stranger, "Persist me")
            withTimeout(2_000) {
                repo1.messageRequests.first { it.isNotEmpty() }
            }
            assertTrue(repo1.dismissContactRequest(ownerContactReq))
            assertTrue(repo1.dismissGroupInvitation(ownerGroupInv))
            assertEquals(stranger, repo1.dismissMessageRequest(stranger)?.id)

            // Reconnect preserves dismissals.
            repo1.reconnect().getOrThrow()
            assertTrue(repo1.contactRequests.value.isEmpty())
            assertTrue(repo1.groupInvitations.value.isEmpty())
            assertTrue(repo1.messageRequests.value.isEmpty())
            repo1.logout()
        } finally {
            repo1.logout()
            scope1.cancel()
        }

        // Simulated restart with fresh stores and repository.
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client2 = MockMsnp18Client(
            signInDelayMillis = 0L,
            requestFixtures = { listOf(ownerContactReq) },
            groupInvitationFixtures = { listOf(ownerGroupInv) },
        )
        val repo2 = MessengerRepository(
            client = client2,
            scope = scope2,
            useMockServer = true,
            messageRequestStore = newMessageStore(),
            dismissedRequestStore = newDismissedStore(),
        )
        try {
            repo2.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            assertTrue(repo2.contactRequests.value.isEmpty())
            assertTrue(repo2.groupInvitations.value.isEmpty())
            assertTrue(repo2.messageRequests.value.isEmpty())

            // Another account sees its own requests even with matching contact/group IDs.
            repo2.signIn(SignInRequest(secondAccount, "mock-only", config)).getOrThrow()
            assertEquals(listOf(ownerContactReq), repo2.contactRequests.value)
            assertEquals(listOf(ownerGroupInv), repo2.groupInvitations.value)
        } finally {
            repo2.logout()
            scope2.cancel()
        }
    }

    @Test
    fun dismissedRequestsReappearOnChangedIdentityWithdrawalOrNewIncomingActivity(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = DismissLiveTransport()
        val initialReq = ContactRequest(peer, "Pending/1", "Peer")
        val initialInv = GroupInvitation(groupId, "Weekend plans", "friend@example.test", "Friend", "First invite")
        val pendingRef = AtomicReference(listOf(initialReq))
        val invitationsRef = AtomicReference(listOf(initialInv))
        val serverMutations = CopyOnWriteArrayList<String>()

        val client = LiveMsnp18Client(
            scope = scope,
            transport = transport,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            fetchAddressBook = { _, _, _ ->
                AddressBookSnapshot(
                    contacts = emptyList(),
                    circleTicket = "signed",
                    contactRequests = pendingRef.get(),
                    groupInvitations = invitationsRef.get(),
                )
            },
            fetchMessengerMemberships = { _, _, _ ->
                MessengerMemberships(emptyList(), pendingRef.get())
            },
            changeMembership = { _, _, email, role, remove, _ ->
                serverMutations += "membership:$email:$role:$remove"
            },
            respondAddressBookGroupInvitation = { _, _, gid, accept ->
                serverMutations += "group:$gid:$accept"
            },
        )
        val repository = MessengerRepository(client, scope, useMockServer = false)
        try {
            repository.signIn(SignInRequest(owner, "test-only", config)).getOrThrow()
            assertEquals(listOf(initialReq), repository.contactRequests.value)
            assertEquals(listOf(initialInv), repository.groupInvitations.value)

            // Dismiss both and refresh without server changes: both remain hidden, zero server writes.
            val writesBeforeDismiss = transport.sent.size
            assertTrue(repository.dismissContactRequest(initialReq))
            assertTrue(repository.dismissGroupInvitation(initialInv))
            repository.refreshContactRequests().getOrThrow()
            repository.refreshGroupInvitations().getOrThrow()
            assertTrue(repository.contactRequests.value.isEmpty())
            assertTrue(repository.groupInvitations.value.isEmpty())
            assertTrue(serverMutations.isEmpty())
            assertTrue(transport.sent.drop(writesBeforeDismiss).none { it.verb in setOf("ADL", "RML") })

            // New membershipId for contact request and changed fingerprint for group invitation re-appear.
            val updatedReq = initialReq.copy(membershipId = "Pending/2")
            val updatedInv = initialInv.copy(message = "Updated invite")
            pendingRef.set(listOf(updatedReq))
            invitationsRef.set(listOf(updatedInv))
            repository.refreshContactRequests().getOrThrow()
            repository.refreshGroupInvitations().getOrThrow()
            assertEquals(listOf(updatedReq), repository.contactRequests.value)
            assertEquals(listOf(updatedInv), repository.groupInvitations.value)

            // Dismiss, withdraw on server + refresh (prunes dismissal), then re-send even with identical ID/fingerprint.
            assertTrue(repository.dismissContactRequest(updatedReq))
            assertTrue(repository.dismissGroupInvitation(updatedInv))
            pendingRef.set(emptyList())
            invitationsRef.set(emptyList())
            repository.refreshContactRequests().getOrThrow()
            repository.refreshGroupInvitations().getOrThrow()
            assertTrue(repository.contactRequests.value.isEmpty())
            assertTrue(repository.groupInvitations.value.isEmpty())

            pendingRef.set(listOf(updatedReq))
            invitationsRef.set(listOf(updatedInv))
            repository.refreshContactRequests().getOrThrow()
            repository.refreshGroupInvitations().getOrThrow()
            assertEquals(listOf(updatedReq), repository.contactRequests.value)
            assertEquals(listOf(updatedInv), repository.groupInvitations.value)
            assertTrue(serverMutations.isEmpty())
        } finally {
            repository.logout()
            scope.cancel()
        }

        // Message requests re-appear on new incoming message or nudge.
        val msgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val msgClient = MockMsnp18Client(signInDelayMillis = 0L)
        val msgRepo = MessengerRepository(msgClient, msgScope, useMockServer = true)
        try {
            val req = SignInRequest(owner, "mock-only", config)
            msgRepo.signIn(req).getOrThrow()
            msgClient.deliverIncomingMessage(stranger, "First contact")
            withTimeout(2_000) { msgRepo.messageRequests.first { it.size == 1 } }
            assertEquals(stranger, msgRepo.dismissMessageRequest(stranger)?.id)
            assertTrue(msgRepo.messageRequests.value.isEmpty())

            msgClient.deliverIncomingMessage(stranger, "Follow-up message")
            withTimeout(2_000) {
                msgRepo.messageRequests.first { list ->
                    list.any { it.id == stranger && it.lastMessagePreview == "Follow-up message" }
                }
            }
            assertEquals(stranger, msgRepo.dismissMessageRequest(stranger)?.id)
            assertTrue(msgRepo.messageRequests.value.isEmpty())

            val account = AccountIdentity.forServer(owner, config, useMockServer = true)
            msgClient.publishEventForTest(
                MessengerEvent.IncomingNudge(
                    contactId = stranger,
                    account = account,
                    sessionToken = msgRepo.activeClientSessionToken,
                ),
            )
            withTimeout(2_000) {
                msgRepo.messageRequests.first { list -> list.any { it.id == stranger } }
            }
        } finally {
            msgRepo.logout()
            msgScope.cancel()
        }
    }

    @Test
    fun restoreEnforcesActiveMatchingNonContactAndUnblockedGuardsAndDistinctConversationIds(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reqFlow = MutableStateFlow(listOf(ContactRequest(peer, "Pending/1")))
        val invFlow = MutableStateFlow(listOf(GroupInvitation(groupId, "Group", peer, message = "Join")))
        val mock = MockMsnp18Client(signInDelayMillis = 0L, addContactDelayMillis = 0L, deleteContactDelayMillis = 0L)
        val client = object : MsnpClient by mock {
            override val contactRequests = reqFlow
            override val groupInvitations = invFlow
        }
        val readCalls = CopyOnWriteArrayList<String>()
        val repository = MessengerRepository(
            client = client,
            scope = scope,
            onConversationRead = { readCalls += it },
            useMockServer = true,
        )
        try {
            repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()

            // Restore succeeds while matching item is active on client, fails if withdrawn or mismatched.
            val activeReq = reqFlow.value.single()
            assertTrue(repository.dismissContactRequest(activeReq))
            assertTrue(repository.restoreContactRequest(activeReq))
            assertEquals(listOf(activeReq), repository.contactRequests.value)

            assertTrue(repository.dismissContactRequest(activeReq))
            reqFlow.value = listOf(activeReq.copy(membershipId = "Pending/2"))
            assertFalse(repository.restoreContactRequest(activeReq))
            reqFlow.value = emptyList()
            assertFalse(repository.restoreContactRequest(activeReq))

            val activeInv = invFlow.value.single()
            assertTrue(repository.dismissGroupInvitation(activeInv))
            assertTrue(repository.restoreGroupInvitation(activeInv))
            assertEquals(listOf(activeInv), repository.groupInvitations.value)

            assertTrue(repository.dismissGroupInvitation(activeInv))
            invFlow.value = listOf(activeInv.copy(message = "Changed"))
            assertFalse(repository.restoreGroupInvitation(activeInv))
            invFlow.value = emptyList()
            assertFalse(repository.restoreGroupInvitation(activeInv))

            // Distinct conversationId != id ("selin" vs "selin@msngr.dev") notifies onConversationRead with conversationId.
            repository.deleteContact("selin", block = false).getOrThrow()
            mock.deliverIncomingMessage("selin", "Ping from removed selin")
            withTimeout(2_000) {
                repository.messageRequests.first { list -> list.any { it.id == "selin@msngr.dev" } }
            }
            readCalls.clear()
            val removedSelin = repository.dismissMessageRequest("selin@msngr.dev")!!
            assertEquals("selin", removedSelin.conversationId)
            assertEquals(listOf("selin"), readCalls.toList())
            assertTrue(repository.restoreMessageRequest(removedSelin))
            assertEquals(1, repository.messageRequests.value.count { it.id == "selin@msngr.dev" })

            // Blocked guard prevents restoreMessageRequest.
            val blockedMsg = repository.dismissMessageRequest("selin@msngr.dev")!!
            repository.blockContact("selin")
            withTimeout(2_000) {
                repository.contacts.first { list -> list.any { it.id == "selin" && it.isBlocked } }
            }
            assertFalse(repository.restoreMessageRequest(blockedMsg))

            // Forward-list guard prevents restoreMessageRequest.
            mock.deliverIncomingMessage(stranger, "Before add")
            withTimeout(2_000) {
                repository.messageRequests.first { list -> list.any { it.id == stranger } }
            }
            val addedMsg = repository.dismissMessageRequest(stranger)!!
            repository.addContact(stranger).getOrThrow()
            assertFalse(repository.restoreMessageRequest(addedMsg))
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun addContactFromConversationAcceptsDismissedRequestAndResolutionsClearDismissals(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dismissedStore = DismissedRequestStore()
        val contactReq = ContactRequest(stranger, "Pending/stranger", "Stranger")
        val groupInv = GroupInvitation(groupId, "Weekend plans", peer, "Peer", "Join")
        val client = MockMsnp18Client(
            signInDelayMillis = 0L,
            contactRequestDelayMillis = 0L,
            addContactDelayMillis = 0L,
            requestFixtures = { listOf(contactReq) },
            groupInvitationFixtures = { listOf(groupInv) },
        )
        val repository = MessengerRepository(
            client = client,
            scope = scope,
            useMockServer = true,
            dismissedRequestStore = dismissedStore,
        )
        try {
            repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            client.deliverIncomingMessage(stranger, "Hey there")
            withTimeout(2_000) {
                repository.messageRequests.first { it.any { req -> req.id == stranger } }
            }

            // Dismiss contact request, then accept via chat banner (addContactFromConversation).
            assertTrue(repository.dismissContactRequest(contactReq))
            assertTrue(repository.contactRequests.value.isEmpty())
            assertEquals(mapOf(stranger to "Pending/stranger"), dismissedStore.state.value.contactRequests)

            repository.addContactFromConversation(stranger).getOrThrow()
            assertTrue(repository.contactSnapshot(stranger)!!.isForwardListContact)
            assertTrue(repository.messageRequests.value.isEmpty())
            assertTrue(client.contactRequests.value.isEmpty())
            assertTrue(dismissedStore.state.value.contactRequests.isEmpty())

            // Dismiss group invitation, then accept it (clears group dismissal).
            assertTrue(repository.dismissGroupInvitation(groupInv))
            assertEquals(1, dismissedStore.state.value.groupInvitations.size)
            repository.respondToGroupInvitation(groupId, accept = true).getOrThrow()
            assertTrue(dismissedStore.state.value.groupInvitations.isEmpty())
            assertTrue(repository.contactSnapshot(groupId)?.isGroup == true)
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun groupInvitationFingerprintIsNormalizedDistinctAndSafeForXml10SharedPreferences() {
        val base = GroupInvitation(groupId, "Weekend Plans", "Friend@Example.Test", "Alex", "Join us!")
        val normalized = GroupInvitation(groupId, "Weekend Plans", "  friend@example.test  ", "Alex", "  Join us!  ")
        val differentInviter = base.copy(inviterEmail = "other@example.test")
        val differentMessage = base.copy(message = "Updated invite")
        val boundarySwap = GroupInvitation(groupId, "Weekend Plans", "", "Alex", "friend@example.test")
        val controlChars = GroupInvitation(
            groupId = groupId,
            groupName = "Weekend Plans",
            inviterEmail = "Friend@Example.Test",
            inviterName = "Alex",
            message = "Hello\u0000\u0001\u0007\u0008\u000B\u000C\u000E\u001Fworld",
        )

        val baseFp = groupInvitationFingerprint(base)
        assertEquals(baseFp, groupInvitationFingerprint(normalized))
        assertNotEquals(baseFp, groupInvitationFingerprint(differentInviter))
        assertNotEquals(baseFp, groupInvitationFingerprint(differentMessage))
        assertNotEquals(
            groupInvitationFingerprint(GroupInvitation(groupId, "Weekend Plans", "friend@example.test", message = "")),
            groupInvitationFingerprint(boundarySwap),
        )

        val samples = listOf(
            baseFp,
            groupInvitationFingerprint(differentInviter),
            groupInvitationFingerprint(differentMessage),
            groupInvitationFingerprint(boundarySwap),
            groupInvitationFingerprint(controlChars),
            groupInvitationFingerprint(GroupInvitation(groupId, "Empty", null, null, null)),
        )

        fun isValidXml10Char(ch: Char): Boolean {
            val code = ch.code
            return code == 0x9 || code == 0xA || code == 0xD ||
                (code in 0x20..0xD7FF) || (code in 0xE000..0xFFFD)
        }

        samples.forEach { fp ->
            assertTrue("Fingerprint must not be empty", fp.isNotEmpty())
            assertTrue(
                "Fingerprint contains XML-1.0-invalid characters: $fp",
                fp.all(::isValidXml10Char),
            )
            assertFalse(fp.any { it == '\u0000' || it in '\u0001'..'\u0008' || it == '\u000B' || it == '\u000C' || it in '\u000E'..'\u001F' })
        }

        // Round-trip through real XML 1.0 DOM serialization + parsing like SharedPreferencesImpl on disk.
        val docFactory = DocumentBuilderFactory.newInstance()
        val builder = docFactory.newDocumentBuilder()
        val doc = builder.newDocument()
        val mapElem = doc.createElement("map")
        doc.appendChild(mapElem)
        samples.forEachIndexed { index, fp ->
            val stringElem = doc.createElement("string")
            stringElem.setAttribute("name", "group:item-$index")
            stringElem.appendChild(doc.createTextNode(fp))
            mapElem.appendChild(stringElem)
        }
        val writer = StringWriter()
        TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.VERSION, "1.0")
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            transform(DOMSource(doc), StreamResult(writer))
        }
        val xml = writer.toString()
        val parsedDoc = docFactory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        val nodes = parsedDoc.getElementsByTagName("string")
        assertEquals(samples.size, nodes.length)
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i) as Element
            assertEquals("group:item-$i", elem.getAttribute("name"))
            assertEquals(samples[i], elem.textContent)
        }
    }

    @Test
    fun blockContactClearsDismissalOnlyAfterBlockSucceedsAndRespectsSessionGuard(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dismissedStore = DismissedRequestStore()
        val contactReq = ContactRequest(peer, "Pending/1", "Peer")
        val mock = MockMsnp18Client(
            signInDelayMillis = 0L,
            requestFixtures = { listOf(contactReq) },
        )
        val blockStarted = AtomicReference<CompletableDeferred<Unit>?>(null)
        val blockGate = AtomicReference<CompletableDeferred<Result<Unit>>>(CompletableDeferred())
        val client = object : MsnpClient by mock {
            override suspend fun blockContact(contactId: String) {
                blockStarted.get()?.complete(Unit)
                blockGate.get().await().getOrThrow()
            }
        }
        val repository = MessengerRepository(
            client = client,
            scope = scope,
            useMockServer = true,
            dismissedRequestStore = dismissedStore,
        )
        try {
            repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()

            // 1. Failed block keeps the contact request dismissal stored.
            assertTrue(repository.dismissContactRequest(contactReq))
            assertEquals(mapOf(peer to "Pending/1"), dismissedStore.state.value.contactRequests)
            val failStarted = CompletableDeferred<Unit>()
            val failGate = CompletableDeferred<Result<Unit>>()
            blockStarted.set(failStarted)
            blockGate.set(failGate)
            repository.blockContact(peer)
            withTimeout(2_000) { failStarted.await() }
            failGate.complete(Result.failure(IllegalStateException("network failure")))
            delay(100)
            assertEquals(mapOf(peer to "Pending/1"), dismissedStore.state.value.contactRequests)

            // 2. Successful block clears the dismissal.
            val okStarted = CompletableDeferred<Unit>()
            val okGate = CompletableDeferred<Result<Unit>>()
            blockStarted.set(okStarted)
            blockGate.set(okGate)
            repository.blockContact(peer)
            withTimeout(2_000) { okStarted.await() }
            okGate.complete(Result.success(Unit))
            withTimeout(2_000) {
                dismissedStore.state.first { it.contactRequests.isEmpty() }
            }

            // 3. Session change while block is in flight prevents clearing the new session's dismissal.
            assertTrue(repository.dismissContactRequest(contactReq))
            val raceStarted = CompletableDeferred<Unit>()
            val raceGate = CompletableDeferred<Result<Unit>>()
            blockStarted.set(raceStarted)
            blockGate.set(raceGate)
            repository.blockContact(peer)
            withTimeout(2_000) { raceStarted.await() }
            repository.logout()
            repository.signIn(SignInRequest("other@example.test", "mock-only", config)).getOrThrow()
            assertTrue(repository.dismissContactRequest(contactReq))
            raceGate.complete(Result.success(Unit))
            delay(100)
            assertEquals(mapOf(peer to "Pending/1"), dismissedStore.state.value.contactRequests)
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun backgroundRefreshPrunesWithdrawnInvitationAndContactDismissalsButIgnoresFailuresAndSignOut(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = DismissLiveTransport()
        val persistedContacts = mutableMapOf<String, MutableMap<String, String>>()
        val persistedGroups = mutableMapOf<String, MutableMap<String, String>>()
        val dismissedStore = DismissedRequestStore(
            loadAccount = { account ->
                DismissedRequestsSnapshot(
                    contactRequests = persistedContacts[account]?.toMap().orEmpty(),
                    groupInvitations = persistedGroups[account]?.toMap().orEmpty(),
                )
            },
            writeContactRequest = { account, key, membershipId ->
                val map = persistedContacts.getOrPut(account) { mutableMapOf() }
                if (membershipId == null) map.remove(key) else map[key] = membershipId
            },
            writeGroupInvitation = { account, key, fingerprint ->
                val map = persistedGroups.getOrPut(account) { mutableMapOf() }
                if (fingerprint == null) map.remove(key) else map[key] = fingerprint
            },
            clearAccountStorage = { account ->
                persistedContacts.remove(account)
                persistedGroups.remove(account)
            },
        )
        val initialReq = ContactRequest(peer, "Pending/1", "Peer")
        val initialInv = GroupInvitation(groupId, "Weekend plans", "friend@example.test", "Friend", "Join us")
        val pendingRef = AtomicReference(listOf(initialReq))
        val invitationsRef = AtomicReference(listOf(initialInv))
        val failedBlockedLookup = AtomicBoolean(false)
        val failAddressBook = AtomicBoolean(false)
        val fetchCount = AtomicInteger(0)
        val lastFetchCompleted = AtomicReference<CompletableDeferred<Unit>?>(null)

        val client = LiveMsnp18Client(
            scope = scope,
            transport = transport,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            fetchAddressBook = { _, _, _ ->
                fetchCount.incrementAndGet()
                try {
                    if (failAddressBook.get()) error("address book unavailable")
                    AddressBookSnapshot(
                        contacts = emptyList(),
                        circleTicket = "signed",
                        failedBlockedLookup = failedBlockedLookup.get(),
                        contactRequests = pendingRef.get(),
                        groupInvitations = invitationsRef.get(),
                    )
                } finally {
                    lastFetchCompleted.get()?.complete(Unit)
                }
            },
        )
        val repository = MessengerRepository(
            client = client,
            scope = scope,
            useMockServer = false,
            dismissedRequestStore = dismissedStore,
        )
        try {
            repository.signIn(SignInRequest(owner, "test-only", config)).getOrThrow()
            assertTrue(repository.dismissContactRequest(initialReq))
            assertTrue(repository.dismissGroupInvitation(initialInv))
            assertEquals(mapOf(peer to "Pending/1"), dismissedStore.state.value.contactRequests)
            assertEquals(1, dismissedStore.state.value.groupInvitations.size)

            // 1. Failed background fetch must NOT prune dismissals.
            val failedDone = CompletableDeferred<Unit>()
            lastFetchCompleted.set(failedDone)
            failAddressBook.set(true)
            pendingRef.set(emptyList())
            invitationsRef.set(emptyList())
            transport.deliverIncoming(MsnpCommand("ADL", null, emptyList(), payload = "<ml/>".toByteArray(Charsets.UTF_8)))
            withTimeout(5_000) { failedDone.await() }
            delay(100)
            assertEquals(mapOf(peer to "Pending/1"), dismissedStore.state.value.contactRequests)
            assertEquals(1, dismissedStore.state.value.groupInvitations.size)

            // 2. Partial failure (failedBlockedLookup=true) must NOT prune contact request dismissals,
            // while authoritative groupInvitations snapshot still prunes the withdrawn invitation.
            val partialDone = CompletableDeferred<Unit>()
            lastFetchCompleted.set(partialDone)
            failAddressBook.set(false)
            failedBlockedLookup.set(true)
            transport.deliverIncoming(MsnpCommand("ADL", null, emptyList(), payload = "<ml/>".toByteArray(Charsets.UTF_8)))
            withTimeout(5_000) { partialDone.await() }
            withTimeout(5_000) {
                dismissedStore.state.first { it.groupInvitations.isEmpty() }
            }
            assertEquals(mapOf(peer to "Pending/1"), dismissedStore.state.value.contactRequests)

            // 3. Re-invite with identical fingerprint reappears immediately on next background refresh.
            invitationsRef.set(listOf(initialInv))
            val reinviteDone = CompletableDeferred<Unit>()
            lastFetchCompleted.set(reinviteDone)
            failedBlockedLookup.set(false)
            pendingRef.set(emptyList())
            transport.deliverIncoming(MsnpCommand("ADL", null, emptyList(), payload = "<ml/>".toByteArray(Charsets.UTF_8)))
            withTimeout(5_000) { reinviteDone.await() }
            withTimeout(5_000) {
                repository.groupInvitations.first { it == listOf(initialInv) }
                dismissedStore.state.first { it.contactRequests.isEmpty() }
            }

            // 4. Re-sent identical contact request reappears on next background refresh.
            pendingRef.set(listOf(initialReq))
            val rerequestDone = CompletableDeferred<Unit>()
            lastFetchCompleted.set(rerequestDone)
            transport.deliverIncoming(MsnpCommand("ADL", null, emptyList(), payload = "<ml/>".toByteArray(Charsets.UTF_8)))
            withTimeout(5_000) { rerequestDone.await() }
            withTimeout(5_000) {
                repository.contactRequests.first { it == listOf(initialReq) }
            }

            // 5. Logout must NOT prune persisted dismissals.
            assertTrue(repository.dismissContactRequest(initialReq))
            assertTrue(repository.dismissGroupInvitation(initialInv))
            val accountStorageId = AccountIdentity.forServer(owner, config, useMockServer = false).storageId
            assertEquals(mapOf(peer to "Pending/1"), persistedContacts[accountStorageId])
            assertEquals(1, persistedGroups[accountStorageId]?.size)
            repository.logout()
            assertEquals(mapOf(peer to "Pending/1"), persistedContacts[accountStorageId])
            assertEquals(1, persistedGroups[accountStorageId]?.size)
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun stalledBackgroundRefreshFromPreviousAccountDoesNotPruneNewAccountDismissals(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = DismissLiveTransport()
        val persistedContacts = mutableMapOf<String, MutableMap<String, String>>()
        val persistedGroups = mutableMapOf<String, MutableMap<String, String>>()
        val dismissedStore = DismissedRequestStore(
            loadAccount = { account ->
                DismissedRequestsSnapshot(
                    contactRequests = persistedContacts[account]?.toMap().orEmpty(),
                    groupInvitations = persistedGroups[account]?.toMap().orEmpty(),
                )
            },
            writeContactRequest = { account, key, membershipId ->
                val map = persistedContacts.getOrPut(account) { mutableMapOf() }
                if (membershipId == null) map.remove(key) else map[key] = membershipId
            },
            writeGroupInvitation = { account, key, fingerprint ->
                val map = persistedGroups.getOrPut(account) { mutableMapOf() }
                if (fingerprint == null) map.remove(key) else map[key] = fingerprint
            },
            clearAccountStorage = { account ->
                persistedContacts.remove(account)
                persistedGroups.remove(account)
            },
        )
        val accountA = "account-a@example.test"
        val accountB = "account-b@example.test"
        val initialReq = ContactRequest(peer, "Pending/1", "Peer")
        val initialInv = GroupInvitation(groupId, "Weekend plans", "friend@example.test", "Friend", "Join us")
        val gateA = CompletableDeferred<Unit>()
        val fetchAStarted = CompletableDeferred<Unit>()
        val blockNextFetchForA = AtomicBoolean(false)
        val membershipGateA = CompletableDeferred<Unit>()
        val membershipAStarted = CompletableDeferred<Unit>()
        val blockNextMembershipsForA = AtomicBoolean(false)

        val client = LiveMsnp18Client(
            scope = scope,
            transport = transport,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            fetchAddressBook = { _, _, email ->
                if (email.equals(accountA, ignoreCase = true) && blockNextFetchForA.getAndSet(false)) {
                    fetchAStarted.complete(Unit)
                    gateA.await()
                    AddressBookSnapshot(
                        contacts = emptyList(),
                        circleTicket = "signed",
                        contactRequests = emptyList(),
                        groupInvitations = emptyList(),
                    )
                } else {
                    AddressBookSnapshot(
                        contacts = emptyList(),
                        circleTicket = "signed",
                        contactRequests = listOf(initialReq),
                        groupInvitations = listOf(initialInv),
                    )
                }
            },
            fetchMessengerMemberships = { _, _, email ->
                if (email.equals(accountA, ignoreCase = true) && blockNextMembershipsForA.getAndSet(false)) {
                    membershipAStarted.complete(Unit)
                    membershipGateA.await()
                    MessengerMemberships(emptyList(), emptyList())
                } else {
                    MessengerMemberships(emptyList(), listOf(initialReq))
                }
            },
        )
        val repository = MessengerRepository(
            client = client,
            scope = scope,
            useMockServer = false,
            dismissedRequestStore = dismissedStore,
        )
        try {
            // 1. Account A starts refreshGroupInvitations() which stalls in fetchAddressBook.
            repository.signIn(SignInRequest(accountA, "test-only", config)).getOrThrow()
            blockNextFetchForA.set(true)
            val stalledGroupRefresh = async(Dispatchers.Default) {
                runCatching { client.refreshGroupInvitations() }
            }
            withTimeout(5_000) { fetchAStarted.await() }

            // Switch to account B while A's fetch is still in flight; dismiss both on B.
            repository.logout()
            repository.signIn(SignInRequest(accountB, "test-only", config)).getOrThrow()
            assertTrue(repository.dismissContactRequest(initialReq))
            assertTrue(repository.dismissGroupInvitation(initialInv))
            assertEquals(mapOf(peer to "Pending/1"), dismissedStore.state.value.contactRequests)
            assertEquals(1, dismissedStore.state.value.groupInvitations.size)

            // Completing A's stalled group refresh with empty lists must NOT prune B's dismissals.
            gateA.complete(Unit)
            stalledGroupRefresh.await()
            delay(100)
            assertEquals(mapOf(peer to "Pending/1"), dismissedStore.state.value.contactRequests)
            assertEquals(1, dismissedStore.state.value.groupInvitations.size)
            assertTrue(repository.contactRequests.value.isEmpty())
            assertTrue(repository.groupInvitations.value.isEmpty())

            // 2. Account A starts refreshContactRequests() which stalls in fetchMessengerMemberships.
            repository.logout()
            repository.signIn(SignInRequest(accountA, "test-only", config)).getOrThrow()
            blockNextMembershipsForA.set(true)
            val stalledContactRefresh = async(Dispatchers.Default) {
                runCatching { client.refreshContactRequests() }
            }
            withTimeout(5_000) { membershipAStarted.await() }

            repository.logout()
            repository.signIn(SignInRequest(accountB, "test-only", config)).getOrThrow()
            assertEquals(mapOf(peer to "Pending/1"), dismissedStore.state.value.contactRequests)
            assertEquals(1, dismissedStore.state.value.groupInvitations.size)

            membershipGateA.complete(Unit)
            stalledContactRefresh.await()
            delay(100)
            assertEquals(mapOf(peer to "Pending/1"), dismissedStore.state.value.contactRequests)
            assertEquals(1, dismissedStore.state.value.groupInvitations.size)
            assertTrue(repository.contactRequests.value.isEmpty())
            assertTrue(repository.groupInvitations.value.isEmpty())
        } finally {
            gateA.complete(Unit)
            membershipGateA.complete(Unit)
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun pendingRequestDismissalUndoSaverRoundTripsAllVariantsAndRejectsMalformedData() {
        val scope = SaverScope { value -> value is String }
        val saver = PendingRequestDismissalUndoSaver
        val cases = listOf(
            null,
            PendingRequestDismissalUndo.Contact(
                token = 1L,
                accountId = "acc-1",
                request = ContactRequest(peer, "Pending/1", "Peer", "Add me"),
            ),
            PendingRequestDismissalUndo.Contact(
                token = 2L,
                accountId = null,
                request = ContactRequest(peer, "Pending/2", null, null),
            ),
            PendingRequestDismissalUndo.Group(
                token = 3L,
                accountId = "acc-1",
                invitation = GroupInvitation(groupId, "Plans", "friend@example.test", "Alex", "Join us"),
            ),
            PendingRequestDismissalUndo.Group(
                token = 4L,
                accountId = "acc-2",
                invitation = GroupInvitation(groupId, "Minimal", null, null, null),
            ),
            PendingRequestDismissalUndo.Message(
                token = 5L,
                accountId = "acc-1",
                request = MessageRequest(stranger, "Hello", 123456L, 3, "conv-stranger"),
            ),
        )
        cases.forEach { original ->
            val saved = with(saver) { scope.save(original) }
            val restored = saved?.let { saver.restore(it) }
            assertEquals(original, restored)
        }

        // Malformed saved payloads safely restore to null instead of throwing.
        val malformed = listOf<Any>(
            listOf("unknown", "1", "acc"),
            listOf("contact", "not-a-long", "acc", peer, "Pending/1", null, null),
            listOf("contact", "1", "acc", peer),
            listOf("contact", "1", "acc", null, "Pending/1", null, null),
            listOf("group", "1", "acc", groupId, null, null, null, null),
            listOf("message", "1", "acc", stranger, "Hi", "bad-ts", "1", stranger),
            listOf("message", "1", "acc", stranger, "Hi", "100", "bad-count", stranger),
        )
        malformed.forEach { bad ->
            assertNull(saver.restore(bad))
        }
    }

    @Test
    fun remoteSignOutAfterRefreshDoesNotDeleteSavedDismissals(): Unit = runBlocking {
        val contactReq = ContactRequest(peer, "Pending/1", "Peer")
        val groupInv = GroupInvitation(groupId, "Weekend plans", "friend@example.test", "Friend", "Join us")
        val account = AccountIdentity.forServer(owner, config, useMockServer = true)

        // Part A: Authoritative client simulating endRemoteSession clearing raw lists & token before SignedOut is handled.
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val mockA = MockMsnp18Client(signInDelayMillis = 0L, contactRequestDelayMillis = 0L)
        val sessionTokenRef = AtomicReference<Any?>(Any())
        val rawContacts = MutableStateFlow(listOf(contactReq))
        val rawGroups = MutableStateFlow(listOf(groupInv))
        val authContacts = MutableStateFlow<AuthoritativeRequestSnapshot<ContactRequest>?>(
            AuthoritativeRequestSnapshot(listOf(contactReq), 1L, account, sessionTokenRef.get()),
        )
        val authGroups = MutableStateFlow<AuthoritativeRequestSnapshot<GroupInvitation>?>(
            AuthoritativeRequestSnapshot(listOf(groupInv), 1L, account, sessionTokenRef.get()),
        )
        val authClient = object : MsnpClient by mockA {
            override val providesAuthoritativeRequestSnapshots: Boolean get() = true
            override val activeSessionToken: Any? get() = sessionTokenRef.get()
            override val contactRequests = rawContacts
            override val groupInvitations = rawGroups
            override val authoritativeContactRequests = authContacts
            override val authoritativeGroupInvitations = authGroups
            override suspend fun refreshContactRequests() {
                // Simulate endRemoteSession wiping raw lists, authoritative snapshot, and session token.
                authContacts.value = null
                rawContacts.value = emptyList()
                sessionTokenRef.set(null)
            }
            override suspend fun refreshGroupInvitations() {
                authGroups.value = null
                rawGroups.value = emptyList()
                sessionTokenRef.set(null)
            }
        }
        val dismissedStoreA = DismissedRequestStore()
        val repoA = MessengerRepository(
            client = authClient,
            scope = scopeA,
            useMockServer = true,
            dismissedRequestStore = dismissedStoreA,
        )
        try {
            repoA.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            assertTrue(repoA.dismissContactRequest(contactReq))
            assertTrue(repoA.dismissGroupInvitation(groupInv))
            assertEquals(mapOf(peer to "Pending/1"), dismissedStoreA.state.value.contactRequests)
            assertEquals(1, dismissedStoreA.state.value.groupInvitations.size)

            repoA.refreshContactRequests().getOrThrow()
            repoA.refreshGroupInvitations().getOrThrow()

            // Cleared lists from remote sign-out MUST NOT prune saved dismissals.
            assertEquals(mapOf(peer to "Pending/1"), dismissedStoreA.state.value.contactRequests)
            assertEquals(1, dismissedStoreA.state.value.groupInvitations.size)
        } finally {
            repoA.logout()
            scopeA.cancel()
        }

        // Part B: Non-authoritative client fallback still prunes withdrawn requests from raw lists.
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val mockB = MockMsnp18Client(signInDelayMillis = 0L, contactRequestDelayMillis = 0L)
        val rawContactsB = MutableStateFlow(listOf(contactReq))
        val rawGroupsB = MutableStateFlow(listOf(groupInv))
        val fallbackClient = object : MsnpClient by mockB {
            override val providesAuthoritativeRequestSnapshots: Boolean get() = false
            override val contactRequests = rawContactsB
            override val groupInvitations = rawGroupsB
            override suspend fun refreshContactRequests() {
                rawContactsB.value = emptyList()
            }
            override suspend fun refreshGroupInvitations() {
                rawGroupsB.value = emptyList()
            }
        }
        val dismissedStoreB = DismissedRequestStore()
        val repoB = MessengerRepository(
            client = fallbackClient,
            scope = scopeB,
            useMockServer = true,
            dismissedRequestStore = dismissedStoreB,
        )
        try {
            repoB.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            assertTrue(repoB.dismissContactRequest(contactReq))
            assertTrue(repoB.dismissGroupInvitation(groupInv))

            repoB.refreshContactRequests().getOrThrow()
            repoB.refreshGroupInvitations().getOrThrow()

            assertTrue(dismissedStoreB.state.value.contactRequests.isEmpty())
            assertTrue(dismissedStoreB.state.value.groupInvitations.isEmpty())
        } finally {
            repoB.logout()
            scopeB.cancel()
        }
    }
}

private class DismissLiveTransport : MsnpTransport {
    val sent = CopyOnWriteArrayList<MsnpCommand>()
    private var incoming = Channel<MsnpCommand>(Channel.UNLIMITED)

    suspend fun deliverIncoming(command: MsnpCommand) {
        incoming.send(command)
    }

    override suspend fun connect(host: String, port: Int, timeoutMillis: Int) {
        incoming = Channel(Channel.UNLIMITED)
    }

    override suspend fun send(command: MsnpCommand) {
        sent += command
        val params = when (command.verb) {
            "VER" -> listOf("MSNP18")
            "CVR" -> listOf("14.0.8117.0416")
            "USR" -> if (command.parameters.getOrNull(1) == "I") listOf("SSO", "S", "policy", "nonce") else listOf("OK")
            "ADL", "RML" -> listOf("OK")
            else -> null
        }
        if (params != null) incoming.send(MsnpCommand(command.verb, command.transactionId, params))
    }

    override suspend fun receive(): MsnpCommand = incoming.receive()
    override fun setReadTimeout(timeoutMillis: Int) = Unit
    override fun close() {
        incoming.close()
    }
}
