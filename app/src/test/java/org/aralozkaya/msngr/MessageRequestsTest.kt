package org.aralozkaya.msngr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import org.aralozkaya.msngr.data.AddressBookSnapshot
import org.aralozkaya.msngr.data.Contact
import org.aralozkaya.msngr.data.ContactRequest
import org.aralozkaya.msngr.data.LiveMsnp18Client
import org.aralozkaya.msngr.data.MessageRequest
import org.aralozkaya.msngr.data.MessageRequestStore
import org.aralozkaya.msngr.data.MessengerEvent
import org.aralozkaya.msngr.data.MessengerRepository
import org.aralozkaya.msngr.data.MockMsnp18Client
import org.aralozkaya.msngr.data.MockServerData
import org.aralozkaya.msngr.data.MsnpClient
import org.aralozkaya.msngr.data.SignInRequest
import org.aralozkaya.msngr.data.SsoToken
import org.aralozkaya.msngr.data.StorageProfile
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.notifications.otherUnreadCount
import org.aralozkaya.msngr.protocol.MsnDisplayPicture
import org.aralozkaya.msngr.protocol.Msnp18Protocol
import org.aralozkaya.msngr.protocol.MsnpCommand
import org.aralozkaya.msngr.protocol.MsnpTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class MessageRequestsTest {
    private val owner = "owner@example.test"
    private val stranger = "stranger@example.test"
    private val config = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())

    @Test
    fun messageRequestStorePersistsMarksReadRemovesAndIsolatesAccounts() {
        val persisted = mutableMapOf<String, MutableMap<String, MessageRequest>>()
        fun newStore() = MessageRequestStore(
            loadAccount = { account -> persisted[account]?.toMap().orEmpty() },
            writeRequest = { account, key, request ->
                val map = persisted.getOrPut(account) { mutableMapOf() }
                if (request == null) map.remove(key) else map[key] = request
            },
            clearAccountStorage = { account -> persisted.remove(account) },
        )

        val store = newStore()
        store.selectAccount("acc-1")
        store.recordIncoming("Stranger@Example.Test", "Hello there", 100L)
        store.recordIncoming("stranger@example.test", "Second line", 200L)
        assertEquals(1, store.requests.value.size)
        val stored = store.requests.value.getValue(stranger)
        assertEquals("Stranger@Example.Test", stored.email)
        assertEquals("Second line", stored.lastMessagePreview)
        assertEquals(200L, stored.timestampMillis)
        assertEquals(2, stored.unreadCount)

        store.selectAccount("acc-2")
        assertTrue(store.requests.value.isEmpty())

        val reloaded = newStore()
        reloaded.selectAccount("acc-1")
        assertEquals(stored, reloaded.requests.value.getValue(stranger))

        reloaded.markRead(stranger)
        assertEquals(0, reloaded.requests.value.getValue(stranger).unreadCount)

        reloaded.remove(stranger)
        assertTrue(reloaded.requests.value.isEmpty())
    }

    @Test
    fun repositoryTracksNonContactMessagesAndHydratesOnDirectAdd(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = MockMsnp18Client(signInDelayMillis = 0L, addContactDelayMillis = 0L)
        val repository = MessengerRepository(client, scope, useMockServer = true)
        try {
            repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            client.deliverIncomingMessage(stranger, "Hi from outside your list")

            withTimeout(2_000) {
                repository.messageRequests.first { it.any { req -> req.id == stranger } }
            }
            val request = repository.messageRequests.value.single { it.id == stranger }
            assertEquals(stranger, request.email)
            assertEquals("Hi from outside your list", request.lastMessagePreview)
            assertEquals(1, request.unreadCount)

            // Non-contacts are excluded from regular contact unread counts.
            assertEquals(
                otherUnreadCount(client.contacts.value.filter { it.isForwardListContact }, "selin"),
                otherUnreadCount(client.contacts.value, "selin"),
            )

            repository.markRead(stranger)
            assertEquals(0, repository.messageRequests.value.single().unreadCount)

            repository.addContactFromConversation(stranger).getOrThrow()
            withTimeout(2_000) {
                repository.messageRequests.first { it.isEmpty() }
            }
            val added = repository.contactSnapshot(stranger)!!
            assertTrue(added.isForwardListContact)
            assertEquals("stranger", added.nickname)
            assertEquals(Presence.Online, added.presence)
            assertEquals(Msnp18Protocol.CLIENT_ID, added.clientCapabilities)
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun repositoryAcceptsPendingContactRequestWhenAddingFromConversation(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = MockMsnp18Client(
            signInDelayMillis = 0L,
            contactRequestDelayMillis = 0L,
            requestFixtures = { listOf(ContactRequest(stranger, "Pending/stranger", "Stranger Name")) },
        )
        val repository = MessengerRepository(client, scope, useMockServer = true)
        try {
            repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            client.deliverIncomingMessage(stranger, "Accept me")
            withTimeout(2_000) {
                repository.messageRequests.first { it.any { req -> req.id == stranger } }
            }
            repository.addContactFromConversation(stranger).getOrThrow()
            assertTrue(repository.contactRequests.value.isEmpty())
            assertTrue(repository.messageRequests.value.isEmpty())
            assertTrue(repository.contactSnapshot(stranger)!!.isForwardListContact)
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun repositoryClearsMessageRequestOnBlockOrHistoryErase(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = MockMsnp18Client(signInDelayMillis = 0L)
        val repository = MessengerRepository(client, scope, useMockServer = true)
        try {
            repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            client.deliverIncomingMessage(stranger, "Spam 1")
            client.deliverIncomingMessage("other@example.test", "Spam 2")
            withTimeout(2_000) {
                repository.messageRequests.first { it.size == 2 }
            }
            repository.blockContact(stranger)
            withTimeout(2_000) {
                repository.messageRequests.first { list -> list.none { it.id == stranger } }
            }
            withTimeout(2_000) {
                repository.contacts.first { list ->
                    list.any { it.id.equals(stranger, ignoreCase = true) && it.isBlocked }
                }
            }
            assertTrue(repository.contactSnapshot(stranger)!!.isBlocked)

            repository.clearConversationHistory("other@example.test")
            withTimeout(2_000) {
                repository.messageRequests.first { it.isEmpty() }
            }
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun liveStrangerSwitchboardCreatesNonContactWithoutMetadataThenHydratesOnAdd(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val samplePng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        )
        val encodedPicture = MsnDisplayPicture.create(stranger, samplePng)
            .copy(url = "https://tiles.example.test/stranger.png")
            .toEncodedValue()
        val notification = StrangerNotificationTransport(owner, stranger, encodedPicture)
        val switchboard = StrangerSwitchboardTransport(owner, stranger)
        var pictureRequests = 0
        var snapshot = AddressBookSnapshot(emptyList(), "Owner")
        val client = LiveMsnp18Client(
            scope = scope,
            transport = notification,
            switchboardTransportFactory = { switchboard },
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts-ticket", "storage") },
            fetchAddressBook = { _, _, _ -> snapshot },
            fetchStorageProfile = { _, _ -> StorageProfile(null, null, null, null, null, null) },
            addAddressBookContact = { _, _, email, _, _ ->
                snapshot = snapshot.copy(
                    contacts = listOf(Contact(email, null, email, Presence.Offline)),
                    contactStorageIds = mapOf(email to "cid-stranger"),
                )
                "11111111-2222-3333-4444-555555555555"
            },
            restoreAddressBookContact = { _, _, _ -> },
            fetchDisplayPicture = { _, _ ->
                pictureRequests++
                samplePng
            },
            initialContactPictureRefreshDelayMillis = 60_000L,
        )
        val repository = MessengerRepository(client, scope, useMockServer = false)
        try {
            repository.signIn(SignInRequest(owner, "test", config)).getOrThrow()

            // Incoming RNG from someone outside our contact list.
            notification.deliver(
                MsnpCommand(
                    "RNG",
                    parameters = listOf("4242", "mock-switchboard.example:1864", "CKI", "key", stranger, "Stranger Name"),
                ),
            )
            withTimeout(2_000) {
                while (switchboard.sent.none { it.verb == "ANS" }) delay(10)
            }
            val payload = Msnp18Protocol.textPayload("Hello from outside your list")
            switchboard.deliver(MsnpCommand("MSG", parameters = listOf(stranger, "Stranger Name"), payload = payload))

            withTimeout(2_000) {
                repository.messageRequests.first { it.any { req -> req.id == stranger } }
            }
            val nonContact = client.contacts.value.single { it.id == stranger }
            assertFalse(nonContact.isForwardListContact)
            assertNull(nonContact.nickname)
            assertEquals(Presence.Offline, nonContact.presence)
            assertEquals(0L, nonContact.clientCapabilities)
            assertNull(nonContact.avatarUri)
            assertEquals(0, pictureRequests)

            // Sending a reply over the open switchboard succeeds and does not send OIM UUM.
            repository.sendMessageNow(stranger, "Reply before adding").getOrThrow()
            assertTrue(switchboard.sent.any { it.verb == "MSG" })
            assertTrue(notification.sent.none { it.verb == "UUM" })

            // Adding the contact directly triggers ADL (allow + forward), receives NLN/UBX, and fetches display picture.
            repository.addContactFromConversation(stranger).getOrThrow()
            withTimeout(2_000) {
                while (repository.contactSnapshot(stranger)?.avatarUri == null ||
                    repository.contactSnapshot(stranger)?.statusMessage != "Real status"
                ) {
                    delay(20)
                }
            }
            val hydrated = repository.contactSnapshot(stranger)!!
            assertTrue(hydrated.isForwardListContact)
            assertEquals("Real Stranger", hydrated.nickname)
            assertEquals(Presence.Busy, hydrated.presence)
            assertEquals("Real status", hydrated.statusMessage)
            assertEquals(Msnp18Protocol.CLIENT_ID, hydrated.clientCapabilities)
            assertTrue(pictureRequests > 0)
            assertTrue(repository.messageRequests.value.isEmpty())
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun repositoryBuffersNonContactMessagesDuringSignInAndDiscardsOnFailure(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = MockMsnp18Client(signInDelayMillis = 150L)
        val repository = MessengerRepository(client, scope, useMockServer = true)
        try {
            val signInJob = async {
                repository.signIn(SignInRequest(owner, "mock-only", config))
            }
            delay(50)
            client.deliverIncomingMessage(stranger, "Arrived mid-login")
            signInJob.await().getOrThrow()

            withTimeout(2_000) {
                repository.messageRequests.first { it.any { req -> req.id == stranger } }
            }
            assertEquals("Arrived mid-login", repository.messageRequests.value.single { it.id == stranger }.lastMessagePreview)
            repository.logout()

            val failedSignIn = async {
                repository.signIn(
                    request = SignInRequest("second@example.test", "mock-only", config),
                    isRememberedCurrent = { true },
                    activateRemembered = { false },
                )
            }
            delay(50)
            client.deliverIncomingMessage("late@example.test", "Should be discarded")
            assertTrue(failedSignIn.await().isFailure)

            repository.signIn(SignInRequest("second@example.test", "mock-only", config)).getOrThrow()
            delay(50)
            assertTrue(repository.messageRequests.value.isEmpty())
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun repositoryPreservesReadCheckpointsWhenReplayingBufferedMessageRequests(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = MockMsnp18Client(signInDelayMillis = 150L)
        val repository = MessengerRepository(client, scope, useMockServer = true)
        try {
            val firstSignIn = async {
                repository.signIn(SignInRequest(owner, "mock-only", config))
            }
            delay(40)
            client.deliverIncomingMessage(stranger, "Before read")
            client.deliverRepliedElsewhere(stranger)
            firstSignIn.await().getOrThrow()

            withTimeout(2_000) {
                repository.messageRequests.first { it.any { req -> req.id == stranger } }
            }
            assertEquals(0, repository.messageRequests.value.single { it.id == stranger }.unreadCount)
            repository.logout()

            val secondSignIn = async {
                repository.signIn(SignInRequest("third@example.test", "mock-only", config))
            }
            delay(40)
            client.deliverIncomingMessage(stranger, "First")
            client.deliverRepliedElsewhere(stranger)
            client.deliverIncomingMessage(stranger, "After read")
            secondSignIn.await().getOrThrow()

            withTimeout(2_000) {
                repository.messageRequests.first { it.any { req -> req.id == stranger } }
            }
            val replayed = repository.messageRequests.value.single { it.id == stranger }
            assertEquals(1, replayed.unreadCount)
            assertEquals("After read", replayed.lastMessagePreview)
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun repositoryRetainsConversationIdWhenContactIdDiffersFromEmail(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = MockMsnp18Client(signInDelayMillis = 0L, addContactDelayMillis = 0L)
        val repository = MessengerRepository(client, scope, useMockServer = true)
        try {
            repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            repository.deleteContact("selin", block = false).getOrThrow()
            client.deliverIncomingMessage("selin", "Message after removal")

            withTimeout(2_000) {
                repository.messageRequests.first { it.any { req -> req.id == "selin@msngr.dev" } }
            }
            val request = repository.messageRequests.value.single { it.id == "selin@msngr.dev" }
            assertEquals("selin@msngr.dev", request.email)
            assertEquals("selin@msngr.dev", request.id)
            assertEquals("selin", request.conversationId)
            withTimeout(2_000) {
                repository.conversation(request.conversationId).first { state ->
                    state.messages.any { it.text == "Message after removal" }
                }
            }

            repository.markRead(request.conversationId)
            assertEquals(0, repository.messageRequests.value.single { it.id == "selin@msngr.dev" }.unreadCount)

            repository.addContactFromConversation(request.email).getOrThrow()
            withTimeout(2_000) {
                repository.messageRequests.first { it.none { req -> req.id == "selin@msngr.dev" } }
            }
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun mockReplyCreatedBeforeLogoutIsNotRecordedAfterAccountSwitch(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = MockMsnp18Client(signInDelayMillis = 0L, deleteContactDelayMillis = 0L)
        val repository = MessengerRepository(client, scope, useMockServer = true)
        val reachedPublish = CompletableDeferred<Unit>()
        val releasePublish = CompletableDeferred<Unit>()
        val publishResumed = CompletableDeferred<Unit>()
        try {
            repository.signIn(SignInRequest("alice@example.test", "mock-only", config)).getOrThrow()
            repository.deleteContact("selin", block = false).getOrThrow()

            client.onBeforePublishSessionEvent = {
                withContext(NonCancellable) {
                    reachedPublish.complete(Unit)
                    releasePublish.await()
                    publishResumed.complete(Unit)
                }
            }
            repository.sendMessageNow("selin", "Hello before switch").getOrThrow()
            withTimeout(5_000) { reachedPublish.await() }

            client.onBeforePublishSessionEvent = null
            repository.logout()
            repository.signIn(SignInRequest("bob@example.test", "mock-only", config)).getOrThrow()
            repository.deleteContact("selin", block = false).getOrThrow()

            releasePublish.complete(Unit)
            withTimeout(2_000) { publishResumed.await() }
            delay(50)
            assertTrue(repository.messageRequests.value.isEmpty())

            // Even if an event already emitted for Alice reaches the collector after Bob signs in, it is ignored.
            client.publishEventForTest(
                MessengerEvent.IncomingMessage(
                    contactId = "selin",
                    messageId = 999_999L,
                    account = AccountIdentity.forServer("alice@example.test", config, useMockServer = true),
                ),
            )
            delay(50)
            assertTrue(repository.messageRequests.value.isEmpty())
        } finally {
            releasePublish.complete(Unit)
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun mockReplyDelayedAfterGenerationCheckIsNotRecordedAfterSameAccountReSignIn(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = MockMsnp18Client(signInDelayMillis = 0L, deleteContactDelayMillis = 0L)
        val repository = MessengerRepository(client, scope, useMockServer = true)
        val reachedAfterCheck = CompletableDeferred<Unit>()
        val releaseTryEmit = CompletableDeferred<Unit>()
        val resumed = CompletableDeferred<Unit>()
        try {
            repository.signIn(SignInRequest("alice@example.test", "mock-only", config)).getOrThrow()
            repository.deleteContact("selin", block = false).getOrThrow()

            client.onAfterGenerationCheck = {
                withContext(NonCancellable) {
                    reachedAfterCheck.complete(Unit)
                    releaseTryEmit.await()
                    resumed.complete(Unit)
                }
            }
            repository.sendMessageNow("selin", "Hello before same-account re-sign-in").getOrThrow()
            withTimeout(5_000) { reachedAfterCheck.await() }

            client.onAfterGenerationCheck = null
            repository.logout()
            repository.signIn(SignInRequest("alice@example.test", "mock-only", config)).getOrThrow()
            repository.deleteContact("selin", block = false).getOrThrow()

            releaseTryEmit.complete(Unit)
            withTimeout(2_000) { resumed.await() }
            delay(50)
            assertTrue(repository.messageRequests.value.isEmpty())

            client.deliverIncomingMessage("selin", "Fresh in session 2")
            withTimeout(2_000) {
                repository.messageRequests.first { list ->
                    list.any { it.id == "selin@msngr.dev" && it.lastMessagePreview == "Fresh in session 2" }
                }
            }
        } finally {
            releaseTryEmit.complete(Unit)
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun repositoryPrunesStoredMessageRequestForForwardListContactOnSignIn(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val accountId = AccountIdentity.forServer(owner, config, useMockServer = true).storageId
        val store = MessageRequestStore()
        store.selectAccount(accountId)
        store.recordIncoming(
            email = "selin@msngr.dev",
            preview = "Old request before accepted elsewhere",
            timestampMillis = 1_000L,
            conversationId = "selin",
        )
        store.deselectAccount()

        val client = MockMsnp18Client(signInDelayMillis = 0L, deleteContactDelayMillis = 0L)
        val repository = MessengerRepository(client, scope, useMockServer = true, messageRequestStore = store)
        try {
            repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            assertTrue(repository.messageRequests.value.isEmpty())
            assertTrue(store.requests.value.isEmpty())

            repository.deleteContact("selin", block = false).getOrThrow()
            assertTrue(repository.messageRequests.value.isEmpty())
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun repositoryClearsMessageRequestDirectlyOnAddContactEvenBeforeRosterCollectorRuns(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = MessageRequestStore()
        val baseClient = MockMsnp18Client(
            signInDelayMillis = 0L,
            addContactDelayMillis = 0L,
            deleteContactDelayMillis = 0L,
        )
        val heldContacts = MutableStateFlow<List<Contact>>(emptyList())
        val client = object : MsnpClient by baseClient {
            override val contacts = heldContacts
        }
        val repository = MessengerRepository(client, scope, useMockServer = true, messageRequestStore = store)
        try {
            repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            baseClient.deliverIncomingMessage(stranger, "Message before add")
            withTimeout(2_000) {
                repository.messageRequests.first { it.any { req -> req.id == stranger } }
            }

            repository.addContact(stranger).getOrThrow()
            assertTrue(store.requests.value.isEmpty())
            assertTrue(repository.messageRequests.value.isEmpty())

            repository.deleteContact(stranger, block = false).getOrThrow()
            assertTrue(store.requests.value.isEmpty())
            assertTrue(repository.messageRequests.value.isEmpty())
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test
    fun repositoryPrunesMessageRequestViaRosterCollectorWhenClientAddsContactDirectly(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = MessageRequestStore()
        val client = MockMsnp18Client(
            signInDelayMillis = 0L,
            addContactDelayMillis = 0L,
            deleteContactDelayMillis = 0L,
        )
        val repository = MessengerRepository(client, scope, useMockServer = true, messageRequestStore = store)
        try {
            repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            client.deliverIncomingMessage(stranger, "Message before direct add")
            withTimeout(2_000) {
                repository.messageRequests.first { it.any { req -> req.id == stranger } }
            }

            client.addContact(stranger, "")
            withTimeout(2_000) {
                store.requests.first { it.isEmpty() }
                repository.messageRequests.first { it.isEmpty() }
            }
        } finally {
            repository.logout()
            scope.cancel()
        }
    }

    @Test(timeout = 15_000L)
    fun concurrentSignInAndLogoutWithUnconfinedScopeDoesNotDeadlockOnContactsCollection(): Unit = runBlocking {
        suspend fun assertContactsEmissionDoesNotDeadlockWithLogout(
            scopeDispatcher: CoroutineDispatcher,
            aroundEmit: ((emit: () -> Unit) -> Unit) = { emit -> emit() },
        ) {
            val lockScope = CoroutineScope(SupervisorJob() + scopeDispatcher)
            val baseClient = MockMsnp18Client(signInDelayMillis = 0L)
            val clientLock = Any()
            val clientLockAcquired = CompletableDeferred<Unit>()
            val closeEntered = CompletableDeferred<Unit>()
            val lockHoldingClient = object : MsnpClient by baseClient {
                override val contacts = MutableStateFlow<List<Contact>>(emptyList())

                override fun close() {
                    closeEntered.complete(Unit)
                    synchronized(clientLock) {
                        baseClient.close()
                    }
                }
            }
            val lockStore = MessageRequestStore()
            val lockRepo = MessengerRepository(
                lockHoldingClient,
                lockScope,
                useMockServer = true,
                messageRequestStore = lockStore,
            )
            try {
                lockRepo.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
                withTimeout(2_000) {
                    lockHoldingClient.contacts.subscriptionCount.first { it >= 2 }
                }
                val probeEmail = "probe@example.test"
                baseClient.deliverIncomingMessage(probeEmail, "probe")
                withTimeout(2_000) {
                    lockStore.requests.first { probeEmail in it }
                }
                lockHoldingClient.contacts.value = listOf(
                    Contact(probeEmail, "Probe", probeEmail, Presence.Online, isForwardListContact = true),
                )
                withTimeout(2_000) {
                    lockStore.requests.first { it.isEmpty() }
                }
                withTimeout(5_000) {
                    val emitJob = async(Dispatchers.IO) {
                        aroundEmit {
                            synchronized(clientLock) {
                                clientLockAcquired.complete(Unit)
                                runBlocking { closeEntered.await() }
                                lockHoldingClient.contacts.value = MockServerData.contacts()
                            }
                        }
                    }
                    val logoutJob = async(Dispatchers.Default) {
                        clientLockAcquired.await()
                        lockRepo.logout()
                    }
                    emitJob.await()
                    logoutJob.await()
                }
            } finally {
                lockRepo.logout()
                lockScope.cancel()
            }
        }

        assertContactsEmissionDoesNotDeadlockWithLogout(Dispatchers.Unconfined)

        val threadDependentDispatcher = ThreadDependentInlineDispatcher()
        assertTrue(threadDependentDispatcher.isDispatchNeeded(EmptyCoroutineContext))
        assertContactsEmissionDoesNotDeadlockWithLogout(threadDependentDispatcher) { emit ->
            threadDependentDispatcher.inlineThread = Thread.currentThread()
            try {
                emit()
            } finally {
                threadDependentDispatcher.inlineThread = null
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = MessageRequestStore()
        val client = MockMsnp18Client(signInDelayMillis = 0L, addContactDelayMillis = 0L)
        val repository = MessengerRepository(client, scope, useMockServer = true, messageRequestStore = store)
        try {
            withTimeout(5_000) {
                repeat(20) {
                    val signInJob = async(Dispatchers.IO) {
                        repository.signIn(SignInRequest(owner, "mock-only", config))
                    }
                    val logoutJob = async(Dispatchers.Default) {
                        repository.logout()
                    }
                    signInJob.await()
                    logoutJob.await()
                }
            }

            repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
            client.deliverIncomingMessage(stranger, "Message after unconfined stress")
            withTimeout(2_000) {
                repository.messageRequests.first { it.any { req -> req.id == stranger } }
            }

            client.addContact(stranger, "")
            withTimeout(2_000) {
                store.requests.first { it.isEmpty() }
                repository.messageRequests.first { it.isEmpty() }
            }
        } finally {
            repository.logout()
            scope.cancel()
        }
    }
}

private class ThreadDependentInlineDispatcher : CoroutineDispatcher() {
    @Volatile
    var inlineThread: Thread? = null

    override fun isDispatchNeeded(context: CoroutineContext): Boolean =
        Thread.currentThread() !== inlineThread

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        Dispatchers.Default.dispatch(context, block)
    }
}

private class StrangerNotificationTransport(
    private val owner: String,
    private val stranger: String,
    private val encodedPicture: String,
) : MsnpTransport {
    val sent = CopyOnWriteArrayList<MsnpCommand>()
    private var incoming = Channel<MsnpCommand>(Channel.UNLIMITED)

    override suspend fun connect(host: String, port: Int, timeoutMillis: Int) {
        incoming = Channel(Channel.UNLIMITED)
    }

    override suspend fun send(command: MsnpCommand) {
        sent += command
        val parameters = when (command.verb) {
            "VER" -> listOf("MSNP18", "CVR0")
            "CVR" -> listOf("14.0.8117.0416")
            "USR" -> if (command.parameters.getOrNull(1) == "I") {
                listOf("SSO", "S", "MBI", "nonce")
            } else {
                listOf("OK", owner, "1", "0")
            }
            "ADL", "RML" -> listOf("OK")
            else -> return
        }
        incoming.send(MsnpCommand(command.verb, command.transactionId, parameters))
        if (command.verb == "ADL" && command.payload?.toString(Charsets.UTF_8)?.contains("l=\"2\"") == true) {
            incoming.send(
                MsnpCommand(
                    "NLN",
                    parameters = listOf(
                        "BSY",
                        "1:$stranger",
                        "Real%20Stranger",
                        "${Msnp18Protocol.CLIENT_ID}:${Msnp18Protocol.EXTENDED_CAPABILITIES}",
                        encodedPicture,
                    ),
                ),
            )
            incoming.send(
                MsnpCommand(
                    "UBX",
                    parameters = listOf("1:$stranger"),
                    payload = "<Data><PSM>Real status</PSM></Data>".toByteArray(),
                ),
            )
        }
    }

    fun deliver(command: MsnpCommand) {
        incoming.trySend(command).getOrThrow()
    }

    override suspend fun receive() = incoming.receive()
    override fun setReadTimeout(timeoutMillis: Int) = Unit
    override fun close() {
        incoming.close()
    }
}

private class StrangerSwitchboardTransport(
    private val owner: String,
    private val stranger: String,
) : MsnpTransport {
    val sent = CopyOnWriteArrayList<MsnpCommand>()
    private var incoming = Channel<MsnpCommand>(Channel.UNLIMITED)

    override suspend fun connect(host: String, port: Int, timeoutMillis: Int) {
        incoming = Channel(Channel.UNLIMITED)
    }

    override suspend fun send(command: MsnpCommand) {
        sent += command
        when (command.verb) {
            "ANS" -> {
                incoming.send(MsnpCommand("IRO", command.transactionId, listOf("1", "1", stranger, "Stranger")))
                incoming.send(MsnpCommand("ANS", command.transactionId, listOf("OK")))
            }
            "MSG" -> incoming.send(MsnpCommand("ACK", command.transactionId))
        }
    }

    fun deliver(command: MsnpCommand) {
        incoming.trySend(command).getOrThrow()
    }

    override suspend fun receive() = incoming.receive()
    override fun setReadTimeout(timeoutMillis: Int) = Unit
    override fun close() {
        incoming.close()
    }
}
