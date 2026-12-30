package org.aralozkaya.msngr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.aralozkaya.msngr.data.AccountSession
import org.aralozkaya.msngr.data.AddressBookSnapshot
import org.aralozkaya.msngr.data.CachedContactDisplayPicture
import org.aralozkaya.msngr.data.ClearedUserTile
import org.aralozkaya.msngr.data.ContactDisplayPictureCache
import org.aralozkaya.msngr.data.InMemoryConversationHistoryStore
import org.aralozkaya.msngr.data.LiveMsnp18Client
import org.aralozkaya.msngr.data.LocalDisplayPicture
import org.aralozkaya.msngr.data.MessageAuthor
import org.aralozkaya.msngr.protocol.MessageNotSubmittedException
import org.aralozkaya.msngr.data.MessengerEvent
import org.aralozkaya.msngr.data.MessengerRepository
import org.aralozkaya.msngr.data.MsgrClientConfig
import org.aralozkaya.msngr.data.MockServerData
import org.aralozkaya.msngr.data.MsnpP2pSession
import org.aralozkaya.msngr.data.NudgeCooldownException
import org.aralozkaya.msngr.data.NudgeRateLimiter
import org.aralozkaya.msngr.data.SignInRequest
import org.aralozkaya.msngr.data.SsoToken
import org.aralozkaya.msngr.data.recipientFeatures
import org.aralozkaya.msngr.data.StorageProfile
import org.aralozkaya.msngr.data.SwitchboardMimeMessage
import org.aralozkaya.msngr.data.parseSwitchboardMime
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.protocol.DisplayPictureFormat
import org.aralozkaya.msngr.protocol.MsnBase64
import org.aralozkaya.msngr.protocol.MsnCurrentMedia
import org.aralozkaya.msngr.protocol.MsnDisplayPicture
import org.aralozkaya.msngr.protocol.Msnp18Protocol
import org.aralozkaya.msngr.protocol.MsnpCommand
import org.aralozkaya.msngr.protocol.MsnpTransport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LiveMsnp18ClientContractTest {
    @Test fun emotionSoundTextPreservesPaddingAndQueuesOnlyLivePeerSoundsOnce() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val switchboard = ContractSwitchboardTransport(email, contact.email)
        val client = syncClient(notification, switchboard)
        val repository = MessengerRepository(client, scope = CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val sound = org.aralozkaya.msngr.protocol.EmotionSound("012345ABCDEF", "[b]Contract sound[/b]")
        val source = org.aralozkaya.msngr.protocol.MsnEmotionSound.message(sound)
        val style = NativeTextStyle(italic = true, colorRgb = 0x123456)
        try {
            repository.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            repository.updateTextStyle(contact.id, style)
            repository.sendEmotionSound(contact.id, sound).getOrThrow()
            val outgoing = parseSwitchboardMime(switchboard.sent.last { it.verb == "MSG" && it.payload?.toString(Charsets.UTF_8)?.contains("Data{") == true }.payload!!) as SwitchboardMimeMessage.Text
            assertEquals(source, outgoing.value)
            assertEquals(style, outgoing.style)
            val queued = repository.pendingEmotionSounds.value.getValue(contact.id)
            repository.consumePendingEmotionSound(contact.id, queued.id)
            fun deliver(sender: String, body: String) { switchboard.deliver(MsnpCommand("MSG", parameters = listOf(sender, "Name"), payload = Msnp18Protocol.textPayload(body, style))) }
            deliver(contact.email, "\u0004#[b]Contract hello[/b]")
            val incoming = withTimeout(2_000) { repository.pendingEmotionSounds.first { it.isNotEmpty() }.getValue(contact.id) }
            assertEquals("builtin-35", incoming.emotionSound!!.sound.id)
            assertEquals(style, incoming.nativeStyle)
            assertTrue(incoming.autoPlayEmotionSound)
            repository.consumePendingEmotionSound(contact.id, incoming.id)
            deliver(email, "\u0004#[b]Own desktop echo[/b]")
            withTimeout(2_000) { client.messages.first { it[contact.id]?.size == 3 } }
            assertFalse(client.messages.value.getValue(contact.id).last().autoPlayEmotionSound)
            delay(100)
            assertTrue(repository.pendingEmotionSounds.value.isEmpty())
        } finally { repository.logout() }
    }

    @Test fun reservedUploadIsRejectedAndAnotherTransparentPngUsesTheRefreshedPhotoId() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val transparent = java.io.ByteArrayOutputStream().apply {
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(96, 96, java.awt.image.BufferedImage.TYPE_INT_ARGB), "png", this)
        }.toByteArray()
        var reads = 0
        var uploaded: ByteArray? = null
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                if (++reads <= 2) StorageProfile() else StorageProfile(profileResourceId = "profile",
                    photoResourceId = "existing", displayPictureUrl = "https://example.test/photo")
            },
            fetchDisplayPicture = { _, _ -> uploaded ?: mockDisplayPictureBytes() },
            createStorageDisplayPicture = { _, _, _, _ -> error("Photo already exists") },
            updateStorageDisplayPicture = { _, _, id, bytes -> assertEquals("existing", id); uploaded = bytes })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val changes = notification.sent.count { it.verb == "CHG" }
            val result = runCatching { client.changeDisplayPicture(ClearedUserTile.bytes()) }
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
            assertEquals(1, reads)
            assertEquals(changes, notification.sent.count { it.verb == "CHG" })
            client.changeDisplayPicture(transparent)
            assertArrayEquals(transparent, uploaded)
            assertEquals(transparent.sha256Hex(), client.syncedDisplayPictureStorageHash(transparent))
        } finally { client.close() }
    }

    @Test fun clearReadsTheTileAndBothIdsFromOneRefreshedProfile() = runBlocking {
        var reads = 0
        var removed = false
        val client = LiveMsnp18Client(transport = ContractNotificationTransport(email),
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> when (++reads) {
                2 -> StorageProfile(expressionProfileResourceId = "old", displayPictureUrl = "https://example.test/old")
                3 -> StorageProfile(expressionProfileResourceId = "new", photoResourceId = "photo",
                    displayPictureUrl = "https://example.test/new")
                else -> StorageProfile()
            } },
            fetchDisplayPicture = { url, _ ->
                assertEquals("https://example.test/new", url)
                mockDisplayPictureBytes()
            },
            removeStorageDisplayPicture = { _, _, expression, photo ->
                assertEquals("new", expression)
                assertEquals("photo", photo)
                removed = true
            })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.changeDisplayPicture(null)
            assertTrue(removed)
            assertEquals(4, reads)
        } finally { client.close() }
    }

    @Test fun acknowledgedButUnappliedStorageRemovalPreservesTheAdvertisedPicture() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val bytes = mockDisplayPictureBytes()
        var removals = 0
        var replacements = 0
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(profileResourceId = "profile", expressionProfileResourceId = "expression",
                photoResourceId = "photo", displayPictureUrl = "https://example.test/tile") },
            fetchDisplayPicture = { _, _ -> bytes },
            updateStorageDisplayPicture = { _, _, _, _ -> replacements++ },
            removeStorageDisplayPicture = { _, _, _, _ -> removals++ })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val count = notification.sent.count { it.verb == "CHG" }
            assertTrue(runCatching { client.changeDisplayPicture(null) }.isFailure)
            assertEquals(1, removals)
            assertEquals(1, replacements)
            assertEquals(count, notification.sent.count { it.verb == "CHG" })
            assertTrue(client.fetchOwnDisplayPicture().bytes!!.contentEquals(bytes))
        } finally { client.close() }
    }

    @Test fun storageClearSurvivesPollingAndSignInAndAllowsAnotherUpload() = runBlocking {
        for (storage in listOf("storage.example.test", "https://custom.example.test:8443/roaming")) {
            val notification = ContractNotificationTransport(email)
            val original = mockDisplayPictureBytes()
            var remote = original
            var removals = 0
            var updates = 0
            var verificationAttempts = 0
            val request = SignInRequest(email, password, serverConfig.copy(storageServer = storage))
            val client = LiveMsnp18Client(transport = notification,
                authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
                fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
                fetchStorageProfile = { _, _ -> StorageProfile(profileResourceId = "profile",
                    expressionProfileResourceId = "expression", photoResourceId = "photo",
                    displayPictureUrl = "https://example.test/tile") },
                fetchDisplayPicture = { _, _ ->
                    if (updates == 1 && ++verificationAttempts == 1) throw IOException("Transient tile failure")
                    remote.copyOf()
                },
                removeStorageDisplayPicture = { _, _, _, _ -> removals++ },
                updateStorageDisplayPicture = { host, _, id, bytes ->
                    assertEquals(storage, host)
                    assertEquals("photo", id)
                    updates++
                    remote = bytes
                })
            try {
                client.signIn(request).getOrThrow()
                client.changeDisplayPicture(null)
                assertTrue(ClearedUserTile.matches(remote))
                assertEquals(2, verificationAttempts)
                assertEquals("0", notification.sent.last { it.verb == "CHG" }.parameters.last())
                val polled = client.fetchOwnDisplayPicture()
                assertTrue(polled.fetched)
                assertNull(polled.bytes)
                val signedIn = client.signIn(request).getOrThrow()
                assertTrue(signedIn.displayPictureFetched)
                assertNull(signedIn.avatarUri)
                assertEquals("0", notification.sent.last { it.verb == "CHG" }.parameters.last())
                client.changeDisplayPicture(null)
                assertEquals(1, removals)
                assertEquals(1, updates)
                client.changeDisplayPicture(original)
                assertEquals(2, updates)
                assertArrayEquals(original, client.fetchOwnDisplayPicture().bytes)
            } finally { client.close() }
        }
    }

    @Test fun storageDiscoveryOnlyReplacesAnUnconfirmedDefaultEndpoint() = runBlocking {
        val main = "main.example.test"
        val discovered = "https://other.example.test/storage"
        for (hasProfile in listOf(true, false)) {
            val hosts = mutableListOf<String>()
            val client = LiveMsnp18Client(transport = ContractNotificationTransport(email),
                authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
                fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
                fetchClientConfig = { MsgrClientConfig(storageServiceUrl = discovered) },
                fetchStorageProfile = { host, _ ->
                    hosts += host
                    if (!hasProfile && host == main) throw IOException("Storage unavailable here")
                    StorageProfile(profileResourceId = "profile")
                })
            try {
                val config = serverConfig.copy(mainServer = main, storageServer = main)
                client.signIn(SignInRequest(email, password, config)).getOrThrow()
                client.refreshPortal(includeAds = false)
                assertTrue(client.fetchOwnDisplayPicture().fetched)
                assertEquals(listOf(main, if (hasProfile) main else discovered), hosts)
            } finally { client.close() }
        }
    }

    @Test fun removalFallbackDoesNotOverwriteANewPictureAtTheSameResource() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val original = mockDisplayPictureBytes()
        val replacement = original + byteArrayOf(1)
        var remote = original
        var updates = 0
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(expressionProfileResourceId = "expression",
                photoResourceId = "photo", displayPictureUrl = "https://example.test/tile") },
            fetchDisplayPicture = { _, _ -> remote },
            removeStorageDisplayPicture = { _, _, _, _ -> remote = replacement },
            updateStorageDisplayPicture = { _, _, _, _ -> updates++ })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            assertTrue(runCatching { client.changeDisplayPicture(null) }.isFailure)
            assertEquals(0, updates)
            assertArrayEquals(replacement, client.fetchOwnDisplayPicture().bytes)
        } finally { client.close() }
    }

    @Test fun announcementDuringInitialProfileReadStopsClearButAllowsExplicitRetry() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val original = mockDisplayPictureBytes()
        val replacement = original + byteArrayOf(7)
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var reads = 0
        var removes = 0
        var current: ByteArray? = original
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                if (++reads == 2) {
                    started.complete(Unit)
                    resume.await()
                }
                StorageProfile(expressionProfileResourceId = "expression", photoResourceId = "photo",
                    displayPictureUrl = current?.let { "https://example.test/tile" })
            },
            fetchDisplayPicture = { _, _ -> current },
            removeStorageDisplayPicture = { _, _, _, _ -> removes++; current = null })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val clear = async { runCatching { client.changeDisplayPicture(null) } }
            withTimeout(2_000) {
                started.await()
                val received = async(start = CoroutineStart.UNDISPATCHED) {
                    client.events.first { it is MessengerEvent.OwnDisplayPictureChanged }
                }
                notification.deliver(MsnpCommand("NLN", parameters = listOf(
                    "NLN", "1:$email", "You", "0:0", MsnDisplayPicture.create(email, replacement).toEncodedValue())))
                received.await()
            }
            current = replacement
            resume.complete(Unit)
            assertTrue(clear.await().exceptionOrNull() is IllegalStateException)
            assertEquals(0, removes)
            client.changeDisplayPicture(null)
            assertEquals(1, removes)
        } finally {
            resume.complete(Unit)
            client.close()
        }
    }

    @Test fun newAnnouncementDuringFinalTileReadStopsRemovalFallback() =
        checkAnnouncementDuringClear(markerRead = null)

    @Test fun newAnnouncementDuringInitialMarkerReadStopsClear() =
        checkAnnouncementDuringClear(markerRead = 1)

    @Test fun newAnnouncementDuringPostDeleteMarkerReadStopsClear() =
        checkAnnouncementDuringClear(markerRead = 2)

    private fun checkAnnouncementDuringClear(markerRead: Int?) = runBlocking {
        val notification = ContractNotificationTransport(email)
        val original = mockDisplayPictureBytes()
        val replacement = MsnDisplayPicture.create(email, original + byteArrayOf(1))
        var tileReads = 0
        var removals = 0
        var updates = 0
        lateinit var client: LiveMsnp18Client
        client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(expressionProfileResourceId = "expression",
                photoResourceId = "photo", displayPictureUrl = "https://example.test/tile") },
            fetchDisplayPicture = { _, _ ->
                if (tileReads++ == (markerRead ?: 2)) {
                    withTimeout(2_000) {
                        val received = async(start = CoroutineStart.UNDISPATCHED) {
                            client.events.first { it is MessengerEvent.OwnDisplayPictureChanged }
                        }
                        notification.deliver(MsnpCommand("NLN", parameters = listOf(
                            "NLN", "1:$email", "You", "0:0", replacement.toEncodedValue())))
                        received.await()
                    }
                }
                if (markerRead != null && tileReads > markerRead) ClearedUserTile.bytes() else original
            },
            removeStorageDisplayPicture = { _, _, _, _ -> removals++ },
            updateStorageDisplayPicture = { _, _, _, _ -> updates++ })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val changes = notification.sent.count { it.verb == "CHG" }
            assertTrue(runCatching { client.changeDisplayPicture(null) }.exceptionOrNull() is IllegalStateException)
            assertEquals(changes, notification.sent.count { it.verb == "CHG" })
            val expectedRemovals = if (markerRead == 1) 0 else 1
            assertEquals(expectedRemovals, removals)
            if (markerRead != null) {
                client.changeDisplayPicture(null)
                assertEquals(expectedRemovals, removals)
            }
            assertEquals(0, updates)
        } finally { client.close() }
    }

    @Test fun pictureMutationRefreshesThePhotoResourceAfterAnotherEndpointReplacesIt() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val bytes = mockDisplayPictureBytes()
        var resource = "original"
        var target: String? = null
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(profileResourceId = "profile", photoResourceId = resource) },
            updateStorageDisplayPicture = { _, _, id, _ -> target = id })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            resource = "replaced-by-desktop"
            client.changeDisplayPicture(bytes)
            assertEquals(resource, target)
        } finally { client.close() }
    }

    @Test fun ownEndpointRemovalRemainsFetchableWhenRoamingStorageIsUnavailable() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val client = LiveMsnp18Client(scope = scope, transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> throw IOException("storage unavailable") })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val own = client.sessions.value.single().id
            val other = "11111111-1111-1111-1111-111111111111"
            fun publish(source: String) = notification.deliver(MsnpCommand("UBX", parameters = listOf("1:$email"),
                payload = "<Data><PSM>Changed elsewhere</PSM><EndpointData id=\"{$source}\"/><EndpointData id=\"{$own}\"/></Data>".toByteArray()))
            notification.deliver(MsnpCommand("NLN", parameters = listOf("NLN", "1:$email", "You", "0:0", "0")))
            publish(own)
            assertFalse(client.fetchOwnDisplayPicture().fetched)
            publish(other)
            // A source change alone does not inherit the previous endpoint's removal.
            assertFalse(client.fetchOwnDisplayPicture().fetched)
            notification.deliver(MsnpCommand("NLN", parameters = listOf("NLN", "1:$email", "You", "0:0", "0")))
            val removed = client.fetchOwnDisplayPicture()
            assertTrue(removed.fetched)
            assertNull(removed.bytes)
            // Presence publication must retain the PSM received from the other session.
            client.adoptIncomingDisplayPicture(mockDisplayPictureBytes())
            assertTrue(notification.sent.last { it.verb == "UUX" }.payload!!.toString(Charsets.UTF_8)
                .contains("<PSM>Changed elsewhere</PSM>"))
            assertTrue(client.contacts.value.isEmpty())
        } finally { client.close(); scope.coroutineContext[ kotlinx.coroutines.Job ]?.cancel() }
    }

    @Test fun incompleteStorageIsUnknownAndAnOutageStillAllowsAnExplicitSessionPicture() = runBlocking {
        val notification = ContractNotificationTransport(email)
        var available = true
        var complete = true
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                if (!available) throw IOException("storage unavailable")
                StorageProfile(displayPictureStateKnown = complete)
            })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            complete = false
            assertFalse(client.fetchOwnDisplayPicture().fetched)
            val before = notification.sent.count { it.verb == "CHG" }
            available = false
            val bytes = mockDisplayPictureBytes()
            client.changeDisplayPicture(bytes)
            assertTrue(notification.sent.count { it.verb == "CHG" } > before)
            assertTrue(MsnDisplayPicture.parse(notification.sent.last { it.verb == "CHG" }.parameters[2])!!.matches(bytes))
            assertTrue(client.displayPictureStorageIssue.value != null)
        } finally { client.close() }
    }

    private fun syncClient(notification: ContractNotificationTransport, switchboard: ContractSwitchboardTransport,
        blocked: Boolean = false, nudgeLimiter: NudgeRateLimiter = NudgeRateLimiter(),
        winkStore: org.aralozkaya.msngr.data.WinkStore? = null,
        switchboardFactory: () -> MsnpTransport = { switchboard }) = LiveMsnp18Client(
        transport = notification,
        switchboardTransportFactory = switchboardFactory,
        authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
        fetchAddressBook = { _, _, _ -> AddressBookSnapshot(listOf(contact.copy(
            presence = Presence.Online,
            isBlocked = blocked,
            clientCapabilities = if (blocked) 0L else Msnp18Protocol.CLIENT_ID,
            extendedCapabilities = if (blocked) 0L else Msnp18Protocol.EXTENDED_CAPABILITIES.toLong(),
        ))) },
        fetchStorageProfile = { _, _ -> StorageProfile() },
        nudgeLimiter = nudgeLimiter,
        winkStore = winkStore,
    )

    @Test fun retryDownloadsARestoredWinkIntoTheSameMessageWithoutDuplicates() = runBlocking {
        val directory = createTestTempDir("wink-retry")
        val store = org.aralozkaya.msngr.data.WinkStore(directory)
        val bytes = javaClass.getResourceAsStream("/winks/screen-punch.cab")!!.use { it.readBytes() }
        val metadata = MsnDisplayPicture.create(contact.email, bytes, 8)
        val notification = ContractNotificationTransport(email)
        val switchboard = ContractSwitchboardTransport(email, contact.email).apply {
            remoteWink = LocalDisplayPicture(metadata, bytes)
        }
        val client = syncClient(notification, switchboard, winkStore = store)
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val restored = org.aralozkaya.msngr.data.ChatMessage(42, contact.id, MessageAuthor.Contact,
                "Wink", 123, wink = org.aralozkaya.msngr.protocol.WinkReference(metadata, "Screen Punch"),
                winkTransferError = "Wink download was interrupted.")
            val retries = (1..5).map { async(Dispatchers.Default) { client.retryMessage(restored) } }
            retries.forEach { it.await().getOrThrow() }
            val received = withTimeout(5_000) {
                client.messages.first { it[contact.id]?.singleOrNull()?.autoPlayWink == true }
                    .getValue(contact.id).single()
            }
            assertEquals(restored.copy(winkTransferError = null, autoPlayWink = true), received)
            val account = AccountIdentity.forServer(email, serverConfig, false).storageId
            assertArrayEquals(bytes, store.bytes(account, metadata))
            fun winkRequests() = switchboard.sent.count {
                it.payload?.toString(Charsets.UTF_8)?.contains("INVITE MSNMSGR:") == true
            }
            val requestsBefore = winkRequests()
            assertEquals(1, requestsBefore)
            client.retryMessage(restored).getOrThrow()
            assertEquals(listOf(received), client.messages.value.getValue(contact.id))
            assertEquals(requestsBefore, winkRequests())
        } finally { client.close(); directory.deleteRecursively() }
    }

    @Test fun retryAfterJoinTimeoutKeepsNotificationSessionAndUsesFreshSwitchboard() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val stalled = ContractSwitchboardTransport(email, contact.email).apply { timeoutJoining = true }
        val ready = ContractSwitchboardTransport(email, contact.email)
        val client = syncClient(notification, stalled) { if (stalled.closed.isCompleted) ready else stalled }
        val events = CopyOnWriteArrayList<MessengerEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.events.collect { events += it } }
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val failed = org.aralozkaya.msngr.data.ChatMessage(42, contact.id, MessageAuthor.Me,
                "retry me", 123, deliveryError = "Read timed out")
            assertTrue(client.retryMessage(failed).exceptionOrNull() is MessageNotSubmittedException)
            yield()
            assertTrue(events.none { it is MessengerEvent.ConnectionLost })
            assertEquals(failed.copy(deliveryError = "The contact did not join the chat in time. Try again later."),
                client.messages.value.getValue(contact.id).single())
            assertTrue(stalled.closed.isCompleted)
            assertTrue(stalled.sent.none { it.verb == "MSG" })
            assertTrue(notification.sent.none { it.verb == "UUM" })
            client.retryMessage(failed).getOrThrow()
            assertEquals(failed.copy(deliveryError = null), client.messages.value.getValue(contact.id).single())
            assertEquals(1, ready.sent.count { it.verb == "MSG" && it.parameters.firstOrNull() == "A" })
        } finally { collector.cancel(); client.close() }
    }

    @Test fun delayedLossCannotInterruptANewConnectionsPendingChat() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val closing = CompletableDeferred<Unit>()
        val resume = java.util.concurrent.CountDownLatch(1)
        val old = ContractSwitchboardTransport(email, contact.email).apply {
            stallJoining = true
            afterClose = {
                closing.complete(Unit)
                check(resume.await(10, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        val fresh = ContractSwitchboardTransport(email, contact.email).apply { stallJoining = true }
        val client = syncClient(notification, old) { if (old.closed.isCompleted) fresh else old }
        val events = CopyOnWriteArrayList<MessengerEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.events.collect { events += it } }
        val request = SignInRequest(email, password, serverConfig)
        suspend fun waitForInvite(board: ContractSwitchboardTransport) = withTimeout(2_000) {
            while (board.sent.none { it.verb == "CAL" && it.parameters.first() == contact.email }) yield()
        }
        try {
            client.signIn(request).getOrThrow()
            val first = async { client.sendMessageWithResult(contact.id, "first") }
            waitForInvite(old)
            notification.failNextChg()
            val loss = async(Dispatchers.IO) { client.changePresence(Presence.Away) }
            withTimeout(2_000) { closing.await() }
            assertTrue(first.await().isFailure)
            client.signIn(request).getOrThrow()
            val second = async { client.sendMessageWithResult(contact.id, "second") }
            waitForInvite(fresh)
            resume.countDown()
            loss.await()
            yield()
            assertTrue(events.none { it is MessengerEvent.ConnectionLost })
            assertFalse(fresh.closed.isCompleted)
            fresh.deliver(MsnpCommand("JOI", parameters = listOf(contact.email, "NLN", "0:0")))
            withTimeout(2_000) { second.await().getOrThrow() }
        } finally { resume.countDown(); collector.cancel(); client.close() }
    }

    @Test fun staleNotificationRequestQueuedAcrossReconnectDoesNotWriteToNewConnection() = runBlocking {
        val notification = ContractNotificationTransport(email)
        var holdNextChg = false
        val chgStarted = CompletableDeferred<Unit>()
        val chgGate = CompletableDeferred<Unit>()
        val gatedTransport = object : MsnpTransport by notification {
            override suspend fun send(command: MsnpCommand) {
                if (holdNextChg && command.verb == "CHG") {
                    holdNextChg = false
                    chgStarted.complete(Unit)
                    chgGate.await()
                }
                notification.send(command)
            }
        }
        val switchboard = ContractSwitchboardTransport(email, contact.email)
        val client = LiveMsnp18Client(
            transport = gatedTransport,
            switchboardTransportFactory = { switchboard },
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(listOf(contact.copy(
                presence = Presence.Online,
                clientCapabilities = Msnp18Protocol.CLIENT_ID,
                extendedCapabilities = Msnp18Protocol.EXTENDED_CAPABILITIES.toLong(),
            ))) },
            fetchStorageProfile = { _, _ -> StorageProfile() },
        )
        val events = CopyOnWriteArrayList<MessengerEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.events.collect { events += it } }
        val request = SignInRequest(email, password, serverConfig)
        try {
            client.signIn(request).getOrThrow()
            holdNextChg = true
            val presenceChange = async(start = CoroutineStart.UNDISPATCHED) { client.changePresence(Presence.Away) }
            withTimeout(2_000) { chgStarted.await() }
            val staleSend = async(start = CoroutineStart.UNDISPATCHED) {
                client.sendMessageWithResult(contact.id, "stale")
            }
            val reconnect = async(start = CoroutineStart.UNDISPATCHED) { client.signIn(request) }
            yield()
            chgGate.complete(Unit)
            presenceChange.await()
            assertTrue(staleSend.await().isFailure)
            assertTrue(notification.sent.none { it.verb == "XFR" })
            reconnect.await().getOrThrow()
            assertTrue(events.none { it is MessengerEvent.ConnectionLost })
            notification.failNextChg()
            runCatching { client.changePresence(Presence.Busy) }
            yield()
            assertTrue(events.any { it is MessengerEvent.ConnectionLost })
        } finally {
            chgGate.complete(Unit)
            collector.cancel()
            client.close()
        }
    }

    @Test fun notificationLossInterruptsQueuedChatHandshakeBeforeReconnect() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val stalled = ContractSwitchboardTransport(email, contact.email).apply { stallJoining = true }
        val repository = MessengerRepository(syncClient(notification, stalled))
        try {
            repository.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            repository.sendMessage(contact.id, "waiting for join")
            withTimeout(2_000) {
                while (stalled.sent.none { it.verb == "CAL" && it.parameters.first() == contact.email }) yield()
            }
            notification.disconnect(IOException("Broken pipe"))
            withTimeout(5_000) {
                stalled.closed.await()
                while (notification.sent.count { it.verb == "VER" } < 2) yield()
                repository.connectionIssue.first { it == null }
            }
            assertTrue(stalled.sent.none { it.verb == "MSG" })
            assertTrue(notification.sent.none { it.verb == "UUM" })
        } finally { repository.retire() }
    }

    @Test fun notificationLossAbortingPendingOutgoingChatPreservesHealthyIncomingBoard() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val outgoing = ContractSwitchboardTransport(email, contact.email).apply { stallJoining = true }
        val incoming = ContractSwitchboardTransport(email, contact.email)
        val created = java.util.concurrent.atomic.AtomicInteger(0)
        val client = syncClient(notification, outgoing) {
            if (created.getAndIncrement() == 0) outgoing else incoming
        }
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val pendingSend = async { client.sendMessageWithResult(contact.id, "pending") }
            withTimeout(2_000) {
                while (outgoing.sent.none { it.verb == "CAL" && it.parameters.first() == contact.email }) yield()
            }
            notification.deliver(
                MsnpCommand(
                    "RNG",
                    parameters = listOf("7777", "mock-switchboard.example:1864", "CKI", "incoming-key", contact.email, contact.email),
                ),
            )
            withTimeout(2_000) {
                while (incoming.sent.none { it.verb == "ANS" }) yield()
            }
            assertFalse(incoming.closed.isCompleted)
            notification.failNextChg()
            runCatching { client.changePresence(Presence.Away) }
            withTimeout(2_000) {
                outgoing.closed.await()
                assertTrue(pendingSend.await().isFailure)
            }
            assertFalse("Healthy incoming board must survive aborted pending outgoing chat", incoming.closed.isCompleted)
        } finally { client.close() }
    }

    @Test fun failedSwitchboardSetupMarksTheReplyAsSafeToRetry() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val switchboard = ContractSwitchboardTransport(email, contact.email).apply { rejectInvitations = true }
        val client = syncClient(notification, switchboard)
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val result = client.sendMessageWithResult(contact.id, "retry after reconnecting")
            assertTrue(result.exceptionOrNull() is MessageNotSubmittedException)
            assertTrue(switchboard.sent.none { it.verb == "MSG" })
        } finally { client.close() }
    }

    @Test fun nudgeCooldownProtectsConcurrentSendsWithoutDisconnecting() = runBlocking {
        var time = 0L
        val notification = ContractNotificationTransport(email)
        val switchboard = ContractSwitchboardTransport(email, contact.email)
        val client = syncClient(notification, switchboard, nudgeLimiter = NudgeRateLimiter { time })
        val events = CopyOnWriteArrayList<MessengerEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.events.collect { events += it } }
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val gate = CompletableDeferred<Unit>()
            switchboard.nudgeDeliveryGate = gate
            val first = async { client.sendNudgeWithResult(contact.id) }
            withTimeout(2_000) { while (switchboard.sent.none { it.payload?.contentEquals(Msnp18Protocol.nudgePayload()) == true }) yield() }
            time = 30_000 // A slow pending write must still exclude concurrent actions.
            assertTrue(client.sendNudgeWithResult(contact.email.uppercase()).exceptionOrNull() is NudgeCooldownException)
            assertTrue(client.messages.value[contact.id].isNullOrEmpty())
            gate.complete(Unit)
            first.await().getOrThrow()
            time += 10_999
            assertTrue(client.sendNudgeWithResult(contact.id).exceptionOrNull() is NudgeCooldownException)
            assertEquals(1, client.messages.value.getValue(contact.id).size)
            assertFalse(switchboard.closed.isCompleted)
            assertTrue(events.none { it is MessengerEvent.ConnectionLost })
            time++
            client.sendNudgeWithResult(contact.id).getOrThrow()
            assertEquals(2, switchboard.sent.count { it.payload?.contentEquals(Msnp18Protocol.nudgePayload()) == true })
            assertEquals(2, client.messages.value.getValue(contact.id).size)
        } finally { collector.cancel(); client.close() }
    }

    @Test fun cancellingAPendingNudgeReleasesItsReservationWithoutDiscardingTheConversation() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val switchboard = ContractSwitchboardTransport(email, contact.email)
        val client = syncClient(notification, switchboard)
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            switchboard.nudgeDeliveryGate = CompletableDeferred()
            val sending = async { client.sendNudgeWithResult(contact.id) }
            withTimeout(2_000) { while (switchboard.sent.none { it.payload?.contentEquals(Msnp18Protocol.nudgePayload()) == true }) yield() }
            sending.cancel()
            sending.join()
            assertTrue(client.nudgeCooldowns.value.isEmpty())
            assertFalse(switchboard.closed.isCompleted)
            assertTrue(client.messages.value[contact.id].isNullOrEmpty())
            switchboard.nudgeDeliveryGate = null
            client.sendNudgeWithResult(contact.id).getOrThrow()
            assertEquals(1, client.messages.value.getValue(contact.id).size)
        } finally { client.close() }
    }

    @Test fun incomingPrivateNudgeFloodKeepsEveryChatEntryButOnlyEligibleAlertEvents() = runBlocking {
        var time = 0L
        val notification = ContractNotificationTransport(email)
        val switchboard = ContractSwitchboardTransport(email, contact.email)
        val client = syncClient(notification, switchboard, nudgeLimiter = NudgeRateLimiter { time })
        val history = InMemoryConversationHistoryStore()
        val repository = MessengerRepository(client, historyStore = history)
        val events = CopyOnWriteArrayList<MessengerEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.events.collect { events += it } }
        try {
            repository.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.sendMessageWithResult(contact.id, "Open conversation").getOrThrow()
            var size = 1
            suspend fun deliver(sender: String, payload: ByteArray = Msnp18Protocol.nudgePayload()) {
                switchboard.deliver(MsnpCommand("MSG", parameters = listOf(sender, "Name"), payload = payload))
                size++
                withTimeout(2_000) { client.messages.first { it[contact.id]?.size == size } }
            }
            deliver(contact.email)
            repeat(24) {
                time += 10_999
                deliver("1:${contact.email.uppercase()};{rotating-endpoint-$it}")
            }
            // Text does not reset the receiver's allowance, and is still delivered normally.
            deliver(contact.email, Msnp18Protocol.textPayload("Text during flood"))
            deliver(contact.email)
            time += 11_000
            deliver(contact.email)
            deliver(email) // Own endpoint echo is history and outgoing cooldown only.
            assertTrue(client.sendNudgeWithResult(contact.id).exceptionOrNull() is NudgeCooldownException)
            deliver(contact.email, Msnp18Protocol.textPayload("End marker"))
            val marker = client.messages.value.getValue(contact.id).last().id
            withTimeout(2_000) { while (events.none { it == MessengerEvent.IncomingMessage(contact.id, marker) }) yield() }
            withTimeout(2_000) { history.messages.first { it[contact.id]?.size == size } }
            assertEquals(28, history.messages.value.getValue(contact.id).count { it.isNudge })
            assertEquals(2, events.count { it is MessengerEvent.IncomingNudge })
            assertEquals(2, events.count { it is MessengerEvent.IncomingMessage })
            assertEquals(1, client.contacts.value.single().unreadCount)
            assertFalse(switchboard.closed.isCompleted)
        } finally { collector.cancel(); repository.logout() }
    }

    @Test fun desktopRepliesOnAnExistingChatAreOwnMessagesAndPersistWithoutIncomingAlerts() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val switchboard = ContractSwitchboardTransport(email, contact.email)
        val client = syncClient(notification, switchboard)
        val history = InMemoryConversationHistoryStore()
        val repository = MessengerRepository(client, historyStore = history)
        val events = CopyOnWriteArrayList<MessengerEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.events.collect { events += it } }
        val style = NativeTextStyle(bold = true, colorRgb = 0x123456)
        try {
            repository.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.sendMessageWithResult(contact.id, "Phone message").getOrThrow()
            fun deliver(sender: String, payload: ByteArray) = switchboard.deliver(MsnpCommand("MSG",
                parameters = listOf(sender, "Name", payload.size.toString()), payload = payload))
            deliver("1:${email.uppercase()};{desktop-endpoint}", Msnp18Protocol.typingPayload(email))
            deliver("1:${email.uppercase()};{desktop-endpoint}", Msnp18Protocol.textPayload("Desktop reply", style))
            deliver(email, Msnp18Protocol.nudgePayload())
            deliver(contact.email, Msnp18Protocol.textPayload("Contact reply"))
            val messages = withTimeout(2_000) {
                history.messages.first { it[contact.id]?.size == 4 }.getValue(contact.id)
            }
            withTimeout(1_000) { while (events.none { it is MessengerEvent.IncomingMessage }) yield() }
            assertEquals(listOf(MessageAuthor.Me, MessageAuthor.Me, MessageAuthor.System, MessageAuthor.Contact),
                messages.map { it.author })
            assertEquals(style, messages[1].nativeStyle)
            assertEquals("You sent a nudge.", messages[2].text)
            assertTrue(messages[2].isNudge)
            assertEquals(1, client.contacts.value.single().unreadCount)
            assertFalse(client.typing.value[contact.id] == true)
            assertEquals(
                listOf(
                    MessengerEvent.ConversationRepliedElsewhere(contact.id),
                    MessengerEvent.ConversationRepliedElsewhere(contact.id),
                    MessengerEvent.IncomingMessage(contact.id, messages.last().id),
                ),
                events.toList(),
            )
        } finally { collector.cancel(); repository.logout() }
    }

    @Test fun desktopReplyClearsUnreadBadgeNotificationAndPendingEffects() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val switchboard = ContractSwitchboardTransport(email, contact.email)
        val client = syncClient(notification, switchboard)
        val dismissed = CopyOnWriteArrayList<String>()
        val repository = MessengerRepository(
            client = client,
            onConversationRead = { dismissed += it },
        )
        try {
            repository.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.sendMessageWithResult(contact.id, "Opening chat").getOrThrow()
            fun deliver(sender: String, payload: ByteArray) = switchboard.deliver(
                MsnpCommand("MSG", parameters = listOf(sender, "Name", payload.size.toString()), payload = payload),
            )
            deliver(contact.email, Msnp18Protocol.textPayload("Are you there?"))
            deliver(contact.email, Msnp18Protocol.nudgePayload())
            withTimeout(2_000) { client.contacts.first { it.single().unreadCount == 2 } }
            repository.markUnread(contact.id)
            withTimeout(2_000) { repository.pendingNudgeShakes.first { contact.id in it } }
            assertTrue(dismissed.isEmpty())

            // Sibling typing alone must not clear unread state or dismiss notifications.
            deliver("1:${email.uppercase()};{desktop-endpoint}", Msnp18Protocol.typingPayload(email))
            delay(100)
            assertEquals(2, client.contacts.value.single().unreadCount)
            assertTrue(client.contacts.value.single().isMarkedUnread)
            assertTrue(dismissed.isEmpty())

            // Sibling text reply marks the conversation read and dismisses notifications.
            deliver("1:${email.uppercase()};{desktop-endpoint}", Msnp18Protocol.textPayload("Yes, on PC!"))
            withTimeout(2_000) { client.contacts.first { !it.single().isUnread } }
            withTimeout(2_000) { repository.pendingNudgeShakes.first { contact.id !in it } }
            withTimeout(2_000) { while (dismissed.size < 1) yield() }
            assertEquals(0, client.contacts.value.single().unreadCount)
            assertFalse(client.contacts.value.single().isMarkedUnread)
            assertEquals(listOf(contact.id), dismissed.toList())

            // Another incoming message followed by a desktop nudge also clears unread state.
            deliver(contact.email, Msnp18Protocol.textPayload("Still there?"))
            withTimeout(2_000) { client.contacts.first { it.single().unreadCount == 1 } }
            deliver("1:${email.uppercase()};{desktop-endpoint}", Msnp18Protocol.nudgePayload())
            withTimeout(2_000) { client.contacts.first { !it.single().isUnread } }
            withTimeout(2_000) { while (dismissed.size < 2) yield() }
            assertEquals(listOf(contact.id, contact.id), dismissed.toList())
        } finally { repository.logout() }
    }

    @Test fun desktopInitiatedChatResolvesItsContactFromRosterOrLaterJoinAndCanBeReused() = runBlocking {
        for (contactAlreadyJoined in listOf(true, false)) {
            val notification = ContractNotificationTransport(email)
            val switchboard = ContractSwitchboardTransport(email, contact.email,
                initialParticipants = listOf("1:$email;{desktop-endpoint}") +
                    if (contactAlreadyJoined) listOf("1:${contact.email};{contact-endpoint}") else emptyList())
            val client = syncClient(notification, switchboard)
            val events = CopyOnWriteArrayList<MessengerEvent>()
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.events.collect { events += it } }
            try {
                client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
                notification.deliver(MsnpCommand("RNG", parameters = listOf("4242",
                    "mock-switchboard.example:1864", "CKI", "key", "1:${email.uppercase()};{desktop-endpoint}", "Owner")))
                withTimeout(1_000) { while (switchboard.sent.none { it.verb == "ANS" }) yield() }
                val payload = Msnp18Protocol.textPayload("Desktop started this chat")
                switchboard.deliver(MsnpCommand("MSG", parameters = listOf(email, "Owner"), payload = payload))
                if (!contactAlreadyJoined) switchboard.deliver(MsnpCommand("JOI",
                    parameters = listOf("1:${contact.email};{contact-endpoint}", "Contact", "0:0")))
                val own = withTimeout(1_000) {
                    client.messages.first { it[contact.id]?.size == 1 }.getValue(contact.id).single()
                }
                assertEquals(MessageAuthor.Me, own.author)
                assertEquals("Desktop started this chat", own.text)
                assertEquals(setOf(contact.id), client.messages.value.keys)
                assertEquals(listOf(contact.id), client.contacts.value.map { it.id })
                assertEquals(0, client.contacts.value.single().unreadCount)
                client.sendMessageWithResult(contact.id, "Phone reply on the same chat").getOrThrow()
                assertTrue(notification.sent.none { it.verb == "XFR" })
                assertEquals(1, switchboard.sent.count { it.verb == "ANS" })
                assertTrue(switchboard.sent.none { it.verb == "CAL" || it.verb == "USR" })
                val reply = Msnp18Protocol.textPayload("Contact reply")
                switchboard.deliver(MsnpCommand("MSG", parameters = listOf(contact.email, "Contact"), payload = reply))
                val messages = withTimeout(1_000) {
                    client.messages.first { it[contact.id]?.size == 3 }.getValue(contact.id)
                }
                withTimeout(1_000) { while (events.none { it is MessengerEvent.IncomingMessage }) yield() }
                assertEquals(listOf(MessageAuthor.Me, MessageAuthor.Me, MessageAuthor.Contact), messages.map { it.author })
                assertEquals(
                    listOf(
                        MessengerEvent.ConversationRepliedElsewhere(contact.id),
                        MessengerEvent.IncomingMessage(contact.id, messages.last().id),
                    ),
                    events.toList(),
                )
            } finally { collector.cancel(); client.close() }
        }
    }

    @Test fun desktopInitiatedChatCannotBypassAContactsBlock() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val switchboard = ContractSwitchboardTransport(email, contact.email)
        val client = syncClient(notification, switchboard, blocked = true)
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            notification.deliver(MsnpCommand("RNG", parameters = listOf("4242",
                "mock-switchboard.example:1864", "CKI", "key", email, "Owner")))
            withTimeout(1_000) { switchboard.closed.await() }
            assertTrue(client.messages.value.isEmpty())
            assertEquals(0, client.contacts.value.single().unreadCount)
        } finally { client.close() }
    }

    @Test fun ownPictureRefreshFetchesCurrentStorageBytesWithoutUploadingAndCanAdoptTheIncomingObject() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val original = mockDisplayPictureBytes()
        val incoming = requireNotNull(javaClass.getResourceAsStream("/animated-profile/two-frame.gif")).use { it.readBytes() }
        val remote = AtomicReference(original)
        var downloads = 0
        var uploads = 0
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { host, ticket ->
                assertEquals(serverConfig.storageServer, host)
                assertEquals("storage", ticket)
                StorageProfile(profileResourceId = "profile", expressionProfileResourceId = "expression",
                    photoResourceId = "photo", displayPictureUrl = "https://example.test/current.gif")
            },
            fetchDisplayPicture = { _, _ -> downloads++; remote.get().copyOf() },
            updateStorageDisplayPicture = { _, _, _, _ -> uploads++ })
        try {
            val signedIn = client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            assertTrue(signedIn.displayPictureFetched)
            remote.set(incoming)
            val fetched = client.fetchOwnDisplayPicture()
            assertTrue(fetched.fetched)
            assertArrayEquals(incoming, fetched.bytes)
            assertEquals(2, downloads)
            assertEquals(0, uploads)
            client.adoptIncomingDisplayPicture(fetched.bytes)
            assertEquals(0, uploads)
            assertTrue(requireNotNull(MsnDisplayPicture.parse(notification.sent.last { it.verb == "CHG" }.parameters[2])).matches(incoming))
        } finally { client.close() }
    }

    @Test fun keepingLocalAfterRemoteChangeUploadsEvenWhenTheAdvertisedLocalObjectHasNotChanged() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val original = mockDisplayPictureBytes()
        val remote = AtomicReference(original)
        var uploads = 0
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(profileResourceId = "profile", photoResourceId = "photo",
                displayPictureUrl = "https://example.test/current.png") },
            fetchDisplayPicture = { _, _ -> remote.get().copyOf() },
            updateStorageDisplayPicture = { _, _, _, bytes -> uploads++; remote.set(bytes.copyOf()) })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            remote.set(original + byteArrayOf(1, 2, 3))
            assertTrue(client.fetchOwnDisplayPicture().fetched)
            client.changeDisplayPicture(original)
            assertEquals(1, uploads)
            assertArrayEquals(original, remote.get())
        } finally { client.close() }
    }

    @Test fun reencodingStorageConfirmsStoredHashAdvertisesOriginalAndSkipsDuplicateUploadOnRetry() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val original = mockDisplayPictureBytes()
        val reencoded = original + byteArrayOf(0x42, 0x43)
        val remote = AtomicReference<ByteArray?>(null)
        var uploads = 0
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(profileResourceId = "profile", photoResourceId = "photo",
                displayPictureUrl = remote.get()?.let { "https://example.test/current.png" }) },
            fetchDisplayPicture = { _, _ -> remote.get()?.copyOf() },
            updateStorageDisplayPicture = { _, _, _, _ -> uploads++; remote.set(reencoded.copyOf()) },
            matchesUploadedDisplayPicture = { _, stored -> stored.contentEquals(reencoded) })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            notification.failNextChg()
            assertTrue(runCatching { client.changeDisplayPicture(original) }.isFailure)
            assertEquals(1, uploads)
            assertEquals(reencoded.sha256Hex(), client.syncedDisplayPictureStorageHash(original))

            client.changeDisplayPicture(original)
            assertEquals(1, uploads)
            assertEquals(reencoded.sha256Hex(), client.syncedDisplayPictureStorageHash(original))
            val advertised = MsnDisplayPicture.parse(notification.sent.last { it.verb == "CHG" }.parameters[2])
            assertTrue(requireNotNull(advertised).matches(original))
        } finally { client.close() }
    }

    @Test fun flatteningStorageOnGifUploadConfirmsStaticHashWhileAdvertisingAnimatedGif() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val gif = requireNotNull(javaClass.getResourceAsStream("/animated-profile/two-frame.gif"))
            .use { it.readBytes() }
        val flattenedStatic = mockDisplayPictureBytes()
        val remote = AtomicReference<ByteArray?>(null)
        var profileReadsAfterUpload = 0
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(profileResourceId = "profile", photoResourceId = "photo",
                displayPictureUrl = remote.get()?.let { "https://example.test/static.png" }) },
            fetchDisplayPicture = { _, _ ->
                if (remote.get() == null) null
                else {
                    profileReadsAfterUpload++
                    if (profileReadsAfterUpload == 1) mockDisplayPictureBytes() + byteArrayOf(9) else remote.get()?.copyOf()
                }
            },
            updateStorageDisplayPicture = { _, _, _, _ ->
                profileReadsAfterUpload = 0
                remote.set(flattenedStatic.copyOf())
            },
            matchesUploadedDisplayPicture = { _, stored -> stored.contentEquals(flattenedStatic) })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            // Simulate a previous picture so propagation-delay retry runs once before seeing the flattened static PNG.
            remote.set(mockDisplayPictureBytes() + byteArrayOf(9))
            client.changeDisplayPicture(gif)
            assertEquals(flattenedStatic.sha256Hex(), client.syncedDisplayPictureStorageHash(gif))
            val advertised = MsnDisplayPicture.parse(notification.sent.last { it.verb == "CHG" }.parameters[2])
            assertTrue(requireNotNull(advertised).matches(gif))
        } finally { client.close() }
    }

    @Test fun storageOutageAndRemovalClearSyncedDisplayPictureStorageHash() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val original = mockDisplayPictureBytes()
        val reencoded = original + byteArrayOf(5, 6)
        val remote = AtomicReference<ByteArray?>(null)
        var storageFails = false
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                if (storageFails) throw IOException("storage offline")
                StorageProfile(profileResourceId = "profile", expressionProfileResourceId = "expr",
                    photoResourceId = remote.get()?.let { "photo" },
                    displayPictureUrl = remote.get()?.let { "https://example.test/current.png" })
            },
            fetchDisplayPicture = { _, _ -> remote.get()?.copyOf() },
            updateStorageDisplayPicture = { _, _, _, _ -> remote.set(reencoded.copyOf()) },
            createStorageDisplayPicture = { _, _, _, _ -> remote.set(reencoded.copyOf()); "photo" },
            removeStorageDisplayPicture = { _, _, _, _ -> remote.set(null) },
            matchesUploadedDisplayPicture = { _, stored -> stored.contentEquals(reencoded) })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            remote.set(reencoded.copyOf())
            client.changeDisplayPicture(original)
            assertEquals(reencoded.sha256Hex(), client.syncedDisplayPictureStorageHash(original))

            client.changeDisplayPicture(null)
            assertNull(client.syncedDisplayPictureStorageHash(original))

            client.changeDisplayPicture(original)
            assertEquals(reencoded.sha256Hex(), client.syncedDisplayPictureStorageHash(original))

            storageFails = true
            client.changeDisplayPicture(original + byteArrayOf(1))
            assertNull(client.syncedDisplayPictureStorageHash(original + byteArrayOf(1)))
            assertNull(client.syncedDisplayPictureStorageHash(original))
        } finally { client.close() }
    }

    @Test fun firstPictureUploadRetriesConfirmationUntilDisplayPictureUrlPropagates() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val original = mockDisplayPictureBytes()
        val reencoded = original + byteArrayOf(0x21, 0x22)
        val created = AtomicInteger(0)
        var postCreateReads = 0
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                if (created.get() == 0) {
                    StorageProfile(profileResourceId = "profile")
                } else {
                    postCreateReads++
                    StorageProfile(
                        profileResourceId = "profile",
                        photoResourceId = "photo-created",
                        displayPictureUrl = if (postCreateReads >= 2) "https://example.test/created.png" else null,
                    )
                }
            },
            fetchDisplayPicture = { _, _ -> reencoded.copyOf() },
            createStorageDisplayPicture = { _, _, _, _ ->
                created.incrementAndGet()
                "photo-created"
            },
            matchesUploadedDisplayPicture = { _, stored -> stored.contentEquals(reencoded) })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.changeDisplayPicture(original)
            assertEquals(1, created.get())
            assertEquals(2, postCreateReads)
            assertEquals(reencoded.sha256Hex(), client.syncedDisplayPictureStorageHash(original))
        } finally { client.close() }
    }

    @Test fun concurrentRemotePictureAnnouncementPreventsMisattributingConfirmedStorageHash() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val original = mockDisplayPictureBytes()
        val remotePicture = original + byteArrayOf(0x31, 0x32)
        val remoteMsnObject = MsnDisplayPicture.create(email, remotePicture).toEncodedValue()
        val uploaded = AtomicInteger(0)
        val confirmationFetchStarted = CompletableDeferred<Unit>()
        val releaseConfirmationFetch = CompletableDeferred<Unit>()
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "profile",
                    photoResourceId = "photo",
                    displayPictureUrl = if (uploaded.get() > 0) "https://example.test/tile.png" else null,
                )
            },
            fetchDisplayPicture = { _, _ ->
                confirmationFetchStarted.complete(Unit)
                releaseConfirmationFetch.await()
                remotePicture.copyOf()
            },
            updateStorageDisplayPicture = { _, _, _, _ -> uploaded.incrementAndGet() })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val uploadJob = async { client.changeDisplayPicture(original) }
            withTimeout(2_000) { confirmationFetchStarted.await() }
            val announcementReceived = async(start = CoroutineStart.UNDISPATCHED) {
                client.events.first { it is MessengerEvent.OwnDisplayPictureChanged }
            }
            notification.deliver(MsnpCommand("NLN", parameters = listOf("NLN", "1:$email", "You", "0:0", remoteMsnObject)))
            withTimeout(2_000) { announcementReceived.await() }
            releaseConfirmationFetch.complete(Unit)
            uploadJob.await()
            assertNull(client.syncedDisplayPictureStorageHash(original))
        } finally {
            releaseConfirmationFetch.complete(Unit)
            client.close()
        }
    }

    @Test fun concurrentRemoteWriteWithoutPresenceAnnouncementDoesNotConfirmRemoteHash() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val original = mockDisplayPictureBytes()
        val remoteC = original + byteArrayOf(0x41, 0x42)
        val uploaded = AtomicInteger(0)
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "profile",
                    photoResourceId = "photo",
                    displayPictureUrl = if (uploaded.get() > 0) "https://example.test/remote-c.png" else null,
                )
            },
            fetchDisplayPicture = { _, _ -> remoteC.copyOf() },
            updateStorageDisplayPicture = { _, _, _, _ -> uploaded.incrementAndGet() },
            matchesUploadedDisplayPicture = { _, _ -> false })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.changeDisplayPicture(original)
            assertNull(client.syncedDisplayPictureStorageHash(original))
        } finally { client.close() }
    }

    @Test fun unchangedPreUploadPictureAcrossAllRetriesDoesNotConfirmOldHash() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val oldPicture = mockDisplayPictureBytes()
        val newUpload = oldPicture + byteArrayOf(0x51, 0x52)
        var profileReads = 0
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                profileReads++
                StorageProfile(
                    profileResourceId = "profile",
                    photoResourceId = "photo",
                    displayPictureUrl = "https://example.test/old.png",
                )
            },
            fetchDisplayPicture = { _, _ -> oldPicture.copyOf() },
            updateStorageDisplayPicture = { _, _, _, _ -> },
            matchesUploadedDisplayPicture = { _, _ -> false })
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.changeDisplayPicture(newUpload)
            assertNull(client.syncedDisplayPictureStorageHash(newUpload))
            assertTrue(profileReads >= 5) // signIn (1) + pre-upload (1) + 3 confirmation retries
        } finally { client.close() }
    }

    @Test fun nonPngUploadFallsBackToPngRoamingCopyWhenStorageKeepsServingPngSlot() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val gif = "GIF89a".toByteArray() + byteArrayOf(1, 0, 1, 0, 0)
        val gifFallbackPng = mockDisplayPictureBytes() + byteArrayOf(0x61)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x11)
        val jpegFallbackPng = mockDisplayPictureBytes() + byteArrayOf(0x62)
        val existingPng = mockDisplayPictureBytes() + byteArrayOf(0x63)
        val slots = linkedMapOf<String, ByteArray>("png" to ClearedUserTile.bytes())
        val uploads = mutableListOf<Pair<String, ByteArray>>()
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "profile",
                    expressionProfileResourceId = "expr",
                    photoResourceId = "photo",
                    displayPictureUrl = if (slots.isEmpty()) null else "https://example.test/usertile/static",
                )
            },
            fetchDisplayPicture = { _, _ -> slots["png"]?.copyOf() },
            updateStorageDisplayPicture = { _, _, _, bytes ->
                val format = requireNotNull(DisplayPictureFormat.detect(bytes))
                slots[format.extension] = bytes.copyOf()
                uploads += format.extension to bytes.copyOf()
            },
            matchesUploadedDisplayPicture = { _, _ -> false },
            encodeDisplayPictureAsPng = { bytes ->
                when {
                    bytes.contentEquals(gif) -> gifFallbackPng.copyOf()
                    bytes.contentEquals(jpeg) -> jpegFallbackPng.copyOf()
                    else -> null
                }
            },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.changeDisplayPicture(gif)
            assertEquals(listOf("gif", "png"), uploads.map { it.first })
            assertEquals(gifFallbackPng.sha256Hex(), client.syncedDisplayPictureStorageHash(gif))
            val advertisedGif = MsnDisplayPicture.parse(notification.sent.last { it.verb == "CHG" }.parameters.last())
            assertTrue(requireNotNull(advertisedGif).matches(gif))
            assertArrayEquals(gifFallbackPng, client.fetchOwnDisplayPicture().bytes)

            slots["png"] = existingPng.copyOf()
            uploads.clear()
            client.changeDisplayPicture(jpeg)
            assertEquals(listOf("jpg", "png"), uploads.map { it.first })
            assertEquals(jpegFallbackPng.sha256Hex(), client.syncedDisplayPictureStorageHash(jpeg))
            val advertisedJpeg = MsnDisplayPicture.parse(notification.sent.last { it.verb == "CHG" }.parameters.last())
            assertTrue(requireNotNull(advertisedJpeg).matches(jpeg))
            assertArrayEquals(jpegFallbackPng, client.fetchOwnDisplayPicture().bytes)
        } finally { client.close() }
    }

    @Test fun nonPngUploadFallsBackToPngWhenInitialReadbackFails() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x22)
        val fallbackPng = mockDisplayPictureBytes() + byteArrayOf(0x71)
        val slots = linkedMapOf<String, ByteArray>()
        val uploads = mutableListOf<String>()
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "profile",
                    photoResourceId = if (slots.isEmpty()) null else "photo",
                    displayPictureUrl = if (slots.isEmpty()) null else "https://example.test/usertile/static",
                )
            },
            fetchDisplayPicture = { _, _ -> slots["png"]?.copyOf() },
            createStorageDisplayPicture = { _, _, _, bytes ->
                val format = requireNotNull(DisplayPictureFormat.detect(bytes))
                slots[format.extension] = bytes.copyOf()
                uploads += "create:${format.extension}"
                "photo"
            },
            updateStorageDisplayPicture = { _, _, _, bytes ->
                val format = requireNotNull(DisplayPictureFormat.detect(bytes))
                slots[format.extension] = bytes.copyOf()
                uploads += "update:${format.extension}"
            },
            matchesUploadedDisplayPicture = { _, _ -> false },
            encodeDisplayPictureAsPng = { fallbackPng.copyOf() },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.changeDisplayPicture(jpeg)
            assertEquals(listOf("create:jpg", "update:png"), uploads)
            assertEquals(fallbackPng.sha256Hex(), client.syncedDisplayPictureStorageHash(jpeg))
            assertArrayEquals(fallbackPng, client.fetchOwnDisplayPicture().bytes)
        } finally { client.close() }
    }

    @Test fun nonPngUploadDoesNotRunPngFallbackOnConcurrentRemoteChange() = runBlocking {
        val notificationA = ContractNotificationTransport(email)
        val gif = "GIF89a".toByteArray() + byteArrayOf(1, 0, 1, 0, 0)
        val remoteC = mockDisplayPictureBytes() + byteArrayOf(0x81.toByte())
        var uploaded = 0
        var encodeCalls = 0
        val clientA = LiveMsnp18Client(
            transport = notificationA,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "profile",
                    photoResourceId = "photo",
                    displayPictureUrl = if (uploaded > 0) "https://example.test/remote-c.png" else null,
                )
            },
            fetchDisplayPicture = { _, _ -> remoteC.copyOf() },
            updateStorageDisplayPicture = { _, _, _, _ -> uploaded++ },
            matchesUploadedDisplayPicture = { _, _ -> false },
            encodeDisplayPictureAsPng = { encodeCalls++; mockDisplayPictureBytes() },
        )
        try {
            clientA.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            clientA.changeDisplayPicture(gif)
            assertEquals(1, uploaded)
            assertEquals(0, encodeCalls)
            assertNull(clientA.syncedDisplayPictureStorageHash(gif))
        } finally { clientA.close() }

        val notificationB = ContractNotificationTransport(email)
        val remoteAnnouncement = MsnDisplayPicture.create(email, remoteC).toEncodedValue()
        val fetchStarted = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<Unit>()
        var uploadsB = 0
        var encodeCallsB = 0
        val clientB = LiveMsnp18Client(
            transport = notificationB,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "profile",
                    photoResourceId = "photo",
                    displayPictureUrl = if (uploadsB > 0) "https://example.test/tile.png" else null,
                )
            },
            fetchDisplayPicture = { _, _ ->
                fetchStarted.complete(Unit)
                releaseFetch.await()
                ClearedUserTile.bytes()
            },
            updateStorageDisplayPicture = { _, _, _, _ -> uploadsB++ },
            matchesUploadedDisplayPicture = { _, _ -> false },
            encodeDisplayPictureAsPng = { encodeCallsB++; mockDisplayPictureBytes() },
        )
        try {
            clientB.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val job = async { clientB.changeDisplayPicture(gif) }
            withTimeout(2_000) { fetchStarted.await() }
            val announced = async(start = CoroutineStart.UNDISPATCHED) {
                clientB.events.first { it is MessengerEvent.OwnDisplayPictureChanged }
            }
            notificationB.deliver(MsnpCommand("NLN", parameters = listOf("NLN", "1:$email", "You", "0:0", remoteAnnouncement)))
            withTimeout(2_000) { announced.await() }
            releaseFetch.complete(Unit)
            job.await()
            assertEquals(1, uploadsB)
            assertEquals(0, encodeCallsB)
            assertNull(clientB.syncedDisplayPictureStorageHash(gif))
        } finally {
            releaseFetch.complete(Unit)
            clientB.close()
        }
    }

    @Test fun pngUploadDoesNotTriggerPngFallbackWhenUnchanged() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val oldPng = mockDisplayPictureBytes()
        val newPng = oldPng + byteArrayOf(0x91.toByte())
        var uploads = 0
        var encodeCalls = 0
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "profile",
                    photoResourceId = "photo",
                    displayPictureUrl = "https://example.test/old.png",
                )
            },
            fetchDisplayPicture = { _, _ -> oldPng.copyOf() },
            updateStorageDisplayPicture = { _, _, _, _ -> uploads++ },
            matchesUploadedDisplayPicture = { _, _ -> false },
            encodeDisplayPictureAsPng = { encodeCalls++; oldPng.copyOf() },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.changeDisplayPicture(newPng)
            assertEquals(1, uploads)
            assertEquals(0, encodeCalls)
            assertNull(client.syncedDisplayPictureStorageHash(newPng))
        } finally { client.close() }
    }

    @Test fun signInWithMatchingSavedAnimatedGifAdvertisesOriginalInsteadOfFlattenedStoragePng() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val gif = requireNotNull(javaClass.getResourceAsStream("/animated-profile/two-frame.gif")).use { it.readBytes() }
        val flattenedPng = mockDisplayPictureBytes()
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(displayPictureUrl = "https://example.test/static.png") },
            fetchDisplayPicture = { _, _ -> flattenedPng.copyOf() },
            matchesUploadedDisplayPicture = { uploaded, stored ->
                uploaded.contentEquals(gif) && stored.contentEquals(flattenedPng)
            },
            savedLocalDisplayPicture = {
                SavedDisplayPicture(
                    initialized = true,
                    bytes = gif,
                    uri = "file:///local.gif",
                    syncedServerHash = flattenedPng.sha256Hex(),
                )
            },
            signInSiblingPresenceWaitMillis = 1_500L,
        )
        try {
            val signedIn = client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            assertTrue(signedIn.displayPictureFetched)
            assertEquals("image/gif", signedIn.avatarUri?.substringAfter("data:")?.substringBefore(';'))
            val advertised = MsnDisplayPicture.parse(notification.sent.first { it.verb == "CHG" }.parameters[2])
            assertTrue(requireNotNull(advertised).matches(gif))
            assertEquals(flattenedPng.sha256Hex(), client.syncedDisplayPictureStorageHash(gif))
        } finally { client.close() }
    }

    @Test fun secondarySignInFetchesAnimatedGifFromActiveSiblingInsteadOfBroadcastingStaticPng() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val ownGuid = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        val offlinePhoneGuid = "11111111-1111-1111-1111-111111111111"
        val desktopGuid = "22222222-2222-2222-2222-222222222222"
        val gif = requireNotNull(javaClass.getResourceAsStream("/animated-profile/two-frame.gif")).use { it.readBytes() }
        val flattenedPng = mockDisplayPictureBytes()
        val desktopMetadata = MsnDisplayPicture.create(email, gif)
        val switchboard = EndpointSwitchboardTransport(
            signedInEmail = email,
            ownEndpointId = ownGuid,
            picturesByEndpoint = mapOf(
                offlinePhoneGuid to null,
                desktopGuid to LocalDisplayPicture(desktopMetadata, gif),
            ),
        )
        val client = LiveMsnp18Client(
            transport = notification,
            switchboardTransportFactory = { switchboard },
            endpointId = { ownGuid },
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(displayPictureUrl = "https://example.test/static.png") },
            fetchDisplayPicture = { _, _ -> flattenedPng.copyOf() },
            matchesUploadedDisplayPicture = { uploaded, stored ->
                uploaded.contentEquals(gif) && stored.contentEquals(flattenedPng)
            },
            savedLocalDisplayPicture = { SavedDisplayPicture(initialized = false) },
            signInSiblingPresenceWaitMillis = 1_500L,
        )
        try {
            val login = async { client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow() }
            withTimeout(1_000) { while (notification.sent.none { it.verb == "CHG" }) yield() }
            val firstChg = notification.sent.first { it.verb == "CHG" }
            assertEquals(listOf(Presence.Online.msnpCode, Msnp18Protocol.CLIENT_IDENTITY), firstChg.parameters)

            notification.deliver(
                MsnpCommand(
                    verb = "NLN",
                    parameters = listOf("BSY", "1:$email", "You", Msnp18Protocol.CLIENT_IDENTITY, desktopMetadata.toEncodedValue()),
                ),
            )
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:$email"),
                    payload = (
                        "<Data>" +
                            "<EndpointData id=\"{$ownGuid}\"/>" +
                            "<EndpointData id=\"{$offlinePhoneGuid}\"/>" +
                            "<EndpointData id=\"{$desktopGuid}\"/>" +
                            "<PrivateEndpointData id=\"{$ownGuid}\"><EpName>Android</EpName><State>NLN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$offlinePhoneGuid}\"><EpName>Old Phone</EpName><State>HDN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$desktopGuid}\"><EpName>Desktop</EpName><State>BSY</State></PrivateEndpointData>" +
                            "</Data>"
                        ).toByteArray(),
                ),
            )

            val signedIn = withTimeout(3_000) { login.await() }
            assertTrue(signedIn.displayPictureFetched)
            assertEquals("image/gif", signedIn.avatarUri?.substringAfter("data:")?.substringBefore(';'))
            assertEquals(flattenedPng.sha256Hex(), client.syncedDisplayPictureStorageHash(gif))
            val finalChg = notification.sent.last { it.verb == "CHG" }
            assertTrue(requireNotNull(MsnDisplayPicture.parse(finalChg.parameters.getOrNull(2))).matches(gif))
            assertTrue(switchboard.requestedEndpoints.contains(desktopGuid))
            assertFalse(switchboard.requestedEndpoints.contains(offlinePhoneGuid))
        } finally { client.close() }
    }

    @Test fun ownChgEchoDoesNotTriggerBogusP2pFetchOrInterruptUploadConfirmation() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val gif = requireNotNull(javaClass.getResourceAsStream("/animated-profile/two-frame.gif")).use { it.readBytes() }
        val flattenedPng = mockDisplayPictureBytes()
        val secondImage = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x22)
        val secondFlattenedPng = mockDisplayPictureBytes() + byteArrayOf(0x44)
        val ownEvents = CopyOnWriteArrayList<MessengerEvent.OwnDisplayPictureChanged>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var remoteBytes: ByteArray? = null
        val gateReadback = java.util.concurrent.atomic.AtomicBoolean(false)
        val readbackEntered = CompletableDeferred<Unit>()
        val releaseReadback = CompletableDeferred<Unit>()
        val client = LiveMsnp18Client(
            scope = scope,
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(listOf(contact)) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "profile",
                    photoResourceId = "photo",
                    displayPictureUrl = remoteBytes?.let { "https://example.test/static.png" },
                )
            },
            fetchDisplayPicture = { _, _ ->
                if (gateReadback.compareAndSet(true, false)) {
                    readbackEntered.complete(Unit)
                    releaseReadback.await()
                }
                remoteBytes?.copyOf()
            },
            updateStorageDisplayPicture = { _, _, _, bytes ->
                remoteBytes = if (bytes.contentEquals(gif)) {
                    flattenedPng.copyOf()
                } else {
                    gateReadback.set(true)
                    secondFlattenedPng.copyOf()
                }
            },
            matchesUploadedDisplayPicture = { uploaded, stored ->
                (uploaded.contentEquals(gif) && stored.contentEquals(flattenedPng)) ||
                    (uploaded.contentEquals(secondImage) && stored.contentEquals(secondFlattenedPng))
            },
        )
        val collector = launch(Dispatchers.Unconfined) {
            client.events.collect { if (it is MessengerEvent.OwnDisplayPictureChanged) ownEvents += it }
        }
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.changeDisplayPicture(gif)
            val advertisedGifObj = MsnDisplayPicture.create(email, gif).toEncodedValue()
            val secondObj = MsnDisplayPicture.create(email, secondImage).toEncodedValue()
            assertTrue(notification.sent.any { it.verb == "CHG" && it.parameters.getOrNull(2) == advertisedGifObj })
            ownEvents.clear()

            val uploadJob = async { client.changeDisplayPicture(secondImage) }
            withTimeout(1_000) { readbackEntered.await() }
            // Server echoes our previously advertised MSNObject during the next confirmation readback.
            notification.deliver(
                MsnpCommand(
                    verb = "NLN",
                    parameters = listOf("NLN", "1:$email", "You", Msnp18Protocol.CLIENT_IDENTITY, advertisedGifObj),
                ),
            )
            // Sentinel contact NLN guarantees the receiver processed the echo before readback resumes.
            notification.deliver(
                MsnpCommand(
                    verb = "NLN",
                    parameters = listOf("NLN", "1:${contact.email}", "Contact", "0"),
                ),
            )
            withTimeout(1_000) {
                client.contacts.first { list -> list.any { it.id == contact.id && it.presence == Presence.Online } }
            }
            assertTrue(ownEvents.isEmpty())
            assertTrue(notification.sent.none { it.verb == "CHG" && it.parameters.getOrNull(2) == secondObj })

            releaseReadback.complete(Unit)
            uploadJob.await()
            assertEquals(secondFlattenedPng.sha256Hex(), client.syncedDisplayPictureStorageHash(secondImage))
            assertTrue(notification.sent.any { it.verb == "CHG" && it.parameters.getOrNull(2) == secondObj })
            assertTrue(ownEvents.isEmpty())
        } finally {
            collector.cancel()
            client.close()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test fun multiEndpointOwnPictureRefreshTargetsActiveDesktopWhenOwnGuidIsFirstInUbx() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val ownGuid = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        val hiddenPhoneGuid = "11111111-1111-1111-1111-111111111111"
        val desktopGuid = "22222222-2222-2222-2222-222222222222"
        val gif = requireNotNull(javaClass.getResourceAsStream("/animated-profile/two-frame.gif")).use { it.readBytes() }
        val desktopMetadata = MsnDisplayPicture.create(email, gif)
        val switchboard = EndpointSwitchboardTransport(
            signedInEmail = email,
            ownEndpointId = ownGuid,
            picturesByEndpoint = mapOf(
                hiddenPhoneGuid to null,
                desktopGuid to LocalDisplayPicture(desktopMetadata, gif),
            ),
        )
        val client = LiveMsnp18Client(
            transport = notification,
            switchboardTransportFactory = { switchboard },
            endpointId = { ownGuid },
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> throw IOException("storage offline") },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val ubxProcessed = async(start = CoroutineStart.UNDISPATCHED) {
                client.events.first { it is MessengerEvent.OwnDisplayPictureChanged }
            }
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:$email"),
                    payload = (
                        "<Data>" +
                            "<EndpointData id=\"{$ownGuid}\"/>" +
                            "<EndpointData id=\"{$hiddenPhoneGuid}\"/>" +
                            "<EndpointData id=\"{$desktopGuid}\"/>" +
                            "<PrivateEndpointData id=\"{$ownGuid}\"><EpName>Android</EpName><State>NLN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$hiddenPhoneGuid}\"><EpName>Phone</EpName><State>HDN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$desktopGuid}\"><EpName>Desktop</EpName><State>NLN</State></PrivateEndpointData>" +
                            "</Data>"
                        ).toByteArray(),
                ),
            )
            withTimeout(1_000) {
                client.sessions.first { it.size == 3 }
                ubxProcessed.await()
            }
            val pictureChanged = async(start = CoroutineStart.UNDISPATCHED) {
                client.events.first { it is MessengerEvent.OwnDisplayPictureChanged }
            }
            notification.deliver(
                MsnpCommand(
                    verb = "NLN",
                    parameters = listOf("NLN", "1:$email", "You", Msnp18Protocol.CLIENT_IDENTITY, desktopMetadata.toEncodedValue()),
                ),
            )
            withTimeout(1_000) { pictureChanged.await() }
            val fetched = withTimeout(3_000) { client.fetchOwnDisplayPicture() }
            assertTrue(fetched.fetched)
            assertArrayEquals(gif, fetched.bytes)
        } finally { client.close() }
    }

    @Test fun deferredSignInWithoutSiblingAdvertisesAndServesStoragePicture() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val storagePng = mockDisplayPictureBytes() + byteArrayOf(0x33)
        val savedLocal = requireNotNull(javaClass.getResourceAsStream("/animated-profile/two-frame.gif")).use { it.readBytes() }
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(displayPictureUrl = "https://example.test/static.png") },
            fetchDisplayPicture = { _, _ -> storagePng.copyOf() },
            savedLocalDisplayPicture = { org.aralozkaya.msngr.SavedDisplayPicture(initialized = true, bytes = savedLocal) },
            signInSiblingPresenceWaitMillis = 200L,
        )
        try {
            val profile = client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            assertEquals("data:image/png;base64,${MsnBase64.encode(storagePng)}", profile.avatarUri)
            val finalChg = notification.sent.last { it.verb == "CHG" }
            assertTrue(requireNotNull(MsnDisplayPicture.parse(finalChg.parameters.getOrNull(2))).matches(storagePng))
        } finally { client.close() }
    }

    @Test fun staleRemovalFromSignedOutSiblingDoesNotHideStoragePicture() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val ownGuid = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        val siblingAGuid = "11111111-1111-1111-1111-111111111111"
        val siblingBGuid = "22222222-2222-2222-2222-222222222222"
        val storagePng = mockDisplayPictureBytes() + byteArrayOf(0x55)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointId = { ownGuid },
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(displayPictureUrl = "https://example.test/static.png") },
            fetchDisplayPicture = { _, _ -> storagePng.copyOf() },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val ubxProcessed = async(start = CoroutineStart.UNDISPATCHED) {
                client.events.first { it is MessengerEvent.OwnDisplayPictureChanged }
            }
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:$email"),
                    payload = (
                        "<Data>" +
                            "<EndpointData id=\"{$ownGuid}\"/>" +
                            "<EndpointData id=\"{$siblingAGuid}\"/>" +
                            "<EndpointData id=\"{$siblingBGuid}\"/>" +
                            "</Data>"
                        ).toByteArray(),
                ),
            )
            withTimeout(1_000) {
                client.sessions.first { it.size == 3 }
                ubxProcessed.await()
            }
            val clearedEvent = async(start = CoroutineStart.UNDISPATCHED) {
                client.events.first { it is MessengerEvent.OwnDisplayPictureChanged }
            }
            notification.deliver(
                MsnpCommand(
                    verb = "NLN",
                    parameters = listOf("NLN", "1:$email;{$siblingAGuid}", "You", Msnp18Protocol.CLIENT_IDENTITY, "0"),
                ),
            )
            withTimeout(1_000) { clearedEvent.await() }
            // Sibling A signs out while sibling B stays online.
            val signOutUbxProcessed = async(start = CoroutineStart.UNDISPATCHED) {
                client.events.first { it is MessengerEvent.OwnDisplayPictureChanged }
            }
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:$email"),
                    payload = (
                        "<Data>" +
                            "<EndpointData id=\"{$ownGuid}\"/>" +
                            "<EndpointData id=\"{$siblingBGuid}\"/>" +
                            "</Data>"
                        ).toByteArray(),
                ),
            )
            withTimeout(1_000) {
                client.sessions.first { it.size == 2 }
                signOutUbxProcessed.await()
            }
            val fetched = withTimeout(1_000) { client.fetchOwnDisplayPicture() }
            assertTrue(fetched.fetched)
            assertArrayEquals(storagePng, fetched.bytes)
        } finally { client.close() }
    }

    @Test fun failedPngFallbackRetainsSessionPictureAndReportsStorageIssue() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val gif = requireNotNull(javaClass.getResourceAsStream("/animated-profile/two-frame.gif")).use { it.readBytes() }
        val existingPng = mockDisplayPictureBytes() + byteArrayOf(0x19)
        val fallbackPng = mockDisplayPictureBytes() + byteArrayOf(0x72)
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "profile",
                    photoResourceId = "photo",
                    displayPictureUrl = "https://example.test/usertile/static",
                )
            },
            fetchDisplayPicture = { _, _ -> existingPng.copyOf() },
            updateStorageDisplayPicture = { _, _, _, bytes ->
                if (DisplayPictureFormat.detect(bytes) == DisplayPictureFormat.PNG) {
                    throw IOException("png fallback rejected")
                }
            },
            matchesUploadedDisplayPicture = { _, _ -> false },
            encodeDisplayPictureAsPng = { fallbackPng.copyOf() },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.changeDisplayPicture(gif)
            assertNull(client.syncedDisplayPictureStorageHash(gif))
            assertTrue(client.displayPictureStorageIssue.value != null)
            val finalChg = MsnDisplayPicture.parse(notification.sent.last { it.verb == "CHG" }.parameters.last())
            assertTrue(requireNotNull(finalChg).matches(gif))
        } finally { client.close() }
    }

    @Test fun confirmUploadDoesNotReuseEarlierBytesWhenPhotoResourceChangesAndDownloadFails() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x22)
        val existingPng = mockDisplayPictureBytes() + byteArrayOf(0x19)
        val fallbackPng = mockDisplayPictureBytes() + byteArrayOf(0x73)
        val updatedTargets = mutableListOf<String>()
        var confirmPoll = 0
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                if (updatedTargets.isEmpty()) {
                    StorageProfile(
                        profileResourceId = "profile",
                        photoResourceId = "photoA",
                        displayPictureUrl = "https://example.test/photoA.png",
                    )
                } else {
                    confirmPoll++
                    if (confirmPoll == 1) {
                        StorageProfile(
                            profileResourceId = "profile",
                            photoResourceId = "photoA",
                            displayPictureUrl = "https://example.test/photoA.png",
                        )
                    } else {
                        StorageProfile(
                            profileResourceId = "profile",
                            photoResourceId = "photoB",
                            displayPictureUrl = "https://example.test/photoB.png",
                        )
                    }
                }
            },
            fetchDisplayPicture = { url, _ ->
                if (url.endsWith("photoA.png")) existingPng.copyOf() else null
            },
            updateStorageDisplayPicture = { _, _, photoId, bytes ->
                updatedTargets += "$photoId:${DisplayPictureFormat.detect(bytes)?.extension}"
            },
            matchesUploadedDisplayPicture = { _, _ -> false },
            encodeDisplayPictureAsPng = { fallbackPng.copyOf() },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.changeDisplayPicture(jpeg)
            assertEquals(listOf("photoA:jpg"), updatedTargets)
        } finally { client.close() }
    }

    @Test fun confirmUploadDoesNotOverwriteDifferentPhotoResourceWithClearMarker() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x22)
        val existingPng = mockDisplayPictureBytes() + byteArrayOf(0x19)
        val fallbackPng = mockDisplayPictureBytes() + byteArrayOf(0x74)
        val updatedTargets = mutableListOf<String>()
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                if (updatedTargets.isEmpty()) {
                    StorageProfile(
                        profileResourceId = "profile",
                        photoResourceId = "photoA",
                        displayPictureUrl = "https://example.test/photoA.png",
                    )
                } else {
                    StorageProfile(
                        profileResourceId = "profile",
                        photoResourceId = "photoB",
                        displayPictureUrl = "https://example.test/photoB.png",
                    )
                }
            },
            fetchDisplayPicture = { url, _ ->
                if (url.endsWith("photoA.png")) existingPng.copyOf() else ClearedUserTile.bytes()
            },
            updateStorageDisplayPicture = { _, _, photoId, bytes ->
                updatedTargets += "$photoId:${DisplayPictureFormat.detect(bytes)?.extension}"
            },
            matchesUploadedDisplayPicture = { _, _ -> false },
            encodeDisplayPictureAsPng = { fallbackPng.copyOf() },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            client.changeDisplayPicture(jpeg)
            assertEquals(listOf("photoA:jpg"), updatedTargets)
        } finally { client.close() }
    }

    @Test fun outerTimeoutCancellingSwitchboardXfrDoesNotReportConnectionLoss() = runBlocking {
        val notification = ContractNotificationTransport(email)
        notification.autoReplyXfr = false
        val ownGuid = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        val siblingGuid = "22222222-2222-2222-2222-222222222222"
        val gif = requireNotNull(javaClass.getResourceAsStream("/animated-profile/two-frame.gif")).use { it.readBytes() }
        val desktopMetadata = MsnDisplayPicture.create(email, gif)
        val connectionLostEvents = CopyOnWriteArrayList<MessengerEvent.ConnectionLost>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val client = LiveMsnp18Client(
            scope = scope,
            transport = notification,
            endpointId = { ownGuid },
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> throw IOException("storage offline") },
        )
        val collector = launch(Dispatchers.Unconfined) {
            client.events.collect { if (it is MessengerEvent.ConnectionLost) connectionLostEvents += it }
        }
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val ubxProcessed = async(start = CoroutineStart.UNDISPATCHED) {
                client.events.first { it is MessengerEvent.OwnDisplayPictureChanged }
            }
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:$email"),
                    payload = "<Data><EndpointData id=\"{$ownGuid}\"/><EndpointData id=\"{$siblingGuid}\"/></Data>".toByteArray(),
                ),
            )
            withTimeout(1_000) {
                client.sessions.first { it.size == 2 }
                ubxProcessed.await()
            }
            val pictureChanged = async(start = CoroutineStart.UNDISPATCHED) {
                client.events.first { it is MessengerEvent.OwnDisplayPictureChanged }
            }
            notification.deliver(
                MsnpCommand(
                    verb = "NLN",
                    parameters = listOf("NLN", "1:$email", "You", Msnp18Protocol.CLIENT_IDENTITY, desktopMetadata.toEncodedValue()),
                ),
            )
            withTimeout(1_000) { pictureChanged.await() }
            val result = kotlinx.coroutines.withTimeoutOrNull(250L) { client.fetchOwnDisplayPicture() }
            assertNull(result)
            assertTrue(connectionLostEvents.isEmpty())
            assertTrue(notification.sent.any { it.verb == "XFR" })
        } finally {
            collector.cancel()
            client.close()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test fun ownPictureFetchDistinguishesProfileAndDownloadFailuresFromServerRemoval() = runBlocking {
        val notification = ContractNotificationTransport(email)
        var profileFails = true
        var imageFails = true
        var hasImage = true
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                if (profileFails) throw IOException("storage offline")
                StorageProfile(displayPictureUrl = if (hasImage) "https://example.test/current.png" else null)
            },
            fetchDisplayPicture = { _, _ -> if (imageFails) null else mockDisplayPictureBytes() })
        try {
            assertFalse(client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow().displayPictureFetched)
            assertFalse(client.fetchOwnDisplayPicture().fetched)
            profileFails = false
            assertFalse(client.fetchOwnDisplayPicture().fetched)
            imageFails = false
            assertTrue(client.fetchOwnDisplayPicture().fetched)
            hasImage = false
            val removed = client.fetchOwnDisplayPicture()
            assertTrue(removed.fetched)
            assertNull(removed.bytes)
        } finally { client.close() }
    }

    private fun sessionClient(notification: ContractNotificationTransport) = LiveMsnp18Client(
        transport = notification,
        endpointName = { "Phone" },
        authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
        fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
        fetchStorageProfile = { _, _ -> StorageProfile() },
    )

    @Test fun automaticLogoutWaitsForAccountPublicationAndEndsEveryOtherSession() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val client = sessionClient(notification)
        val repository = MessengerRepository(client, signOutOtherSessionsOnSignIn = { true })
        val otherIds = listOf("12345678-90ab-cdef-0123-456789abcdef", "abcdef12-3456-7890-abcd-ef1234567890")
        try {
            val login = async { repository.signIn(SignInRequest(email, password, serverConfig)) }
            withTimeout(1_000) { client.sessions.first { it.any { session -> session.isCurrent } } }
            withTimeout(1_000) { while (notification.sent.none { it.verb == "CHG" }) yield() }
            val own = client.sessions.value.single().id
            fun publish(owner: String, ids: List<String>) = notification.deliver(MsnpCommand("UBX",
                parameters = listOf("1:$owner"), payload = ("<Data>" +
                    (listOf(own) + ids).joinToString("") { "<EndpointData id=\"{$it}\"/>" } + "</Data>").toByteArray()))
            publish("someone@example.com", otherIds)
            delay(50)
            assertFalse(login.isCompleted)
            assertTrue(notification.sent.none { it.verb == "UUN" })
            publish(email, otherIds)
            for ((index, id) in otherIds.withIndex()) {
                withTimeout(1_000) { while (notification.sent.count { it.verb == "UUN" } <= index) yield() }
                val command = notification.sent.last { it.verb == "UUN" }
                assertEquals(listOf("$email;{$id}", "4", "14"), command.parameters)
                notification.deliver(MsnpCommand("UUN", command.transactionId, listOf("OK")))
                assertFalse(login.isCompleted)
                publish(email, otherIds.drop(index + 1))
            }
            withTimeout(1_000) { login.await().getOrThrow() }
            assertTrue(repository.hasSignedInSession)
            assertTrue(client.sessions.value.single().isCurrent)
        } finally { repository.logout() }
    }

    @Test fun incomingServerChallengeIsAnsweredWithValidQryAndKeepsSessionActive() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val client = sessionClient(notification)
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val challenge = "49712575236804373782"
            notification.deliver(MsnpCommand("CHL", 0, listOf(challenge)))
            withTimeout(1_000) { while (notification.sent.none { it.verb == "QRY" }) yield() }
            val response = notification.sent.last { it.verb == "QRY" }
            assertEquals(listOf(Msnp18Protocol.PRODUCT_ID, "32"), response.parameters)
            assertEquals(
                "d78756ae3aadc55b0452eb3ebf038fa6",
                String(requireNotNull(response.payload), Charsets.US_ASCII),
            )
            notification.deliver(MsnpCommand("QRY", response.transactionId))
            delay(50)
            assertEquals(listOf(client.sessions.value.single()), client.sessions.value)
        } finally { client.close() }
    }

    @Test fun challengeDeliveredDuringSignInTransactionIsAnsweredImmediately() = runBlocking {
        val notification = ContractNotificationTransport(email).apply {
            deliverChallengeBeforeAdl("32796436537702972644")
        }
        val client = sessionClient(notification)
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val response = notification.sent.single { it.verb == "QRY" }
            assertEquals(listOf(Msnp18Protocol.PRODUCT_ID, "32"), response.parameters)
            assertEquals(
                "73f89e4d1d618fa8ff75be016ac6a129",
                String(requireNotNull(response.payload), Charsets.US_ASCII),
            )
        } finally { client.close() }
    }

    @Test fun automaticLogoutRejectionClosesTheNewConnection() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val client = sessionClient(notification)
        val repository = MessengerRepository(client, signOutOtherSessionsOnSignIn = { true })
        try {
            val login = async { repository.signIn(SignInRequest(email, password, serverConfig)) }
            withTimeout(1_000) { client.sessions.first { it.isNotEmpty() } }
            withTimeout(1_000) { while (notification.sent.none { it.verb == "CHG" }) yield() }
            notification.deliver(MsnpCommand("UBX", parameters = listOf(email),
                payload = """<Data><EndpointData id="{12345678-90ab-cdef-0123-456789abcdef}"/></Data>""".toByteArray()))
            withTimeout(1_000) { while (notification.sent.none { it.verb == "UUN" }) yield() }
            notification.deliver(MsnpCommand("500", notification.sent.last { it.verb == "UUN" }.transactionId))
            assertTrue(withTimeout(1_000) { login.await() }.isFailure)
            assertFalse(repository.hasSignedInSession)
            assertTrue(client.sessions.value.isEmpty())
        } finally { repository.logout() }
    }

    @Test fun targetedLogoutWaitsForDepartureAndKeepsCurrentSession() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val client = sessionClient(notification)
        val other = "12345678-90ab-cdef-0123-456789abcdef"
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val own = client.sessions.value.single().id
            fun publish(xml: String) = notification.deliver(MsnpCommand("UBX", parameters = listOf("1:$email"),
                payload = xml.toByteArray()))
            publish("""<Data><EndpointData id="{$own}"/><PrivateEndpointData id="{$other}"><EpName>Laptop</EpName></PrivateEndpointData></Data>""")
            withTimeout(1_000) { client.sessions.first { it.size == 2 } }
            val action = async { client.logOutSession(other) }
            withTimeout(1_000) { while (notification.sent.none { it.verb == "UUN" }) yield() }
            val sent = notification.sent.last { it.verb == "UUN" }
            assertEquals(listOf("$email;{$other}", "4", "14"), sent.parameters)
            notification.deliver(MsnpCommand("UUN", sent.transactionId, listOf("OK")))
            delay(30)
            assertFalse(action.isCompleted)
            publish("""<Data><EndpointData id="{$own}"/></Data>""")
            withTimeout(1_000) { action.await() }
            assertTrue(client.sessions.value.single().isCurrent)
        } finally { client.close() }
    }

    @Test fun invisibleLogoutRejectionExplainsWorkaroundAndKeepsBothSessions() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val client = sessionClient(notification)
        val other = "12345678-90ab-cdef-0123-456789abcdef"
        try {
            client.signIn(SignInRequest(email, password, serverConfig, Presence.Offline)).getOrThrow()
            val own = client.sessions.value.single().id
            fun publish(ids: List<String>) = notification.deliver(MsnpCommand("UBX",
                parameters = listOf("1:$email"), payload = ("<Data>" + ids.joinToString("") {
                    "<PrivateEndpointData id=\"{$it}\"><State>HDN</State></PrivateEndpointData>"
                } + "</Data>").toByteArray()))
            publish(listOf(own, other))
            withTimeout(1_000) { client.sessions.first { it.size == 2 } }
            val before = client.sessions.value
            val action = async { runCatching { client.logOutSession(other) } }
            withTimeout(1_000) { while (notification.sent.none { it.verb == "UUN" }) yield() }
            notification.deliver(MsnpCommand("217", notification.sent.last { it.verb == "UUN" }.transactionId))
            val failure = withTimeout(1_000) { action.await() }.exceptionOrNull()
            assertTrue(requireNotNull(failure).message.orEmpty().contains("MSNP 217"))
            assertTrue(failure.message.orEmpty().contains("all sessions appear offline"))
            assertTrue(failure.message.orEmpty().contains("Online and try again"))
            assertEquals(before, client.sessions.value)
            // A rejected logout must not expose an invisible account or silently remove a device.
            assertEquals(listOf("HDN"), notification.sent.filter { it.verb == "CHG" }.map { it.parameters.first() })
            assertEquals(1, notification.sent.count { it.verb == "UUN" })

            client.changePresence(Presence.Online)
            val retry = async { client.logOutSession(other) }
            withTimeout(1_000) { while (notification.sent.count { it.verb == "UUN" } < 2) yield() }
            notification.deliver(MsnpCommand("UUN", notification.sent.last { it.verb == "UUN" }.transactionId, listOf("OK")))
            publish(listOf(own))
            withTimeout(1_000) { retry.await() }
            assertTrue(client.sessions.value.single().isCurrent)
        } finally { client.close() }
    }

    @Test fun rejectedLogoutStillFailsAfterProvisionalEmptyOwnUbx() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val client = sessionClient(notification)
        val desktop = "12345678-90ab-cdef-0123-456789abcdef"
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val own = client.sessions.value.single().id
            notification.deliver(
                MsnpCommand(
                    "UBX",
                    parameters = listOf("1:$email"),
                    payload = (
                        "<Data>" +
                            "<EndpointData id=\"{$own}\"/>" +
                            "<PrivateEndpointData id=\"{$desktop}\"><EpName>Desktop</EpName><State>NLN</State></PrivateEndpointData>" +
                            "</Data>"
                        ).toByteArray(),
                ),
            )
            withTimeout(1_000) { client.sessions.first { it.size == 2 } }
            val action = async { runCatching { client.logOutSession(desktop) } }
            withTimeout(1_000) { while (notification.sent.none { it.verb == "UUN" }) yield() }
            val sent = notification.sent.last { it.verb == "UUN" }
            // A provisional zero-byte UBX must not mask a subsequent rejection of the pending UUN.
            notification.deliver(MsnpCommand("UBX", parameters = listOf("1:$email"), payload = byteArrayOf()))
            withTimeout(1_000) { client.sessions.first { it.size == 1 } }
            notification.deliver(MsnpCommand("217", sent.transactionId))
            val failure = withTimeout(1_000) { action.await() }.exceptionOrNull()
            assertTrue(requireNotNull(failure).message.orEmpty().contains("MSNP 217"))
        } finally {
            client.close()
        }
    }

    @Test fun manualLogoutStillSendsRequestWhenProvisionalEmptyUbxArrivesDuringFailedBackgroundRetirement(): Unit = runBlocking {
        val store = org.aralozkaya.msngr.data.InMemoryLocalEndpointStore()
        val accountId = AccountIdentity.forServer(email, serverConfig, useMockServer = false).storageId
        val oldLocalGhost = "14141414-1111-4111-8111-111111111111"
        val currentGuid = "25252525-2222-4222-8222-222222222222"
        val desktopGuid = "36363636-3333-4333-8333-333333333333"
        store.record(accountId, oldLocalGhost)

        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            endpointId = { currentGuid },
            localEndpointStore = store,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList(), ownerDisplayName = "You") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            notification.deliver(
                MsnpCommand(
                    "UBX",
                    parameters = listOf("1:$email"),
                    payload = (
                        "<Data>" +
                            "<PrivateEndpointData id=\"{$currentGuid}\"><EpName>Phone</EpName><State>NLN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$oldLocalGhost}\"><EpName>OldPhone</EpName><State>NLN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$desktopGuid}\"><EpName>Desktop</EpName><State>NLN</State></PrivateEndpointData>" +
                            "</Data>"
                        ).toByteArray(),
                ),
            )
            withTimeout(1_000) {
                while (notification.sent.none { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }) yield()
            }
            val firstLogout = notification.sent.single { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }
            withTimeout(1_000) {
                client.sessions.first { it.map(AccountSession::id).toSet() == setOf(currentGuid, oldLocalGhost, desktopGuid) }
            }

            val manual = async { runCatching { client.logOutSession(oldLocalGhost) } }
            delay(30)
            // Provisional empty UBX hides the predecessor while background UUN is still pending.
            notification.deliver(MsnpCommand("UBX", parameters = listOf("1:$email"), payload = byteArrayOf()))
            withTimeout(1_000) { client.sessions.first { it.size == 1 } }
            notification.deliver(MsnpCommand("217", firstLogout.transactionId))

            withTimeout(1_000) {
                while (notification.sent.count { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" } < 2) yield()
            }
            val secondLogout = notification.sent.last { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }
            notification.deliver(MsnpCommand("217", secondLogout.transactionId))
            val failure = withTimeout(1_000) { manual.await() }.exceptionOrNull()
            assertTrue(requireNotNull(failure).message.orEmpty().contains("MSNP 217"))
        } finally {
            client.close()
        }
    }

    @Test fun manualLogoutStillSendsRequestWhenProvisionalEmptyUbxArrivesAfterBackgroundAck(): Unit = runBlocking {
        val store = org.aralozkaya.msngr.data.InMemoryLocalEndpointStore()
        val accountId = AccountIdentity.forServer(email, serverConfig, useMockServer = false).storageId
        val oldLocalGhost = "47474747-1111-4111-8111-111111111111"
        val currentGuid = "58585858-2222-4222-8222-222222222222"
        val desktopGuid = "69696969-3333-4333-8333-333333333333"
        store.record(accountId, oldLocalGhost)

        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            endpointId = { currentGuid },
            localEndpointStore = store,
            staleEndpointRetirementTimeoutMillis = 5_000L,
            staleEndpointRetirementDisappearanceTimeoutMillis = 100L,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList(), ownerDisplayName = "You") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            notification.deliver(
                MsnpCommand(
                    "UBX",
                    parameters = listOf("1:$email"),
                    payload = (
                        "<Data>" +
                            "<PrivateEndpointData id=\"{$currentGuid}\"><EpName>Phone</EpName><State>NLN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$oldLocalGhost}\"><EpName>OldPhone</EpName><State>NLN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$desktopGuid}\"><EpName>Desktop</EpName><State>NLN</State></PrivateEndpointData>" +
                            "</Data>"
                        ).toByteArray(),
                ),
            )
            withTimeout(1_000) {
                while (notification.sent.none { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }) yield()
            }
            val firstLogout = notification.sent.single { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }
            withTimeout(1_000) {
                client.sessions.first { it.map(AccountSession::id).toSet() == setOf(currentGuid, oldLocalGhost, desktopGuid) }
            }

            // Queue manual logout before delivering UUN OK so it deterministically waits on logoutMutex.
            val manual = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.logOutSession(oldLocalGhost) } }
            notification.deliver(MsnpCommand("UUN", firstLogout.transactionId, listOf("OK")))
            withTimeout(2_000) { client.awaitBackgroundRetirementAcknowledged(oldLocalGhost) }
            // Send only a provisional zero-byte UBX (no non-empty confirmation).
            notification.deliver(MsnpCommand("UBX", parameters = listOf("1:$email"), payload = byteArrayOf()))

            withTimeout(2_000) {
                while (notification.sent.count { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" } < 2) yield()
            }
            val secondLogout = notification.sent.last { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }
            notification.deliver(MsnpCommand("217", secondLogout.transactionId))
            val failure = withTimeout(1_000) { manual.await() }.exceptionOrNull()
            assertTrue(requireNotNull(failure).message.orEmpty().contains("MSNP 217"))
        } finally {
            client.close()
        }
    }

    @Test fun remoteLogoutClosesConnectionWithoutReportingConnectionLoss() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val client = sessionClient(notification)
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val event = async(start = CoroutineStart.UNDISPATCHED) { client.events.first() }
            notification.deliver(MsnpCommand("UBN", parameters = listOf("$email;{12345678-90ab-cdef-0123-456789abcdef}", "8", "4"),
                payload = "gtfo".toByteArray()))
            assertTrue(withTimeout(1_000) { event.await() } is MessengerEvent.SignedOut)
            assertTrue(client.sessions.value.isEmpty())
        } finally { client.close() }
    }

    @Test fun serverLogoutIsTerminalButMaintenanceCanReconnect() = runBlocking {
        for (reason in listOf("OTH", "SSD")) {
            val notification = ContractNotificationTransport(email)
            val client = sessionClient(notification)
            try {
                client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
                val event = async(start = CoroutineStart.UNDISPATCHED) { client.events.first() }
                notification.deliver(MsnpCommand("OUT", parameters = listOf(reason)))
                val received = withTimeout(1_000) { event.await() }
                assertTrue(if (reason == "OTH") received is MessengerEvent.SignedOut
                    else received is MessengerEvent.ConnectionLost)
            } finally { client.close() }
        }
    }

    @Test fun reconnectUsesFreshEndpointGuidAndPublishesMatchingMachineGuid() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList(), ownerDisplayName = "You") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val firstUsrGuid = notification.sent.last { it.verb == "USR" && it.parameters.getOrNull(1) == "S" }
                .parameters[4]
            val firstMachineGuid = notification.sent
                .mapNotNull { it.payload?.toString(Charsets.UTF_8) }
                .last { "<MachineGuid>" in it }
            assertTrue(firstMachineGuid.contains("<MachineGuid>$firstUsrGuid</MachineGuid>"))

            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val secondUsrGuid = notification.sent.last { it.verb == "USR" && it.parameters.getOrNull(1) == "S" }
                .parameters[4]
            val secondMachineGuid = notification.sent
                .mapNotNull { it.payload?.toString(Charsets.UTF_8) }
                .last { "<MachineGuid>" in it }
            assertTrue(firstUsrGuid != secondUsrGuid)
            assertTrue(secondMachineGuid.contains("<MachineGuid>$secondUsrGuid</MachineGuid>"))
        } finally {
            client.close()
        }
    }

    @Test fun cleanCloseSendsOutButRemoteSignOutAndConnectionLossDoNot() = runBlocking {
        val cleanTransport = ContractNotificationTransport(email)
        val cleanClient = sessionClient(cleanTransport)
        cleanClient.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
        cleanClient.close()
        assertEquals(listOf("OUT"), cleanTransport.gracefulCloseCommands.map(MsnpCommand::verb))

        val remoteTransport = ContractNotificationTransport(email)
        val remoteClient = sessionClient(remoteTransport)
        remoteClient.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
        val remoteEvent = async(start = CoroutineStart.UNDISPATCHED) { remoteClient.events.first() }
        remoteTransport.deliver(MsnpCommand("OUT", parameters = listOf("OTH")))
        assertTrue(withTimeout(1_000) { remoteEvent.await() } is MessengerEvent.SignedOut)
        assertTrue(remoteTransport.gracefulCloseCommands.isEmpty())

        val lostTransport = ContractNotificationTransport(email)
        val lostClient = sessionClient(lostTransport)
        lostClient.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
        val lostEvent = async(start = CoroutineStart.UNDISPATCHED) { lostClient.events.first() }
        lostTransport.disconnect(IOException("network dropped"))
        assertTrue(withTimeout(1_000) { lostEvent.await() } is MessengerEvent.ConnectionLost)
        lostClient.close()
        assertTrue(lostTransport.gracefulCloseCommands.isEmpty())
    }

    @Test fun supersededLocalEndpointFromPreviousSessionStaysListedUntilConfirmedAndCoordinatesLogout() = runBlocking {
        val store = org.aralozkaya.msngr.data.InMemoryLocalEndpointStore()
        val accountId = AccountIdentity.forServer(email, serverConfig, useMockServer = false).storageId
        val oldLocalGhost = "aaaaaaaa-1111-4111-8111-111111111111"
        val currentGuid = "bbbbbbbb-2222-4222-8222-222222222222"
        val desktopGuid = "cccccccc-3333-4333-8333-333333333333"
        store.record(accountId, oldLocalGhost)

        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            endpointId = { currentGuid },
            localEndpointStore = store,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList(), ownerDisplayName = "You") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            fun publish(ids: List<String>) = notification.deliver(
                MsnpCommand(
                    "UBX",
                    parameters = listOf("1:$email"),
                    payload = ("<Data>" + ids.joinToString("") {
                        "<PrivateEndpointData id=\"{$it}\"><EpName>$it</EpName><State>NLN</State></PrivateEndpointData>"
                    } + "</Data>").toByteArray(),
                ),
            )
            publish(listOf(currentGuid, oldLocalGhost, desktopGuid))

            withTimeout(1_000) {
                while (notification.sent.none { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }) yield()
            }
            val ghostLogout = notification.sent.single { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }
            assertEquals(listOf("$email;{$oldLocalGhost}", "4", "14"), ghostLogout.parameters)
            assertEquals("goawyplzthxbye", ghostLogout.payload?.toString(Charsets.UTF_8))
            // Keep still-listed predecessors visible and manually actionable while background retirement is in flight.
            withTimeout(1_000) {
                client.sessions.first { it.map(AccountSession::id).toSet() == setOf(currentGuid, oldLocalGhost, desktopGuid) }
            }
            // A 217 rejection leaves the unretired predecessor listed.
            notification.deliver(MsnpCommand("217", ghostLogout.transactionId))
            delay(30)
            assertEquals(setOf(currentGuid, oldLocalGhost, desktopGuid), client.sessions.value.map(AccountSession::id).toSet())

            // logOutOtherSessions checks the full server-reported list, including the predecessor.
            val logoutAll = async { runCatching { client.logOutOtherSessions() } }
            withTimeout(1_000) {
                while (notification.sent.count { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" } < 2) yield()
            }
            val secondGhostLogout = notification.sent.last { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }
            notification.deliver(MsnpCommand("217", secondGhostLogout.transactionId))
            val failed = withTimeout(1_000) { logoutAll.await() }.exceptionOrNull()
            assertTrue(requireNotNull(failed).message.orEmpty().contains("MSNP 217"))

            // Once both remote endpoints confirm logout and disappear from UBX, logOutOtherSessions succeeds and prunes history.
            val retryAll = async { client.logOutOtherSessions() }
            withTimeout(1_000) {
                while (notification.sent.count { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" } < 3) yield()
            }
            val thirdGhostLogout = notification.sent.last { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }
            notification.deliver(MsnpCommand("UUN", thirdGhostLogout.transactionId, listOf("OK")))
            publish(listOf(currentGuid, desktopGuid))
            withTimeout(1_000) {
                while (notification.sent.none { it.verb == "UUN" && it.parameters.first() == "$email;{$desktopGuid}" }) yield()
            }
            val desktopLogout = notification.sent.single { it.verb == "UUN" && it.parameters.first() == "$email;{$desktopGuid}" }
            notification.deliver(MsnpCommand("UUN", desktopLogout.transactionId, listOf("OK")))
            publish(listOf(currentGuid))
            withTimeout(1_000) { retryAll.await() }
            assertEquals(setOf(currentGuid), store.load(accountId))
        } finally {
            client.close()
        }
    }

    @Test fun staleEndpointRetirementTimeoutDoesNotTriggerConnectionLoss() = runBlocking {
        val store = org.aralozkaya.msngr.data.InMemoryLocalEndpointStore()
        val accountId = AccountIdentity.forServer(email, serverConfig, useMockServer = false).storageId
        val oldLocalGhost = "11111111-4444-4444-8444-111111111111"
        val currentGuid = "22222222-5555-4555-8555-555555555555"
        val desktopGuid = "33333333-6666-4666-8666-666666666666"
        store.record(accountId, oldLocalGhost)

        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            endpointId = { currentGuid },
            localEndpointStore = store,
            staleEndpointRetirementTimeoutMillis = 100L,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList(), ownerDisplayName = "You") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        val events = mutableListOf<MessengerEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.events.collect { events += it } }
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            notification.deliver(
                MsnpCommand(
                    "UBX",
                    parameters = listOf("1:$email"),
                    payload = (
                        "<Data>" +
                            "<PrivateEndpointData id=\"{$currentGuid}\"><EpName>Phone</EpName><State>NLN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$oldLocalGhost}\"><EpName>OldPhone</EpName><State>NLN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$desktopGuid}\"><EpName>Desktop</EpName><State>NLN</State></PrivateEndpointData>" +
                            "</Data>"
                        ).toByteArray(),
                ),
            )
            withTimeout(1_000) {
                while (notification.sent.none { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }) yield()
            }
            withTimeout(1_000) {
                client.sessions.first { it.map(AccountSession::id).toSet() == setOf(currentGuid, oldLocalGhost, desktopGuid) }
            }
            // Never reply to the retirement UUN; wait deterministically for retirement completion.
            withTimeout(2_000) { client.awaitBackgroundEndpointRetirements() }
            assertEquals(setOf(currentGuid, oldLocalGhost, desktopGuid), client.sessions.value.map(AccountSession::id).toSet())
            assertTrue(events.none { it is MessengerEvent.ConnectionLost })
        } finally {
            collector.cancel()
            client.close()
        }
    }

    @Test fun supersededReceiverCannotEraseNewSessionsStoredEndpoint() = runBlocking {
        val store = org.aralozkaya.msngr.data.InMemoryLocalEndpointStore()
        val accountId = AccountIdentity.forServer(email, serverConfig, useMockServer = false).storageId
        val firstGuid = "44444444-1111-4111-8111-111111111111"
        val secondGuid = "55555555-2222-4222-8222-222222222222"
        val desktopGuid = "66666666-3333-4333-8333-333333333333"
        var nextGuid = firstGuid

        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            endpointId = { nextGuid },
            localEndpointStore = store,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList(), ownerDisplayName = "You") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            // Queue a stale UBX for the first session just as replacement sign-in begins.
            notification.deliver(
                MsnpCommand(
                    "UBX",
                    parameters = listOf("1:$email"),
                    payload = (
                        "<Data>" +
                            "<PrivateEndpointData id=\"{$firstGuid}\"><EpName>OldPhone</EpName><State>NLN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$desktopGuid}\"><EpName>Desktop</EpName><State>NLN</State></PrivateEndpointData>" +
                            "</Data>"
                        ).toByteArray(),
                ),
            )
            nextGuid = secondGuid
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            assertEquals(setOf(firstGuid, secondGuid), store.load(accountId))
            // Deliver a valid publication for secondGuid (without firstGuid) and confirm only firstGuid is pruned.
            notification.deliver(
                MsnpCommand(
                    "UBX",
                    parameters = listOf("1:$email"),
                    payload = (
                        "<Data>" +
                            "<PrivateEndpointData id=\"{$secondGuid}\"><EpName>Phone</EpName><State>NLN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$desktopGuid}\"><EpName>Desktop</EpName><State>NLN</State></PrivateEndpointData>" +
                            "</Data>"
                        ).toByteArray(),
                ),
            )
            withTimeout(1_000) {
                client.sessions.first { it.map(AccountSession::id).toSet() == setOf(secondGuid, desktopGuid) }
            }
            assertEquals(setOf(secondGuid), store.load(accountId))
        } finally {
            client.close()
        }
    }

    @Test fun emptyOwnUbxDoesNotPrematurelyPruneSupersededLocalEndpoint(): Unit = runBlocking {
        val store = org.aralozkaya.msngr.data.InMemoryLocalEndpointStore()
        val accountId = AccountIdentity.forServer(email, serverConfig, useMockServer = false).storageId
        val oldLocalGhost = "dddddddd-4444-4444-8444-444444444444"
        val currentGuid = "eeeeeeee-5555-4555-8555-555555555555"
        val desktopGuid = "ffffffff-6666-4666-8666-666666666666"
        store.record(accountId, oldLocalGhost)

        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            endpointId = { currentGuid },
            localEndpointStore = store,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList(), ownerDisplayName = "You") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            // An empty UBX payload arrives before the full <Data> session list.
            notification.deliver(
                MsnpCommand("UBX", parameters = listOf("1:$email"), payload = byteArrayOf()),
            )
            delay(30)
            assertEquals(setOf(oldLocalGhost, currentGuid), store.load(accountId))

            fun publish(ids: List<String>) = notification.deliver(
                MsnpCommand(
                    "UBX",
                    parameters = listOf("1:$email"),
                    payload = ("<Data>" + ids.joinToString("") {
                        "<PrivateEndpointData id=\"{$it}\"><EpName>$it</EpName><State>NLN</State></PrivateEndpointData>"
                    } + "</Data>").toByteArray(),
                ),
            )
            publish(listOf(currentGuid, oldLocalGhost, desktopGuid))
            withTimeout(1_000) {
                while (notification.sent.none { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }) yield()
            }
            withTimeout(1_000) {
                client.sessions.first { it.map(AccountSession::id).toSet() == setOf(currentGuid, oldLocalGhost, desktopGuid) }
            }
            val ghostLogout = notification.sent.single { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }
            notification.deliver(MsnpCommand("UUN", ghostLogout.transactionId, listOf("OK")))
            publish(listOf(currentGuid, desktopGuid))
            withTimeout(1_000) {
                client.sessions.first { it.map(AccountSession::id).toSet() == setOf(currentGuid, desktopGuid) }
            }
        } finally {
            client.close()
        }
    }

    @Test fun optInSignOutSharesInFlightBackgroundRetirementWithoutDuplicateUun(): Unit = runBlocking {
        val store = org.aralozkaya.msngr.data.InMemoryLocalEndpointStore()
        val accountId = AccountIdentity.forServer(email, serverConfig, useMockServer = false).storageId
        val oldLocalGhost = "77777777-1111-4111-8111-111111111111"
        val currentGuid = "88888888-2222-4222-8222-222222222222"
        val desktopGuid = "99999999-3333-4333-8333-333333333333"
        store.record(accountId, oldLocalGhost)

        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            endpointId = { currentGuid },
            localEndpointStore = store,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList(), ownerDisplayName = "You") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        val repository = MessengerRepository(client, signOutOtherSessionsOnSignIn = { true })
        try {
            val login = async { repository.signIn(SignInRequest(email, password, serverConfig)) }
            withTimeout(1_000) { client.sessions.first { it.any(AccountSession::isCurrent) } }
            withTimeout(1_000) { while (notification.sent.none { it.verb == "CHG" }) yield() }
            fun publish(ids: List<String>) = notification.deliver(
                MsnpCommand(
                    "UBX",
                    parameters = listOf("1:$email"),
                    payload = ("<Data>" + ids.joinToString("") {
                        "<PrivateEndpointData id=\"{$it}\"><EpName>$it</EpName><State>NLN</State></PrivateEndpointData>"
                    } + "</Data>").toByteArray(),
                ),
            )
            publish(listOf(currentGuid, oldLocalGhost, desktopGuid))

            withTimeout(1_000) {
                while (notification.sent.none { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }) yield()
            }
            delay(50)
            assertEquals(
                1,
                notification.sent.count { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" },
            )
            val ghostLogout = notification.sent.single { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }
            notification.deliver(MsnpCommand("UUN", ghostLogout.transactionId, listOf("OK")))
            publish(listOf(currentGuid, desktopGuid))

            withTimeout(1_000) {
                while (notification.sent.none { it.verb == "UUN" && it.parameters.first() == "$email;{$desktopGuid}" }) yield()
            }
            val desktopLogout = notification.sent.single { it.verb == "UUN" && it.parameters.first() == "$email;{$desktopGuid}" }
            notification.deliver(MsnpCommand("UUN", desktopLogout.transactionId, listOf("OK")))
            publish(listOf(currentGuid))

            withTimeout(1_000) { login.await().getOrThrow() }
            assertTrue(repository.hasSignedInSession)
            assertEquals(
                1,
                notification.sent.count { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" },
            )
            assertEquals(setOf(currentGuid), store.load(accountId))
        } finally {
            repository.logout()
        }
    }

    @Test fun automaticLogoutCompletesWhenProviderSendsOnlyEmptyOwnUbx(): Unit = runBlocking {
        val store = org.aralozkaya.msngr.data.InMemoryLocalEndpointStore()
        val accountId = AccountIdentity.forServer(email, serverConfig, useMockServer = false).storageId
        val oldLocalGhost = "12121212-1111-4111-8111-111111111111"
        val currentGuid = "34343434-2222-4222-8222-222222222222"
        store.record(accountId, oldLocalGhost)

        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            endpointId = { currentGuid },
            localEndpointStore = store,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList(), ownerDisplayName = "You") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        val repository = MessengerRepository(client, signOutOtherSessionsOnSignIn = { true })
        try {
            val login = async { repository.signIn(SignInRequest(email, password, serverConfig)) }
            withTimeout(1_000) { client.sessions.first { it.any(AccountSession::isCurrent) } }
            withTimeout(1_000) { while (notification.sent.none { it.verb == "CHG" }) yield() }
            notification.deliver(
                MsnpCommand("UBX", parameters = listOf("1:$email"), payload = byteArrayOf()),
            )
            withTimeout(1_000) { login.await().getOrThrow() }
            assertTrue(repository.hasSignedInSession)
            assertTrue(client.sessions.value.single().isCurrent)
            assertTrue(notification.sent.none { it.verb == "UUN" })
            assertEquals(setOf(oldLocalGhost, currentGuid), store.load(accountId))
        } finally {
            repository.logout()
        }
    }

    @Test fun acknowledgedBackgroundRetirementWithoutDisappearanceAllowsFreshManualLogout(): Unit = runBlocking {
        val store = org.aralozkaya.msngr.data.InMemoryLocalEndpointStore()
        val accountId = AccountIdentity.forServer(email, serverConfig, useMockServer = false).storageId
        val oldLocalGhost = "abababab-1111-4111-8111-111111111111"
        val currentGuid = "cdcdcdcd-2222-4222-8222-222222222222"
        val desktopGuid = "efefefef-3333-4333-8333-333333333333"
        store.record(accountId, oldLocalGhost)

        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            endpointId = { currentGuid },
            localEndpointStore = store,
            staleEndpointRetirementTimeoutMillis = 100L,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList(), ownerDisplayName = "You") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            fun publish(ids: List<String>) = notification.deliver(
                MsnpCommand(
                    "UBX",
                    parameters = listOf("1:$email"),
                    payload = ("<Data>" + ids.joinToString("") {
                        "<PrivateEndpointData id=\"{$it}\"><EpName>$it</EpName><State>NLN</State></PrivateEndpointData>"
                    } + "</Data>").toByteArray(),
                ),
            )
            publish(listOf(currentGuid, oldLocalGhost, desktopGuid))

            withTimeout(1_000) {
                while (notification.sent.none { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }) yield()
            }
            val firstLogout = notification.sent.single { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }
            // Acknowledge UUN OK without removing the predecessor from UBX; let background retirement time out.
            notification.deliver(MsnpCommand("UUN", firstLogout.transactionId, listOf("OK")))
            withTimeout(2_000) { client.awaitBackgroundEndpointRetirements() }
            assertEquals(setOf(currentGuid, oldLocalGhost, desktopGuid), client.sessions.value.map(AccountSession::id).toSet())

            val manual = async { client.logOutSession(oldLocalGhost) }
            withTimeout(1_000) {
                while (notification.sent.count { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" } < 2) yield()
            }
            val secondLogout = notification.sent.last { it.verb == "UUN" && it.parameters.first() == "$email;{$oldLocalGhost}" }
            notification.deliver(MsnpCommand("UUN", secondLogout.transactionId, listOf("OK")))
            publish(listOf(currentGuid, desktopGuid))
            withTimeout(1_000) { manual.await() }
            assertEquals(setOf(currentGuid, desktopGuid), client.sessions.value.map(AccountSession::id).toSet())
        } finally {
            client.close()
        }
    }

    @Test fun backgroundRetirementCannotWriteToReplacementConnectionAfterSignIn(): Unit = runBlocking {
        val store = org.aralozkaya.msngr.data.InMemoryLocalEndpointStore()
        val accountId = AccountIdentity.forServer(email, serverConfig, useMockServer = false).storageId
        val oldLocalGhost = "13131313-1111-4111-8111-111111111111"
        val currentGuid = "24242424-2222-4222-8222-222222222222"
        val otherEmail = "other@example.com"
        val otherServerConfig = serverConfig.copy(mainServer = "replacement.example.com")
        store.record(accountId, oldLocalGhost)

        val base = ContractNotificationTransport(email)
        val uunInSend = CompletableDeferred<Unit>()
        val releaseUunSend = CompletableDeferred<Unit>()
        val connectionIndex = java.util.concurrent.atomic.AtomicInteger(0)
        val sendsByConnection = java.util.concurrent.CopyOnWriteArrayList<Pair<Int, MsnpCommand>>()
        var pausedFirstUun = false
        val notification = object : MsnpTransport by base {
            override suspend fun connect(host: String, port: Int, timeoutMillis: Int) {
                base.connect(host, port, timeoutMillis)
                connectionIndex.incrementAndGet()
            }

            override suspend fun send(command: MsnpCommand) {
                val idx = connectionIndex.get()
                if (!pausedFirstUun && command.verb == "UUN" && command.parameters.firstOrNull() == "$email;{$oldLocalGhost}") {
                    pausedFirstUun = true
                    sendsByConnection += idx to command
                    base.send(command)
                    uunInSend.complete(Unit)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { releaseUunSend.await() }
                    return
                }
                sendsByConnection += idx to command
                base.send(command)
            }
        }
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            endpointId = { currentGuid },
            localEndpointStore = store,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList(), ownerDisplayName = "You") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            base.deliver(
                MsnpCommand(
                    "UBX",
                    parameters = listOf("1:$email"),
                    payload = (
                        "<Data>" +
                            "<PrivateEndpointData id=\"{$currentGuid}\"><EpName>Phone</EpName><State>NLN</State></PrivateEndpointData>" +
                            "<PrivateEndpointData id=\"{$oldLocalGhost}\"><EpName>OldPhone</EpName><State>NLN</State></PrivateEndpointData>" +
                            "</Data>"
                        ).toByteArray(),
                ),
            )
            withTimeout(1_000) { uunInSend.await() }

            val replacementSignIn = async { client.signIn(SignInRequest(otherEmail, password, otherServerConfig)) }
            delay(50)
            // connect() must wait on sendMutex until the in-flight UUN write completes.
            assertEquals(1, connectionIndex.get())

            releaseUunSend.complete(Unit)
            withTimeout(2_000) { replacementSignIn.await().getOrThrow() }
            assertTrue(connectionIndex.get() >= 2)
            val replacementSends = sendsByConnection.filter { (idx, _) -> idx >= 2 }.map { it.second }
            assertTrue(
                "Expected no stale UUN on replacement connection, got $replacementSends",
                replacementSends.none { cmd ->
                    cmd.verb == "UUN" ||
                        cmd.parameters.any { it.contains(oldLocalGhost, ignoreCase = true) || it.contains(email, ignoreCase = true) }
                },
            )
        } finally {
            releaseUunSend.complete(Unit)
            client.close()
        }
    }

    @Test fun signInFailureAfterUsrOkSendsGracefulOut() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> throw IOException("address book unavailable") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        val result = client.signIn(SignInRequest(email, password, serverConfig))
        assertTrue(result.isFailure)
        assertEquals(listOf("OUT"), notification.gracefulCloseCommands.map(MsnpCommand::verb))
    }

    @Test fun desktopPresenceChangesUpdateOwnPresenceWithoutRePublishingChg() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { "Phone" },
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList(), ownerDisplayName = "You") },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            useRoamingProfile = { false },
        )
        val account = AccountIdentity.forServer(email, serverConfig, useMockServer = false)
        val ownPresenceEvents = Channel<MessengerEvent.OwnPresenceChanged>(Channel.UNLIMITED)
        val contactPresenceEvents = mutableListOf<MessengerEvent.PresenceChanged>()
        val collector = launch(Dispatchers.Unconfined) {
            client.events.collect { event ->
                when (event) {
                    is MessengerEvent.OwnPresenceChanged -> ownPresenceEvents.send(event)
                    is MessengerEvent.PresenceChanged -> contactPresenceEvents += event
                    else -> Unit
                }
            }
        }
        try {
            client.signIn(SignInRequest(email, password, serverConfig, Presence.Online)).getOrThrow()
            val initialChgCount = notification.sent.count { it.verb == "CHG" }

            // Desktop changes to Busy, then duplicate Busy, then BRB (Away), HDN (Offline), NLN (Online).
            notification.deliver(MsnpCommand("NLN", parameters = listOf("BSY", "1:$email", "You", "0:0", "0")))
            assertEquals(
                MessengerEvent.OwnPresenceChanged(account, Presence.Busy),
                withTimeout(1_000) { ownPresenceEvents.receive() },
            )
            assertEquals(Presence.Busy, client.sessions.value.single().presence)

            notification.deliver(MsnpCommand("NLN", parameters = listOf("BSY", "1:$email", "You", "0:0", "0")))
            notification.deliver(MsnpCommand("NLN", parameters = listOf("BRB", "1:$email", "You", "0:0", "0")))
            assertEquals(
                MessengerEvent.OwnPresenceChanged(account, Presence.Away),
                withTimeout(1_000) { ownPresenceEvents.receive() },
            )

            notification.deliver(MsnpCommand("NLN", parameters = listOf("HDN", "1:$email", "You", "0:0", "0")))
            assertEquals(
                MessengerEvent.OwnPresenceChanged(account, Presence.Offline),
                withTimeout(1_000) { ownPresenceEvents.receive() },
            )

            notification.deliver(MsnpCommand("NLN", parameters = listOf("NLN", "1:$email", "You", "0:0", "0")))
            assertEquals(
                MessengerEvent.OwnPresenceChanged(account, Presence.Online),
                withTimeout(1_000) { ownPresenceEvents.receive() },
            )

            // Unknown status code or another endpoint's FLN must not mark this session offline.
            notification.deliver(MsnpCommand("NLN", parameters = listOf("UNKNOWN", "1:$email", "You", "0:0", "0")))
            notification.deliver(
                MsnpCommand("FLN", parameters = listOf("1:$email;{12345678-90ab-cdef-0123-456789abcdef}")),
            )
            notification.deliver(MsnpCommand("NLN", parameters = listOf("BSY", "1:$email", "You", "0:0", "0")))
            assertEquals(
                MessengerEvent.OwnPresenceChanged(account, Presence.Busy),
                withTimeout(1_000) { ownPresenceEvents.receive() },
            )

            // Account-wide FLN transitions own presence to Offline without emitting a contact event.
            notification.deliver(MsnpCommand("FLN", parameters = listOf("1:$email")))
            assertEquals(
                MessengerEvent.OwnPresenceChanged(account, Presence.Offline),
                withTimeout(1_000) { ownPresenceEvents.receive() },
            )

            // Switch back to Busy from desktop and verify a local picture change preserves Busy in CHG.
            notification.deliver(MsnpCommand("NLN", parameters = listOf("BSY", "1:$email", "You", "0:0", "0")))
            assertEquals(
                MessengerEvent.OwnPresenceChanged(account, Presence.Busy),
                withTimeout(1_000) { ownPresenceEvents.receive() },
            )
            assertEquals(initialChgCount, notification.sent.count { it.verb == "CHG" })
            assertTrue(contactPresenceEvents.isEmpty())

            client.changeDisplayPicture(mockDisplayPictureBytes())
            assertEquals(Presence.Busy.msnpCode, notification.sent.last { it.verb == "CHG" }.parameters.first())
        } finally {
            collector.cancel()
            client.close()
        }
    }

    private val email = MockServerData.ACCOUNT_EMAIL
    private val password = MockServerData.ACCOUNT_PASSWORD
    private val contact = MockServerData.contacts().first().let {
        it.copy(id = it.email.lowercase(), unreadCount = 0, presence = Presence.Offline)
    }
    private val serverConfig = ServerPresets.resolveForProvider(
        ProviderOptions.ESCARGOT,
        ServerOverrides(),
    )

    @Test fun initialPresenceIsSilentForBothIlnAndNlnButLaterSignInsAreReported() = runBlocking {
        val h = PresenceHarness()
        try {
            h.signIn()
            h.announce("ILN", Presence.Busy)
            h.announce("NLN", Presence.Online)
            h.completeSync()
            assertTrue(h.presenceEvents.isEmpty())

            h.offline()
            h.announce("NLN", Presence.Online)
            h.announce("NLN", Presence.Online)
            assertEquals(listOf(Presence.Offline, Presence.Online), h.presenceEvents.map { it.presence })
        } finally { h.close() }
    }

    @Test fun reconnectDoesNotRepeatUnchangedOnlineAnnouncements() = runBlocking {
        val h = PresenceHarness()
        try {
            h.signIn()
            h.announce("ILN", Presence.Online)
            h.completeSync()
            for (verb in listOf("NLN", "ILN")) {
                h.disconnect()
                h.signIn()
                h.announce(verb, Presence.Online)
                h.announce(verb, Presence.Online)
                h.completeSync()
                h.announce("NLN", Presence.Online)
            }
            assertTrue(h.presenceEvents.isEmpty())
        } finally { h.close() }
    }

    @Test fun presenceEventsKeepBothStatusesForEveryTransition() = runBlocking {
        for (previous in Presence.entries) {
            for (next in Presence.entries) {
                val h = PresenceHarness()
                try {
                    h.signIn()
                    h.announce("ILN", previous)
                    h.completeSync()
                    if (next == Presence.Offline) h.offline() else h.announce("NLN", next)
                    val expected = if (previous == next) emptyList() else listOf(
                        MessengerEvent.PresenceChanged(contact.id, next, previous),
                    )
                    assertEquals("$previous -> $next", expected, h.presenceEvents)
                } finally { h.close() }
            }
        }
    }

    @Test fun reconnectPresenceEventsKeepTheLastObservedStatus() = runBlocking {
        for (verb in listOf("ILN", "NLN")) {
            for (previous in Presence.entries) {
                val next = if (previous == Presence.Busy) Presence.Away else Presence.Busy
                val h = PresenceHarness()
                try {
                    h.signIn()
                    h.announce("ILN", previous)
                    h.completeSync()
                    h.disconnect()
                    h.signIn()
                    h.announce(verb, next)
                    h.completeSync()
                    assertEquals(
                        listOf(MessengerEvent.PresenceChanged(contact.id, next, previous)),
                        h.presenceEvents,
                    )
                } finally { h.close() }
            }
        }
    }

    @Test fun reconnectReportsOnlyContactsWhoChangedFromOfflineToOnlineDuringTheOutage() = runBlocking {
        for (verb in listOf("ILN", "NLN")) {
            val h = PresenceHarness()
            try {
                h.signIn()
                h.announce("ILN", Presence.Online)
                h.completeSync()
                h.disconnect()
                h.signIn()
                h.announce(verb, Presence.Online)
                h.announce(verb, Presence.Online, h.otherContact.id)
                h.announce("NLN", Presence.Online, h.otherContact.id)
                h.completeSync()
                assertEquals(
                    listOf(MessengerEvent.PresenceChanged(h.otherContact.id, Presence.Online, Presence.Offline)),
                    h.presenceEvents,
                )
            } finally { h.close() }
        }
    }

    @Test fun failedReconnectKeepsPresenceForTheNextAttempt() = runBlocking {
        val h = PresenceHarness()
        try {
            h.signIn()
            h.announce("ILN", Presence.Online)
            h.completeSync()
            h.disconnect()
            h.notification.failNextChg()
            assertTrue(h.client.signIn(SignInRequest(email, password, serverConfig)).isFailure)
            assertTrue(h.client.contacts.value.isEmpty())
            h.signIn()
            h.announce("NLN", Presence.Online)
            h.announce("ILN", Presence.Online, h.otherContact.id)
            h.completeSync()
            assertEquals(
                listOf(MessengerEvent.PresenceChanged(h.otherContact.id, Presence.Online, Presence.Offline)),
                h.presenceEvents,
            )
        } finally { h.close() }
    }

    @Test fun contactAbsentFromRestoredPresenceCanNotifyWhenTheyLaterComeOnline() = runBlocking {
        val h = PresenceHarness()
        try {
            h.signIn()
            h.announce("ILN", Presence.Online)
            h.completeSync()
            h.disconnect()
            h.signIn()
            h.completeSync() // Offline contacts need not receive an explicit FLN.
            h.announce("NLN", Presence.Online)
            assertEquals(listOf(MessengerEvent.PresenceChanged(contact.id, Presence.Online, Presence.Offline)), h.presenceEvents)

            // Keep that observation through another reconnect too.
            h.disconnect()
            h.signIn()
            h.announce("NLN", Presence.Online)
            h.completeSync()
            assertEquals(1, h.presenceEvents.size)
        } finally { h.close() }
    }

    @Test fun reconnectDoesNotAssumeNewRosterContactsWerePreviouslyOffline() = runBlocking {
        val h = PresenceHarness()
        try {
            h.signIn()
            h.completeSync()
            h.disconnect()
            val newContact = contact.copy(id = "new@example.com", email = "new@example.com")
            h.roster = h.roster + newContact
            h.signIn()
            h.announce("NLN", Presence.Online, newContact.id)
            h.completeSync()
            assertTrue(h.presenceEvents.isEmpty())
            h.offline(newContact.id)
            h.announce("NLN", Presence.Online, newContact.id)
            assertEquals(listOf(Presence.Offline, Presence.Online), h.presenceEvents.map { it.presence })
        } finally { h.close() }
    }

    @Test fun logoutRemoteSignOutAndAccountChangesStartWithSilentPresenceAgain() = runBlocking {
        for (reset in listOf("logout", "remote", "account", "server")) {
            val h = PresenceHarness()
            try {
                h.signIn()
                h.completeSync()
                val request = when (reset) {
                    "account" -> SignInRequest("other@example.com", password, serverConfig)
                    "server" -> SignInRequest(email, password, serverConfig.copy(mainServer = "other.example.com"))
                    else -> {
                        if (reset == "remote") h.notification.deliver(MsnpCommand("OUT", parameters = listOf("OTH")))
                        else h.client.close()
                        SignInRequest(email, password, serverConfig)
                    }
                }
                h.client.signIn(request).getOrThrow()
                h.announce("NLN", Presence.Online)
                h.completeSync()
                assertTrue("Initial presence after $reset must be silent", h.presenceEvents.isEmpty())
            } finally { h.close() }
        }
    }

    private inner class PresenceHarness {
        private val job = SupervisorJob()
        // Run received commands and event collection to completion without timing-based waits.
        private val scope = CoroutineScope(job + Dispatchers.Unconfined)
        val notification = ContractNotificationTransport(email)
        val otherContact = contact.copy(id = "other-contact@example.com", email = "other-contact@example.com")
        var roster = listOf(contact, otherContact)
        val client = LiveMsnp18Client(
            scope = scope,
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(roster) },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            initialContactPictureRefreshDelayMillis = 60_000,
        )
        val presenceEvents = mutableListOf<MessengerEvent.PresenceChanged>()

        init {
            scope.launch { client.events.collect { if (it is MessengerEvent.PresenceChanged) presenceEvents += it } }
        }

        suspend fun signIn() { client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow() }
        fun announce(verb: String, presence: Presence, id: String = contact.id) {
            val parameters = listOf(presence.msnpCode, "1:$id") +
                (if (verb == "ILN") listOf("1") else emptyList()) + listOf("Contact", "0:0", "0")
            notification.deliver(MsnpCommand(verb, parameters = parameters))
        }
        fun offline(id: String = contact.id) {
            notification.deliver(MsnpCommand("FLN", parameters = listOf("1:$id")))
        }
        fun completeSync() {
            notification.deliver(MsnpCommand("MSG", parameters = listOf("Hotmail", "Hotmail"),
                payload = "Content-Type: text/x-msmsgsinitialmdatanotification\r\n\r\nMail-Data: <MD/>".toByteArray()))
        }
        fun disconnect() { notification.disconnect(IOException("Connection interrupted")) }
        fun close() { client.close(); job.cancel() }
    }

    @Test
    fun eachSignInPublishesTheCurrentDeviceName() = runBlocking {
        val notification = ContractNotificationTransport(email)
        var deviceName = "Aral's phone & tablet"
        val client = LiveMsnp18Client(
            transport = notification,
            endpointName = { deviceName },
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile() },
        )
        fun endpointAnnouncements() = notification.sent
            .mapNotNull { it.payload?.toString(Charsets.UTF_8) }
            .filter { it.contains("<PrivateEndpointData>") }
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            assertTrue(endpointAnnouncements().single()
                .contains("<EpName>Aral&apos;s phone &amp; tablet</EpName>"))

            client.signIn(SignInRequest("another@example.com", password, serverConfig)).getOrThrow()
            assertEquals(endpointAnnouncements().first(), endpointAnnouncements().last())

            deviceName = "Renamed téléphone"
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val announcements = endpointAnnouncements()
            assertEquals(3, announcements.size)
            assertTrue(announcements.last().contains("<EpName>Renamed téléphone</EpName>"))
        } finally {
            client.close()
        }
    }

    @Test
    fun notificationDisconnectPublishesConnectionLost() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transport = notification,
            authenticateSso = { _, _, _, _, _ ->
                SsoToken(
                    ticket = "messenger-ticket",
                    response = "rps-proof",
                    contactsTicket = "t=address-book-ticket&p=",
                    storageTicket = "t=storage-ticket&p=",
                )
            },
            fetchAddressBook = { _, _, _ ->
                AddressBookSnapshot(emptyList(), ownerDisplayName = "Server User")
            },
            fetchStorageProfile = { _, _ -> StorageProfile() },
        )

        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val lostEvent = async(start = CoroutineStart.UNDISPATCHED) {
                client.events.first { it is MessengerEvent.ConnectionLost }
            }

            notification.disconnect(IOException("Broken pipe"))

            val event = withTimeout(1_000) { lostEvent.await() }
            assertTrue(event is MessengerEvent.ConnectionLost)
            assertEquals("Broken pipe", (event as MessengerEvent.ConnectionLost).reason)
        } finally {
            client.close()
        }
    }

    @Test
    fun failedPictureAdvertisementRetriesWithoutUploadingStorageTwice() = runBlocking {
        val notification = ContractNotificationTransport(email)
        var uploads = 0
        var storedBytes: ByteArray? = null
        val client = LiveMsnp18Client(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transport = notification,
            authenticateSso = { _, _, _, _, _ ->
                SsoToken(
                    ticket = "mock-messenger-ticket",
                    response = "mock-rps-proof",
                    contactsTicket = "t=mock-address-book-ticket&p=",
                    storageTicket = "t=mock-storage-ticket&p=",
                )
            },
            fetchAddressBook = { _, _, _ ->
                AddressBookSnapshot(emptyList(), ownerDisplayName = "Mock Server User")
            },
            fetchStorageProfile = { _, _ -> StorageProfile(photoResourceId = "mock!205",
                displayPictureUrl = storedBytes?.let { "https://example.test/tile" }) },
            fetchDisplayPicture = { _, _ -> storedBytes },
            updateStorageDisplayPicture = { _, _, _, bytes -> uploads++; storedBytes = bytes.copyOf() },
        )

        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val bytes = mockDisplayPictureBytes()
            notification.failNextChg()

            assertTrue(runCatching { client.changeDisplayPicture(bytes) }.isFailure)
            assertEquals(1, uploads)

            client.changeDisplayPicture(bytes)
            assertEquals(1, uploads)
            val advertised = MsnDisplayPicture.parse(
                notification.sent.last { it.verb == "CHG" }.parameters[2],
            )
            assertTrue(requireNotNull(advertised).matches(bytes))
        } finally {
            client.close()
        }
    }

    @Test
    fun removingPictureUpdatesStorageBeforePresenceAndAllowsCreatingANewPicture() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val bytes = mockDisplayPictureBytes()
        var removalFailure: Exception? = IOException("storage rejected removal")
        var removals = 0
        var creations = 0
        var updates = 0
        var photoId: String? = "mock!205"
        val client = LiveMsnp18Client(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transport = notification,
            authenticateSso = { _, _, _, _, _ ->
                SsoToken(
                    ticket = "mock-messenger-ticket",
                    response = "mock-rps-proof",
                    contactsTicket = "t=mock-address-book-ticket&p=",
                    storageTicket = "t=mock-storage-ticket&p=",
                )
            },
            fetchAddressBook = { _, _, _ ->
                AddressBookSnapshot(emptyList(), ownerDisplayName = "Mock Server User")
            },
            fetchDisplayPicture = { _, _ -> bytes },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "mock!106",
                    expressionProfileResourceId = "mock!118",
                    photoResourceId = photoId,
                    displayPictureUrl = photoId?.let { "https://mock-images.example/profile.png" },
                )
            },
            updateStorageDisplayPicture = { _, _, _, _ -> updates++ },
            createStorageDisplayPicture = { host, ticket, profileResourceId, image ->
                assertEquals(serverConfig.storageServer, host)
                assertEquals("t=mock-storage-ticket&p=", ticket)
                assertEquals("mock!106", profileResourceId)
                assertArrayEquals(bytes, image)
                creations++
                photoId = "mock!206"
                "mock!206"
            },
            removeStorageDisplayPicture = {
                    host,
                    ticket,
                    expressionProfileResourceId,
                    photoResourceId,
                ->
                assertEquals(serverConfig.storageServer, host)
                assertEquals("t=mock-storage-ticket&p=", ticket)
                assertEquals("mock!118", expressionProfileResourceId)
                assertEquals("mock!205", photoResourceId)
                removals++
                removalFailure?.let { throw it }
                photoId = null
            },
        )

        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val commandCountBeforeRemoval = notification.sent.size

            assertTrue(runCatching { client.changeDisplayPicture(null) }.isFailure)
            assertEquals(1, removals)
            assertEquals(commandCountBeforeRemoval, notification.sent.size)

            removalFailure = null
            client.changeDisplayPicture(null)
            assertEquals(2, removals)
            assertEquals("0", notification.sent.last { it.verb == "CHG" }.parameters[2])

            client.changeDisplayPicture(bytes)
            assertEquals(1, creations)
            assertEquals(0, updates)
            val advertised = MsnDisplayPicture.parse(
                notification.sent.last { it.verb == "CHG" }.parameters[2],
            )
            assertTrue(requireNotNull(advertised).matches(bytes))
        } finally {
            client.close()
        }
    }

    @Test
    fun staticStorageCannotOverwriteAnAnimatedObjectThatArrivesDuringRefresh() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val gif = requireNotNull(javaClass.getResourceAsStream("/animated-profile/two-frame.gif"))
            .use { it.readBytes() }
        val stalePng = mockDisplayPictureBytes()
        val newPng = stalePng + byteArrayOf(1, 2, 3)
        val storageStarted = CompletableDeferred<Unit>()
        val releaseStorage = CompletableDeferred<Unit>()
        var storageReads = 0
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(listOf(contact),
                contactStorageIds = mapOf(contact.id to "stored-contact")) },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            fetchDisplayPicture = { url, _ -> when {
                url.endsWith("/small") -> byteArrayOf(1)
                url.endsWith("/static") -> {
                    storageReads++
                    storageStarted.complete(Unit)
                    releaseStorage.await()
                    stalePng
                }
                url.endsWith("animated.gif") -> gif
                url.endsWith("new.png") -> newPng
                else -> null
            } },
            initialContactPictureRefreshDelayMillis = 60_000,
        )
        fun announce(bytes: ByteArray, url: String) = notification.deliver(MsnpCommand("NLN",
            parameters = listOf("NLN", "1:${contact.email}", "Contact", Msnp18Protocol.CLIENT_IDENTITY,
                MsnDisplayPicture.create(contact.email, bytes).copy(url1 = url).toEncodedValue())))
        try {
            client.setAppInForeground(false)
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val refresh = async { client.refreshContactPicture(contact.id) }
            withTimeout(1_000) { storageStarted.await() }
            announce(gif, "https://images.example/animated.gif")
            val animatedUri = withTimeout(1_000) {
                client.contacts.first { it.single().avatarUri?.startsWith("data:image/gif;") == true }
                    .single().avatarUri
            }
            releaseStorage.complete(Unit)
            refresh.await()
            assertEquals(animatedUri, client.contacts.value.single().avatarUri)
            client.refreshContactPicture(contact.id)
            assertEquals(animatedUri, client.contacts.value.single().avatarUri)
            assertEquals(2, storageReads)

            // A newly advertised picture must still replace the GIF normally.
            announce(newPng, "https://images.example/new.png")
            withTimeout(1_000) {
                client.contacts.first { it.single().avatarUri?.startsWith("data:image/png;") == true }
            }
            Unit
        } finally {
            releaseStorage.complete(Unit)
            client.close()
        }
    }

    @Test
    fun staticStorageCannotOverwriteTheVerifiedOriginalPngDuringRefresh() =
        checkVerifiedAvatarRefresh(mockDisplayPictureBytes(), expectCleared = false)

    @Test
    fun forcedRefreshAcceptsAClearOnlyWhenTheVerifiedAnnouncementIsUnchanged() =
        checkVerifiedAvatarRefresh(ClearedUserTile.bytes(), expectCleared = true)

    private fun checkVerifiedAvatarRefresh(tile: ByteArray, expectCleared: Boolean) = runBlocking {
        val notification = ContractNotificationTransport(email)
        val original = mockDisplayPictureBytes() + byteArrayOf(1, 2, 3)
        val storageStarted = CompletableDeferred<Unit>()
        val releaseStorage = CompletableDeferred<Unit>()
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(listOf(contact),
                contactStorageIds = mapOf(contact.id to "stored-contact")) },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            fetchDisplayPicture = { url, _ -> when {
                url.endsWith("/small") -> byteArrayOf(1)
                url.endsWith("/static") -> { storageStarted.complete(Unit); releaseStorage.await(); tile }
                url.endsWith("original.png") -> original
                else -> null
            } },
            initialContactPictureRefreshDelayMillis = 60_000,
        )
        try {
            client.setAppInForeground(false)
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val refresh = async { client.refreshContactPicture(contact.id) }
            withTimeout(1_000) { storageStarted.await() }
            notification.deliver(MsnpCommand("NLN", parameters = listOf("NLN", "1:${contact.email}", "Contact",
                Msnp18Protocol.CLIENT_IDENTITY, MsnDisplayPicture.create(contact.email, original)
                    .copy(url1 = "https://images.example/original.png").toEncodedValue())))
            val uri = withTimeout(1_000) {
                client.contacts.first { it.single().avatarUri?.endsWith(MsnBase64.encode(original)) == true }.single().avatarUri
            }
            releaseStorage.complete(Unit); refresh.await()
            assertEquals(uri, client.contacts.value.single().avatarUri)
            client.refreshContactPicture(contact.id)
            assertEquals(if (expectCleared) null else uri, client.contacts.value.single().avatarUri)
        } finally { releaseStorage.complete(Unit); client.close() }
    }

    @Test
    fun cachedPictureIsImmediateAndRemoteRelogRefreshStartsImmediately() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val cachedBytes = mockDisplayPictureBytes()
        val updatedBytes = cachedBytes + byteArrayOf(9, 8, 7)
        val cachedPicture = MsnDisplayPicture.create(contact.email, cachedBytes)
        val updatedPicture = MsnDisplayPicture.create(contact.email, updatedBytes)
            .copy(url1 = "https://mock-images.example/updated.png")
        val cache = RecordingContactDisplayPictureCache(
            cached = CachedContactDisplayPicture(cachedPicture, cachedBytes),
        )
        val fetchStarted = CompletableDeferred<String>()
        val releaseFetch = CompletableDeferred<Unit>()
        val client = LiveMsnp18Client(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transport = notification,
            authenticateSso = { _, _, _, _, _ ->
                SsoToken(
                    ticket = "mock-messenger-ticket",
                    response = "mock-rps-proof",
                    contactsTicket = "t=mock-address-book-ticket&p=",
                    storageTicket = "t=mock-storage-ticket&p=",
                )
            },
            fetchAddressBook = { _, _, _ ->
                AddressBookSnapshot(listOf(contact), ownerDisplayName = "Mock Server User")
            },
            fetchDisplayPicture = { url, _ ->
                fetchStarted.complete(url)
                releaseFetch.await()
                updatedBytes
            },
            fetchStorageProfile = { _, _ -> StorageProfile(photoResourceId = "mock!205") },
            contactDisplayPictureCache = cache,
        )

        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val cachedUri = requireNotNull(client.contacts.value.single().avatarUri)
            assertTrue(cachedUri.startsWith("data:image/png;base64,"))

            notification.deliver(MsnpCommand("FLN", parameters = listOf(contact.email)))
            withTimeout(1_000) {
                client.contacts.first { it.single().presence == Presence.Offline }
            }
            notification.deliver(
                MsnpCommand(
                    "NLN",
                    parameters = listOf(
                        "NLN",
                        "1:${contact.email}",
                        "Mock%20Contact",
                        Msnp18Protocol.CLIENT_IDENTITY,
                        updatedPicture.toEncodedValue(),
                    ),
                ),
            )

            assertEquals("https://mock-images.example/updated.png", withTimeout(1_000) { fetchStarted.await() })
            assertEquals(cachedUri, client.contacts.value.single().avatarUri)
            releaseFetch.complete(Unit)
            val refreshed = withTimeout(1_000) {
                client.contacts.first { it.single().avatarUri != cachedUri }.single()
            }
            assertTrue(refreshed.avatarUri.orEmpty().startsWith("data:image/png;base64,"))
            withTimeout(1_000) {
                while (cache.stored?.picture?.sha1d != updatedPicture.sha1d) {
                    kotlinx.coroutines.yield()
                }
            }
            assertArrayEquals(updatedBytes, cache.stored?.bytes)
        } finally {
            releaseFetch.complete(Unit)
            client.close()
        }
    }

    @Test
    fun explicitPictureRemovalClearsUiAndCacheWhileMissingMetadataDoesNot() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val cachedBytes = mockDisplayPictureBytes()
        val replacementBytes = cachedBytes + byteArrayOf(3, 2, 1)
        val cachedPicture = MsnDisplayPicture.create(contact.email, cachedBytes)
        val cache = RecordingContactDisplayPictureCache(
            cached = CachedContactDisplayPicture(cachedPicture, cachedBytes),
        )
        val storageId = "11111111-2222-3333-4444-555555555555"
        val storedTile = AtomicReference(cachedBytes)
        val client = LiveMsnp18Client(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transport = notification,
            authenticateSso = { _, _, _, _, _ ->
                SsoToken(
                    ticket = "mock-messenger-ticket",
                    response = "mock-rps-proof",
                    contactsTicket = "t=mock-address-book-ticket&p=",
                    storageTicket = "t=mock-storage-ticket&p=",
                )
            },
            fetchAddressBook = { _, _, _ ->
                AddressBookSnapshot(
                    contacts = listOf(contact),
                    ownerDisplayName = "Mock Server User",
                    contactStorageIds = mapOf(contact.id to storageId),
                )
            },
            fetchDisplayPicture = { url, _ ->
                storedTile.get().takeIf { "/storage/usertile/$storageId/" in url }
            },
            fetchStorageProfile = { _, _ -> StorageProfile(photoResourceId = "mock!205") },
            contactDisplayPictureCache = cache,
            contactTilePollIntervalMillis = 20,
            initialContactPictureRefreshDelayMillis = 60_000,
        )

        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val cachedUri = requireNotNull(client.contacts.value.single().avatarUri)

            notification.deliver(
                MsnpCommand(
                    "NLN",
                    parameters = listOf(
                        "NLN",
                        "1:${contact.email}",
                        "Mock%20Contact",
                        Msnp18Protocol.CLIENT_IDENTITY,
                    ),
                ),
            )
            withTimeout(1_000) {
                client.contacts.first { it.single().presence == Presence.Online }
            }
            assertEquals(cachedUri, client.contacts.value.single().avatarUri)
            assertEquals(null, cache.removedContactEmail)

            notification.deliver(
                MsnpCommand(
                    "NLN",
                    parameters = listOf(
                        "NLN",
                        "1:${contact.email}",
                        "Mock%20Contact",
                        Msnp18Protocol.CLIENT_IDENTITY,
                        "0",
                    ),
                ),
            )

            withTimeout(1_000) {
                client.contacts.first { it.single().avatarUri == null }
                while (cache.removedContactEmail == null) yield()
            }
            assertEquals(contact.email, cache.removedContactEmail)

            // A stale user-tile response must not resurrect the just-removed cached picture.
            delay(100)
            assertEquals(null, client.contacts.value.single().avatarUri)

            // Polling must still discover a genuinely new picture if its bytes later change.
            storedTile.set(replacementBytes)
            val replacementUri = withTimeout(1_000) {
                client.contacts.first { it.single().avatarUri != null }.single().avatarUri
            }
            assertTrue(replacementUri.orEmpty().startsWith("data:image/png;base64,"))
            assertTrue(replacementUri != cachedUri)
        } finally {
            client.close()
        }
    }

    @Test
    fun initialPictureDownloadsStartTogetherAsPresenceArrives() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val contacts = (1..4).map { index ->
            val contactEmail = "contact$index@example.com"
            contact.copy(
                id = contactEmail,
                email = contactEmail,
                nickname = "Contact $index",
            )
        }
        val pictureBytes = mockDisplayPictureBytes()
        val startedDownloads = AtomicInteger()
        val releaseDownloads = CompletableDeferred<Unit>()
        val client = LiveMsnp18Client(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transport = notification,
            authenticateSso = { _, _, _, _, _ ->
                SsoToken(
                    ticket = "mock-messenger-ticket",
                    response = "mock-rps-proof",
                    contactsTicket = "t=mock-address-book-ticket&p=",
                    storageTicket = "t=mock-storage-ticket&p=",
                )
            },
            fetchAddressBook = { _, _, _ ->
                AddressBookSnapshot(contacts, ownerDisplayName = "Mock Server User")
            },
            fetchDisplayPicture = { _, _ ->
                startedDownloads.incrementAndGet()
                releaseDownloads.await()
                pictureBytes
            },
            fetchStorageProfile = { _, _ -> StorageProfile(photoResourceId = "mock!205") },
        )

        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            contacts.forEach { initialContact ->
                val picture = MsnDisplayPicture.create(initialContact.email, pictureBytes)
                    .copy(url1 = "https://mock-images.example/${initialContact.id}.png")
                notification.deliver(
                    MsnpCommand(
                        "NLN",
                        parameters = listOf(
                            "NLN",
                            "1:${initialContact.email}",
                            initialContact.nickname.orEmpty().replace(" ", "%20"),
                            Msnp18Protocol.CLIENT_IDENTITY,
                            picture.toEncodedValue(),
                        ),
                    ),
                )
            }

            withTimeout(1_000) {
                while (startedDownloads.get() != contacts.size) yield()
            }
            releaseDownloads.complete(Unit)
            val loadedContacts = withTimeout(1_000) {
                client.contacts.first { current ->
                    current.size == contacts.size && current.all { it.avatarUri != null }
                }
            }
            assertEquals(contacts.size, loadedContacts.size)
        } finally {
            releaseDownloads.complete(Unit)
            client.close()
        }
    }

    @Test
    fun postLoginSweepForceFetchesEveryOnlineContactPicture() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val contacts = (1..3).map { index ->
            val contactEmail = "contact$index@example.com"
            contact.copy(
                id = contactEmail,
                email = contactEmail,
                nickname = "Contact $index",
            )
        }
        val storageIds = contacts.mapIndexed { index, current ->
            current.id to "11111111-2222-3333-4444-55555555555${index + 1}"
        }.toMap()
        val pictureBytes = mockDisplayPictureBytes()
        val fetchedUrls = CopyOnWriteArrayList<String>()
        val client = LiveMsnp18Client(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transport = notification,
            authenticateSso = { _, _, _, _, _ ->
                SsoToken(
                    ticket = "mock-messenger-ticket",
                    response = "mock-rps-proof",
                    contactsTicket = "t=mock-address-book-ticket&p=",
                    storageTicket = "t=mock-storage-ticket&p=",
                )
            },
            fetchAddressBook = { _, _, _ ->
                AddressBookSnapshot(
                    contacts = contacts,
                    ownerDisplayName = "Mock Server User",
                    contactStorageIds = storageIds,
                )
            },
            fetchDisplayPicture = { url, _ ->
                fetchedUrls += url
                when {
                    storageIds.values.none { storageId -> "/$storageId/" in url } -> null
                    url.endsWith("/small") -> byteArrayOf(1, 2, 3)
                    url.endsWith("/static") -> pictureBytes
                    else -> null
                }
            },
            fetchStorageProfile = { _, _ -> StorageProfile(photoResourceId = "mock!205") },
            initialContactPictureRefreshDelayMillis = 60_000,
        )

        try {
            // Keep normal foreground polling out of this test so only the post-login sweep can
            // retrieve these pictures.
            client.setAppInForeground(false)
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            contacts.take(2).forEach { onlineContact ->
                notification.deliver(
                    MsnpCommand(
                        "NLN",
                        parameters = listOf(
                            "NLN",
                            "1:${onlineContact.email}",
                            onlineContact.nickname.orEmpty().replace(" ", "%20"),
                            Msnp18Protocol.CLIENT_IDENTITY,
                        ),
                    ),
                )
            }
            notification.deliver(
                MsnpCommand(
                    "MSG",
                    parameters = listOf("Hotmail", "Hotmail"),
                    payload = (
                        "MIME-Version: 1.0\r\n" +
                            "Content-Type: text/x-msmsgsinitialmdatanotification; charset=UTF-8\r\n" +
                            "\r\nMail-Data: <MD/>"
                        ).toByteArray(),
                ),
            )

            val refreshedContacts = withTimeout(1_000) {
                client.contacts.first { current ->
                    current.count { it.avatarUri != null } == 2
                }
            }

            assertTrue(refreshedContacts.take(2).all { it.avatarUri != null })
            assertEquals(null, refreshedContacts.last().avatarUri)
            assertEquals(2, fetchedUrls.count { it.endsWith("/small") })
            assertEquals(2, fetchedUrls.count { it.endsWith("/static") })
            assertTrue(fetchedUrls.none { "/${storageIds.getValue(contacts.last().id)}/" in it })
        } finally {
            client.close()
        }
    }

    @Test
    fun offlineProfileRefreshCachesOriginalAndReusesItAfterFailedFetchAndNextSignIn() = runBlocking {
        val cachedBytes = mockDisplayPictureBytes()
        val originalBytes = cachedBytes + ByteArray(240 * 1024) { 7 }
        val cache = RecordingContactDisplayPictureCache(
            CachedContactDisplayPicture(MsnDisplayPicture.create(contact.email, cachedBytes), cachedBytes),
        )
        val fetchedUrls = CopyOnWriteArrayList<String>()
        var storageAvailable = true
        fun createClient() = LiveMsnp18Client(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transport = ContractNotificationTransport(email),
            authenticateSso = { _, _, _, _, _ ->
                SsoToken("mock-ticket", "mock-proof", "mock-contacts", "mock-storage")
            },
            fetchAddressBook = { _, _, _ ->
                AddressBookSnapshot(
                    contacts = listOf(contact),
                    ownerDisplayName = "Owner",
                    contactStorageIds = mapOf(contact.id to "stored-contact"),
                )
            },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            fetchDisplayPicture = { url, maxBytes ->
                fetchedUrls += url
                assertTrue(maxBytes >= originalBytes.size)
                if (!storageAvailable) null
                else if (url.endsWith("/static")) originalBytes else cachedBytes
            },
            contactDisplayPictureCache = cache,
            initialContactPictureRefreshDelayMillis = 60_000,
        )
        val client = createClient()
        val originalUri: String
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            assertEquals(Presence.Offline, client.contacts.value.single().presence)
            client.refreshContactPicture(contact.id)
            originalUri = requireNotNull(client.contacts.value.single().avatarUri)
            assertArrayEquals(originalBytes, cache.stored?.bytes)
            assertTrue(fetchedUrls.any { it.endsWith("/static") })
            assertEquals(Presence.Offline, client.contacts.value.single().presence)

            storageAvailable = false
            client.refreshContactPicture(contact.id)
            assertEquals(originalUri, client.contacts.value.single().avatarUri)
            assertArrayEquals(originalBytes, cache.stored?.bytes)
        } finally {
            client.close()
        }
        val restored = createClient()
        try {
            restored.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            assertEquals(originalUri, restored.contacts.value.single().avatarUri)
            assertEquals(Presence.Offline, restored.contacts.value.single().presence)
        } finally {
            restored.close()
        }
    }

    @Test
    fun storedContactTileRefreshesWithoutAnotherPresenceEvent() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val firstBytes = mockDisplayPictureBytes()
        val updatedBytes = firstBytes + byteArrayOf(7, 7, 7)
        val storedTile = AtomicReference(firstBytes)
        val fetchedUrls = CopyOnWriteArrayList<String>()
        val storageId = "11111111-2222-3333-4444-555555555555"
        val client = LiveMsnp18Client(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transport = notification,
            authenticateSso = { _, _, _, _, _ ->
                SsoToken(
                    ticket = "mock-messenger-ticket",
                    response = "mock-rps-proof",
                    contactsTicket = "t=mock-address-book-ticket&p=",
                    storageTicket = "t=mock-storage-ticket&p=",
                )
            },
            fetchAddressBook = { _, _, _ ->
                AddressBookSnapshot(
                    contacts = listOf(contact),
                    ownerDisplayName = "Mock Server User",
                    contactStorageIds = mapOf(contact.id to storageId),
                )
            },
            fetchDisplayPicture = { url, _ ->
                fetchedUrls += url
                storedTile.get().takeIf { "/storage/usertile/$storageId/" in url }
            },
            fetchStorageProfile = { _, _ -> StorageProfile(photoResourceId = "mock!205") },
            contactTilePollIntervalMillis = 20,
        )

        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            notification.deliver(
                MsnpCommand(
                    "NLN",
                    parameters = listOf(
                        "NLN",
                        "1:${contact.email}",
                        "Mock%20Contact",
                        Msnp18Protocol.CLIENT_IDENTITY,
                    ),
                ),
            )
            val initialUri = withTimeout(1_000) {
                client.contacts.first { it.single().avatarUri != null }.single().avatarUri
            }

            storedTile.set(updatedBytes)
            val updatedUri = withTimeout(1_000) {
                client.contacts.first { it.single().avatarUri != initialUri }.single().avatarUri
            }

            assertTrue(updatedUri.orEmpty().startsWith("data:image/png;base64,"))
            assertTrue(fetchedUrls.any { it.endsWith("/small") })
            assertTrue(fetchedUrls.any { it.endsWith("/static") })
            storedTile.set(ClearedUserTile.bytes())
            withTimeout(1_000) { client.contacts.first { it.single().avatarUri == null } }
            assertNull(client.contacts.value.single().avatarUri)
        } finally {
            client.close()
        }
    }

    @Test
    fun clearedStorageTileInvalidatesOlderPollsButAllowsLaterStorageUpdates() = runBlocking {
        val old = mockDisplayPictureBytes()
        val replacement = old + byteArrayOf(2)
        val cache = RecordingContactDisplayPictureCache(
            CachedContactDisplayPicture(MsnDisplayPicture.create(contact.email, old), old))
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(listOf(contact),
                contactStorageIds = mapOf(contact.id to "stored-contact")) },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            contactDisplayPictureCache = cache,
            initialContactPictureRefreshDelayMillis = 60_000,
            contactTilePollIntervalMillis = 30,
            fetchDisplayPicture = { url, _ ->
                if (url.endsWith("/small")) replacement else when (reads.incrementAndGet()) {
                    1 -> {
                        started.complete(Unit)
                        resume.await()
                        old
                    }
                    2 -> ClearedUserTile.bytes()
                    else -> replacement
                }
            })
        try {
            client.setAppInForeground(false)
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val older = async { client.refreshContactPicture(contact.id) }
            withTimeout(2_000) {
                started.await()
                client.refreshContactPicture(contact.id)
            }
            assertEquals(contact.email, cache.removedContactEmail)
            resume.complete(Unit)
            older.await()
            assertNull(client.contacts.value.single().avatarUri)
            assertNull(cache.stored)
            // A periodic poll must not skip the replacement just because its thumbnail
            // arrived before the clear or alongside the discarded response.
            notification.deliver(MsnpCommand("NLN", parameters = listOf(
                "NLN", "1:${contact.email}", "Contact", Msnp18Protocol.CLIENT_IDENTITY)))
            client.setAppInForeground(true)
            withTimeout(2_000) { while (cache.stored == null) delay(10) }
            assertEquals(replacement.displayPictureDataUri(), client.contacts.value.single().avatarUri)
            assertArrayEquals(replacement, cache.stored?.bytes)
        } finally {
            resume.complete(Unit)
            client.close()
        }
    }

    @Test
    fun failedMarkerEvictionKeepsTheAvatarBlankAndRetriesTheSameTile() = runBlocking {
        val old = mockDisplayPictureBytes()
        val cache = RecordingContactDisplayPictureCache(
            CachedContactDisplayPicture(MsnDisplayPicture.create(contact.email, old), old))
        var attempts = 0
        val busyCache = object : ContactDisplayPictureCache by cache {
            override suspend fun remove(accountEmail: String, contactEmail: String) {
                if (++attempts <= 2) throw IOException("Cache busy")
                cache.remove(accountEmail, contactEmail)
            }
        }
        val client = LiveMsnp18Client(transport = ContractNotificationTransport(email),
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(listOf(contact),
                contactStorageIds = mapOf(contact.id to "stored-contact")) },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            contactDisplayPictureCache = busyCache,
            fetchDisplayPicture = { _, _ -> ClearedUserTile.bytes() })
        try {
            client.setAppInForeground(false)
            val request = SignInRequest(email, password, serverConfig)
            client.signIn(request).getOrThrow()
            assertEquals(old.displayPictureDataUri(), client.contacts.value.single().avatarUri)
            client.refreshContactPicture(contact.id)
            assertNull(client.contacts.value.single().avatarUri)
            assertEquals(2, attempts)
            client.refreshContactPicture(contact.id)
            assertEquals(contact.email, cache.removedContactEmail)
            client.signIn(request).getOrThrow()
            assertNull(client.contacts.value.single().avatarUri)
        } finally { client.close() }
    }

    @Test
    fun clearedStorageTileCancelsOldDownloadButAllowsLaterAnnouncements() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val original = mockDisplayPictureBytes()
        val replacement = original + byteArrayOf(1)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val client = LiveMsnp18Client(transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(listOf(contact),
                contactStorageIds = mapOf(contact.id to "stored-contact")) },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            fetchDisplayPicture = { url, _ -> when {
                url.endsWith("/static") -> ClearedUserTile.bytes()
                url.endsWith("/old.png") -> {
                    attempts.incrementAndGet()
                    started.complete(Unit)
                    try { kotlinx.coroutines.awaitCancellation() } finally { cancelled.complete(Unit) }
                }
                url.endsWith("/new.png") -> replacement
                else -> null
            } },
            initialContactPictureRefreshDelayMillis = 60_000)
        fun announce(bytes: ByteArray, path: String) = notification.deliver(MsnpCommand("NLN",
            parameters = listOf("NLN", "1:${contact.email}", "Contact", Msnp18Protocol.CLIENT_IDENTITY,
                MsnDisplayPicture.create(contact.email, bytes).copy(url1 = "https://example.test/$path").toEncodedValue())))
        try {
            client.setAppInForeground(false)
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            announce(original, "old.png")
            withTimeout(2_000) { started.await() }
            client.refreshContactPicture(contact.id)
            withTimeout(2_000) { cancelled.await() }
            assertNull(client.contacts.value.single().avatarUri)
            announce(replacement, "new.png")
            withTimeout(2_000) { client.contacts.first { it.single().avatarUri != null } }
            assertEquals(1, attempts.get())
            assertEquals(replacement.displayPictureDataUri(), client.contacts.value.single().avatarUri)
        } finally { client.close() }
    }

    @Test
    fun staleCachedPictureDoesNotSuppressRetryAfterAFailedTransfer() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val switchboard = ContractSwitchboardTransport(email, contact.email)
        val cachedBytes = mockDisplayPictureBytes()
        val updatedBytes = cachedBytes + byteArrayOf(4, 5, 6)
        val cachedPicture = MsnDisplayPicture.create(contact.email, cachedBytes)
        val updatedPicture = MsnDisplayPicture.create(contact.email, updatedBytes)
            .copy(url1 = "https://mock-images.example/retry.png")
        val cache = RecordingContactDisplayPictureCache(
            cached = CachedContactDisplayPicture(cachedPicture, cachedBytes),
        )
        var fetchAttempts = 0
        val client = LiveMsnp18Client(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transport = notification,
            switchboardTransportFactory = { switchboard },
            authenticateSso = { _, _, _, _, _ ->
                SsoToken(
                    ticket = "mock-messenger-ticket",
                    response = "mock-rps-proof",
                    contactsTicket = "t=mock-address-book-ticket&p=",
                    storageTicket = "t=mock-storage-ticket&p=",
                )
            },
            fetchAddressBook = { _, _, _ ->
                AddressBookSnapshot(listOf(contact), ownerDisplayName = "Mock Server User")
            },
            fetchDisplayPicture = { _, _ ->
                fetchAttempts++
                updatedBytes.takeIf { fetchAttempts > 1 }
            },
            fetchStorageProfile = { _, _ -> StorageProfile(photoResourceId = "mock!205") },
            contactDisplayPictureCache = cache,
        )

        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            val cachedUri = requireNotNull(client.contacts.value.single().avatarUri)
            val announcement = MsnpCommand(
                "NLN",
                parameters = listOf(
                    "NLN",
                    "1:${contact.email}",
                    "Mock%20Contact",
                    Msnp18Protocol.CLIENT_IDENTITY,
                    updatedPicture.toEncodedValue(),
                ),
            )

            notification.deliver(announcement)
            withTimeout(1_000) {
                while (fetchAttempts < 1) yield()
            }
            delay(700)
            assertEquals(cachedUri, client.contacts.value.single().avatarUri)

            notification.deliver(announcement)
            val refreshed = withTimeout(2_000) {
                client.contacts.first { it.single().avatarUri != cachedUri }.single()
            }
            assertEquals(2, fetchAttempts)
            assertTrue(refreshed.avatarUri.orEmpty().startsWith("data:image/png;base64,"))
        } finally {
            client.close()
        }
    }

    @Test
    fun crosstalkAndCustomProvidersRouteEveryLiveServiceToTheirSelectedEndpoints() = runBlocking {
        val customOverrides = ServerOverrides(
            mainServer = "notification.custom.mock",
            mainPort = 4242,
            switchboardPort = 4343,
            configServer = "config.custom.mock",
            authServerEnabled = true,
            authServer = "auth.custom.mock",
            addressBookServerEnabled = true,
            addressBookServer = "address-book.custom.mock",
        )
        val configurations = listOf(
            ServerPresets.resolveForProvider(ProviderOptions.CROSSTALK, ServerOverrides()),
            ServerPresets.resolveForProvider(ProviderOptions.CUSTOM, customOverrides),
        )

        configurations.forEach { configuration ->
            val notification = ContractNotificationTransport(email)
            var authenticationHost = ""
            var addressBookHost = ""
            val client = LiveMsnp18Client(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                transport = notification,
                authenticateSso = { host, _, _, _, _ ->
                    authenticationHost = host
                    SsoToken(
                        ticket = "mock-messenger-ticket",
                        response = "mock-rps-proof",
                        contactsTicket = "t=mock-address-book-ticket&p=",
                        storageTicket = "t=mock-storage-ticket&p=",
                    )
                },
                fetchAddressBook = { host, _, _ ->
                    addressBookHost = host
                    AddressBookSnapshot(emptyList(), ownerDisplayName = "Mock Server User")
                },
                fetchStorageProfile = { _, _ -> StorageProfile(photoResourceId = "mock!205") },
            )

            try {
                client.signIn(SignInRequest(email, password, configuration)).getOrThrow()

                assertEquals(configuration.mainServer, notification.connectedHost)
                assertEquals(configuration.mainPort, notification.connectedPort)
                assertEquals(configuration.authServer, authenticationHost)
                assertEquals(configuration.addressBookServer, addressBookHost)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun completeLivePipelineUsesOnlyInjectedMockServicesAndTransports() = runBlocking {
        val notification = ContractNotificationTransport(email)
        var switchboard = ContractSwitchboardTransport(email, contact.email)
        var ssoCalled = false
        var addressBookCalled = false
        var displayPictureUrl = ""
        val displayPictureBytes = mockDisplayPictureBytes()
        val client = LiveMsnp18Client(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            transport = notification,
            switchboardTransportFactory = { switchboard },
            authenticateSso = { host, requestedEmail, requestedPassword, policy, nonce ->
                ssoCalled = true
                assertEquals(serverConfig.authServer, host)
                assertEquals(email, requestedEmail)
                assertEquals(password, requestedPassword)
                assertEquals("MBI_KEY_OLD", policy)
                assertEquals("mock-nonce", nonce)
                SsoToken(
                    ticket = "mock-messenger-ticket",
                    response = "mock-rps-proof",
                    contactsTicket = "t=mock-address-book-ticket&p=",
                    storageTicket = "t=mock-storage-ticket&p=",
                )
            },
            fetchAddressBook = { host, ticket, signedInEmail ->
                addressBookCalled = true
                assertEquals(serverConfig.addressBookServer, host)
                assertEquals("t=mock-address-book-ticket&p=", ticket)
                assertEquals(email, signedInEmail)
                AddressBookSnapshot(
                    contacts = listOf(contact),
                    ownerDisplayName = "Mock Server User",
                )
            },
            fetchDisplayPicture = { url, maxBytes ->
                displayPictureUrl = url
                assertTrue(displayPictureBytes.size <= maxBytes)
                displayPictureBytes
            },
            fetchStorageProfile = { host, ticket ->
                assertEquals(serverConfig.storageServer, host)
                assertEquals("t=mock-storage-ticket&p=", ticket)
                StorageProfile(photoResourceId = "mock!205")
            },
            updateStorageDisplayPicture = { host, ticket, resourceId, image ->
                assertEquals(serverConfig.storageServer, host)
                assertEquals("t=mock-storage-ticket&p=", ticket)
                assertEquals("mock!205", resourceId)
                assertArrayEquals(displayPictureBytes, image)
            },
        )

        val profile = client.signIn(
            SignInRequest(
                email = email,
                password = password,
                serverConfig = serverConfig,
                initialPresence = Presence.Busy,
            ),
        ).getOrThrow()

        assertTrue(ssoCalled)
        assertTrue(addressBookCalled)
        assertEquals("Mock Server User", profile.username)
        assertEquals(Presence.Busy, profile.presence)
        assertEquals(listOf(contact), client.contacts.value)
        assertEquals(
            listOf("VER", "CVR", "USR", "USR", "ADL", "UUX", "UUX", "UUX", "CHG"),
            notification.sent.take(9).map(MsnpCommand::verb),
        )
        val signedInEndpoint = notification.sent.single { it.verb == "USR" && it.parameters.firstOrNull() == "SSO" && it.parameters.getOrNull(1) == "S" }.parameters.last()
        assertTrue(notification.sent.filter { it.verb == "UUX" }.any {
            it.payload?.toString(Charsets.UTF_8)?.contains("<MachineGuid>$signedInEndpoint</MachineGuid>") == true
        })
        val initialIdentity = notification.sent.first { it.verb == "UUX" && it.payload?.toString(Charsets.UTF_8)?.contains("<MachineGuid>") == true }
        assertFalse("Publishing routing identity must not overwrite a personal message", initialIdentity.payload!!.toString(Charsets.UTF_8).contains("<PSM"))
        assertEquals(
            Presence.Busy.msnpCode,
            notification.sent.single { it.verb == "CHG" }.parameters.first(),
        )
        assertTrue(
            notification.sent.single { it.verb == "ADL" }
                .payload
                ?.toString(Charsets.UTF_8)
                .orEmpty()
                .contains("<c n=\"${contact.email.substringBefore('@')}\" l=\"3\" t=\"1\" />"),
        )
        assertEquals(0, notification.readTimeoutMillis)
        assertTrue(
            notification.sent
                .filter { it.verb == "UUX" }
                .any {
                    it.payload?.toString(Charsets.UTF_8).orEmpty().contains(
                        "<Capabilities>${Msnp18Protocol.ENDPOINT_CAPABILITIES}</Capabilities>",
                    )
                },
        )

        client.blockContact(contact.id)
        assertTrue(client.contacts.value.single().isBlocked)
        assertEquals(
            listOf("RML", "ADL"),
            notification.sent.takeLast(2).map(MsnpCommand::verb),
        )
        assertTrue(
            notification.sent.takeLast(2)[0].payload
                ?.toString(Charsets.UTF_8).orEmpty().contains("l=\"2\""),
        )
        assertTrue(
            notification.sent.takeLast(2)[1].payload
                ?.toString(Charsets.UTF_8).orEmpty().contains("l=\"4\""),
        )

        client.unblockContact(contact.id)
        assertTrue(!client.contacts.value.single().isBlocked)
        assertEquals(
            listOf("RML", "ADL"),
            notification.sent.takeLast(2).map(MsnpCommand::verb),
        )

        client.changeNickname(MockServerData.ACCOUNT_NICKNAME)
        val nickname = notification.sent.single { it.verb == "PRP" }
        assertEquals(
            listOf("MFN", MockServerData.ACCOUNT_NICKNAME.replace(" ", "%20")),
            nickname.parameters,
        )

        client.changePersonalMessage(MockServerData.ACCOUNT_STATUS_MESSAGE)
        val personalMessage = notification.sent
            .filter { it.verb == "UUX" }
            .last { it.payload?.toString(Charsets.UTF_8).orEmpty().contains("<Data>") }
            .payload
            ?.toString(Charsets.UTF_8)
            .orEmpty()
        assertTrue(
            personalMessage.contains("<PSM>${MockServerData.ACCOUNT_STATUS_MESSAGE}</PSM>"),
        )
        assertTrue(!personalMessage.contains("<MachineGuid></MachineGuid>"))

        client.changeDisplayPicture(displayPictureBytes)
        val publishedPictureCommand = notification.sent.last { it.verb == "CHG" }
        val publishedPicture = MsnDisplayPicture.parse(publishedPictureCommand.parameters[2])
        assertEquals(Msnp18Protocol.CLIENT_IDENTITY, publishedPictureCommand.parameters[1])
        assertEquals(email, publishedPicture?.creator)
        assertTrue(requireNotNull(publishedPicture).matches(displayPictureBytes))
        assertEquals(
            listOf("CHG", "CHG", "UUX"),
            notification.sent.takeLast(3).map(MsnpCommand::verb),
        )
        assertEquals(Presence.Online.msnpCode, notification.sent.takeLast(3)[0].parameters[0])
        assertEquals(Presence.Busy.msnpCode, notification.sent.takeLast(3)[1].parameters[0])
        assertTrue(
            notification.sent.last().payload?.toString(Charsets.UTF_8).orEmpty()
                .contains("<PSM>${MockServerData.ACCOUNT_STATUS_MESSAGE}</PSM>"),
        )
        val commandCountAfterRefresh = notification.sent.size
        client.changeDisplayPicture(displayPictureBytes)
        assertEquals(commandCountAfterRefresh, notification.sent.size)

        notification.deliver(
            MsnpCommand(
                verb = "NLN",
                parameters = listOf("BSY", "1:${contact.email}", "Mock%20Contact", "0:0"),
            ),
        )
        val presentContact = withTimeout(1_000) {
            client.contacts.first { contacts -> contacts.single().presence == Presence.Busy }.single()
        }
        assertEquals("Mock Contact", presentContact.nickname)

        val contactPictureUrl = "https://mock-images.example/contact.png"
        val contactPicture = MsnDisplayPicture.create(contact.email, displayPictureBytes)
            .copy(url1 = contactPictureUrl)
        notification.deliver(
            MsnpCommand(
                verb = "NLN",
                parameters = listOf(
                    "BSY",
                    "1:${contact.email}",
                    "Mock%20Contact",
                    Msnp18Protocol.CLIENT_IDENTITY,
                    contactPicture.toEncodedValue(),
                ),
            ),
        )
        val contactWithPicture = withTimeout(1_000) {
            client.contacts.first { contacts -> contacts.single().avatarUri != null }.single()
        }
        assertEquals(contactPictureUrl, displayPictureUrl)
        assertTrue(contactWithPicture.avatarUri.orEmpty().startsWith("data:image/png;base64,"))

        val directPictureUri = requireNotNull(contactWithPicture.avatarUri)
        val p2pPictureBytes = displayPictureBytes + byteArrayOf(0x50, 0x32, 0x50)
        val p2pPicture = MsnDisplayPicture.create(contact.email, p2pPictureBytes)
        switchboard.remotePicture = LocalDisplayPicture(p2pPicture, p2pPictureBytes)
        notification.deliver(
            MsnpCommand(
                verb = "NLN",
                parameters = listOf(
                    "BSY",
                    "1:${contact.email}",
                    "Mock%20Contact",
                    Msnp18Protocol.CLIENT_IDENTITY,
                    p2pPicture.toEncodedValue(),
                ),
            ),
        )
        val contactWithP2pPicture = withTimeout(2_000) {
            client.contacts.first { contacts ->
                contacts.single().avatarUri?.let { it != directPictureUri } == true
            }.single()
        }
        assertTrue(contactWithP2pPicture.avatarUri.orEmpty().startsWith("data:image/png;base64,"))
        assertArrayEquals(
            displayPictureBytes,
            withTimeout(2_000) { switchboard.requestSignedInPicture(publishedPicture) },
        )

        val deliveryGate = CompletableDeferred<Unit>()
        switchboard.textDeliveryGate = deliveryGate
        val sending = async { client.sendMessageWithResult(contact.id, "hello😀 from the integrated mock (y)") }
        val pending = withTimeout(1_000) {
            client.messages.first { it[contact.id]?.singleOrNull()?.isSending == true }
                .getValue(contact.id).single()
        }
        assertNull(pending.deliveryError)
        deliveryGate.complete(Unit)
        withTimeout(1_000) { sending.await().getOrThrow() }
        val sent = client.messages.value.getValue(contact.id).single()
        assertEquals(pending.id, sent.id)
        assertFalse(sent.isSending)
        assertNull(sent.deliveryError)
        assertEquals(
            "hello from the integrated mock (y)",
            client.messages.value.getValue(contact.id).single().text,
        )
        assertTrue(switchboard.sent.any { it.verb == "USR" })
        assertEquals(
            listOf(email, contact.email),
            switchboard.sent.filter { it.verb == "CAL" }.map { it.parameters.first() },
        )

        switchboard.deliver(
            MsnpCommand(
                verb = "MSG",
                parameters = listOf(contact.email, "BSY", "0"),
                payload = Msnp18Protocol.textPayload("mock incoming text"),
            ),
        )
        val conversation = withTimeout(1_000) {
            client.messages.first { it[contact.id].orEmpty().size == 2 }.getValue(contact.id)
        }
        assertEquals(listOf(MessageAuthor.Me, MessageAuthor.Contact), conversation.map { it.author })
        assertEquals("mock incoming text", conversation.last().text)

        client.sendTyping(contact.id)
        client.sendNudge(contact.id)
        val payloadKinds = switchboard.sent
            .filter { it.verb == "MSG" }
            .mapNotNull { it.payload }
            .map { String(it) }
        assertTrue(payloadKinds.any { it.contains(Msnp18Protocol.TYPING_CONTENT_TYPE) })
        assertTrue(payloadKinds.any { it.contains(Msnp18Protocol.NUDGE_CONTENT_TYPE) })
        assertEquals(
            "N",
            switchboard.sent.last { command ->
                command.verb == "MSG" && command.payload?.toString(Charsets.UTF_8)
                    .orEmpty().contains(Msnp18Protocol.NUDGE_CONTENT_TYPE)
            }.parameters.first(),
        )
        assertTrue(client.messages.value.getValue(contact.id).last().isNudge)

        switchboard.rejectText = true
        val nativeStyle = NativeTextStyle(true, true, true, true, 0xFF8000, 18)
        val failedSend = client.sendStyledMessage(contact.id, "Keep this failed message", null, nativeStyle)
        assertTrue(failedSend.exceptionOrNull() is IOException)
        assertTrue(switchboard.sent.any { it.payload?.toString(Charsets.UTF_8)?.contains("Keep this failed message") == true })
        val messages = client.messages.value.getValue(contact.id)
        assertEquals(4, messages.size)
        val failed = messages.last()
        assertEquals(MessageAuthor.Me, failed.author)
        assertEquals("Keep this failed message", failed.text)
        assertEquals(nativeStyle, failed.nativeStyle)
        assertFalse(failed.isSending)
        assertTrue(failed.deliveryError.orEmpty().isNotBlank())

        switchboard = ContractSwitchboardTransport(email, contact.email).apply { rejectText = true }
        assertTrue(client.retryMessage(failed).isFailure)
        assertEquals(4, client.messages.value.getValue(contact.id).size)
        assertEquals(failed, client.messages.value.getValue(contact.id).last())

        val retryGate = CompletableDeferred<Unit>()
        switchboard = ContractSwitchboardTransport(email, contact.email).apply {
            textDeliveryGate = retryGate
        }
        val retrying = async { client.retryMessage(failed) }
        val retryPending = withTimeout(1_000) {
            client.messages.first { it[contact.id]?.lastOrNull()?.isSending == true }
                .getValue(contact.id).last()
        }
        assertEquals(failed.copy(isSending = true, deliveryError = null), retryPending)
        client.retryMessage(failed).getOrThrow()
        retryGate.complete(Unit)
        withTimeout(1_000) { retrying.await().getOrThrow() }
        val retried = client.messages.value.getValue(contact.id).last()
        assertEquals(failed.copy(deliveryError = null), retried)
        assertTrue(switchboard.sent.any { it.payload?.toString(Charsets.UTF_8)?.contains(nativeStyle.toFormatHeader()) == true })
        assertEquals(4, client.messages.value.getValue(contact.id).size)
        client.retryMessage(failed).getOrThrow()
        assertEquals(1, switchboard.sent.count { it.verb == "MSG" && it.parameters.firstOrNull() == "A" })

        // A history-restored failure is absent from the live client's message map.
        client.clearMessages(contact.id)
        val restored = failed.copy(renderedEmoticonRanges = emptyList())
        client.retryMessage(restored).getOrThrow()
        assertEquals(restored.copy(deliveryError = null), client.messages.value.getValue(contact.id).single())

        client.close()
    }

    @Test fun changePersonalMessagePublishesUuxAndStorageUpdateSkippingRedundantUpdates() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val storageUpdates = CopyOnWriteArrayList<Pair<String, String>>()
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "123!101",
                    personalStatus = "Initial status",
                )
            },
            updateStoragePersonalStatus = { _, _, profileResourceId, personalStatus ->
                storageUpdates += profileResourceId to personalStatus
            },
        )
        try {
            val profile = client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            assertEquals("Initial status", profile.statusMessage)

            // Same normalized status right after sign-in skips redundant UpdateProfile.
            client.changePersonalMessage("  Initial\r\nstatus  ")
            assertTrue(storageUpdates.isEmpty())

            client.changePersonalMessage("New status")
            assertEquals(listOf("123!101" to "New status"), storageUpdates.toList())

            // Self UBX from another endpoint invalidates confirmed storage state.
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:$email"),
                    payload = "<Data><PSM>From desktop</PSM></Data>".toByteArray(),
                ),
            )
            delay(50)
            client.changePersonalMessage("New status")
            assertEquals(
                listOf("123!101" to "New status", "123!101" to "New status"),
                storageUpdates.toList(),
            )

            // Clearing sends empty UpdateProfile once and skips duplicate clear.
            client.changePersonalMessage("   ")
            client.changePersonalMessage("")
            assertEquals(
                listOf("123!101" to "New status", "123!101" to "New status", "123!101" to ""),
                storageUpdates.toList(),
            )

            val uuxPayloads = notification.sent.filter { it.verb == "UUX" }.mapNotNull {
                it.payload?.toString(Charsets.UTF_8)
            }
            assertTrue(uuxPayloads.any { it.contains("<PSM>Initial status</PSM>") })
            assertTrue(uuxPayloads.any { it.contains("<PSM>New status</PSM>") })
            assertTrue(uuxPayloads.any { it.contains("<PSM></PSM>") })
        } finally {
            client.close()
        }
    }

    @Test fun changePersonalMessageToleratesUnsupportedStorageFaultButPropagatesIoErrors() = runBlocking {
        val notification = ContractNotificationTransport(email)
        var storageError: Exception? = IllegalStateException("SOAP fault 500: ActionNotSupported")
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(profileResourceId = "123!101") },
            updateStoragePersonalStatus = { _, _, _, _ ->
                storageError?.let { throw it }
            },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()

            // Escargot/minimal servers without UpdateProfile PersonalStatus support still succeed via UUX.
            client.changePersonalMessage("Escargot status")

            storageError = IOException("storage timed out")
            val failure = runCatching { client.changePersonalMessage("Fails") }
            assertTrue(failure.isFailure)
        } finally {
            client.close()
        }
    }

    @Test fun notNotificationSyncsRemotePersonalStatusUpdateAndConfirmedDeletion() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val remoteStatus = AtomicReference<String?>("Old status")
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "123!101",
                    personalStatus = remoteStatus.get(),
                )
            },
        )
        val received = CopyOnWriteArrayList<String>()
        val notifications = AtomicInteger(0)
        val collector = launch {
            client.events.collect { event ->
                when (event) {
                    is MessengerEvent.OwnDisplayPictureChanged -> notifications.incrementAndGet()
                    is MessengerEvent.OwnPersonalStatusChanged -> received += event.statusMessage
                    else -> Unit
                }
            }
        }
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()

            remoteStatus.set("Updated on PC")
            notification.deliver(
                MsnpCommand(
                    verb = "NOT",
                    parameters = listOf("34"),
                    payload = "<NOTIFICATION siteid=\"45705\"/>".toByteArray(),
                ),
            )
            withTimeout(1_000) {
                while (notifications.get() < 1) yield()
            }
            client.fetchOwnDisplayPicture()
            withTimeout(1_000) {
                while (!received.contains("Updated on PC")) yield()
            }

            remoteStatus.set(null)
            client.fetchOwnDisplayPicture()
            withTimeout(1_000) {
                while (!received.contains("")) yield()
            }
            assertEquals(listOf("Updated on PC", ""), received.toList())
        } finally {
            collector.cancel()
            client.close()
        }
    }

    @Test fun ownProfileRefreshDoesNotClearLiveUbxStatusWhenStorageNeverHadPersonalStatus() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ -> StorageProfile(profileResourceId = "123!101", personalStatus = null) },
        )
        val received = CopyOnWriteArrayList<String>()
        val collector = launch {
            client.events.collect { event ->
                if (event is MessengerEvent.OwnPersonalStatusChanged) {
                    received += event.statusMessage
                }
            }
        }
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:$email"),
                    payload = "<Data><PSM>Live UBX status</PSM></Data>".toByteArray(),
                ),
            )
            delay(50)
            client.fetchOwnDisplayPicture()
            assertTrue(received.isEmpty())
        } finally {
            collector.cancel()
            client.close()
        }
    }

    @Test fun roamingDisabledPublishesSessionUuxAndChgWithoutStorageOrRemoteAdoption() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val profileFetches = AtomicInteger(0)
        val statusUpdates = CopyOnWriteArrayList<String>()
        val pictureStorageOps = AtomicInteger(0)
        var roaming = false
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                profileFetches.incrementAndGet()
                StorageProfile(
                    profileResourceId = "123!101",
                    expressionProfileResourceId = "123!102",
                    photoResourceId = "123!103",
                    personalStatus = "Server status",
                    displayPictureUrl = "https://example.test/server.png",
                    displayPictureStateKnown = true,
                )
            },
            fetchDisplayPicture = { _, _ -> mockDisplayPictureBytes() },
            updateStoragePersonalStatus = { _, _, _, status -> statusUpdates += status },
            updateStorageDisplayPicture = { _, _, _, _ -> pictureStorageOps.incrementAndGet() },
            createStorageDisplayPicture = { _, _, _, _ ->
                pictureStorageOps.incrementAndGet()
                "123!104"
            },
            removeStorageDisplayPicture = { _, _, _, _ -> pictureStorageOps.incrementAndGet() },
            useRoamingProfile = { roaming },
        )
        val events = CopyOnWriteArrayList<MessengerEvent>()
        val collector = launch { client.events.collect { events += it } }
        try {
            val signedIn = client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            assertEquals(0, profileFetches.get())
            assertEquals("", signedIn.statusMessage)
            assertNull(signedIn.avatarUri)
            assertFalse(signedIn.displayPictureFetched)

            client.changePersonalMessage("Phone-only status")
            client.changeDisplayPicture(mockDisplayPictureBytes())

            assertTrue(statusUpdates.isEmpty())
            assertEquals(0, pictureStorageOps.get())
            assertNull(client.displayPictureStorageIssue.value)
            val uuxPayloads = notification.sent.filter { it.verb == "UUX" }.mapNotNull {
                it.payload?.toString(Charsets.UTF_8)
            }
            assertTrue(uuxPayloads.any { it.contains("<PSM>Phone-only status</PSM>") })
            assertTrue(
                notification.sent.any {
                    it.verb == "CHG" && it.parameters.getOrNull(2)?.contains("msnobj", ignoreCase = true) == true
                },
            )

            // Remote notifications/self-UBX must not adopt roaming state while roaming is off.
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:$email"),
                    payload = "<Data><PSM>PC status</PSM></Data>".toByteArray(),
                ),
            )
            notification.deliver(
                MsnpCommand(
                    verb = "NOT",
                    parameters = listOf("34"),
                    payload = "<NOTIFICATION siteid=\"45705\"/>".toByteArray(),
                ),
            )
            delay(50)
            assertFalse(client.fetchOwnDisplayPicture().fetched)
            assertEquals(0, profileFetches.get())
            assertTrue(
                events.none {
                    it is MessengerEvent.OwnPersonalStatusChanged ||
                        it is MessengerEvent.OwnDisplayPictureChanged
                },
            )

            // Re-enabling roaming immediately resumes permanent storage persistence.
            roaming = true
            client.changePersonalMessage("Synced everywhere")
            assertEquals(listOf("Synced everywhere"), statusUpdates.toList())
        } finally {
            collector.cancel()
            client.close()
        }
    }

    @Test fun privateContactCapabilitiesFollowPresenceAndEndpointUpdatesAndGuardEveryFeature() = runBlocking {
        val notification = ContractNotificationTransport(email)
        val switchboard = ContractSwitchboardTransport(email, contact.email)
        val directory = createTestTempDir("cap-guard")
        val winkBytes = javaClass.getResourceAsStream("/winks/screen-punch.cab")!!.use { it.readBytes() }
        val winkRef = org.aralozkaya.msngr.protocol.WinkReference(
            MsnDisplayPicture.create(email, winkBytes, 8),
            "Screen Punch",
        )
        val voiceBytes = javaClass.getResourceAsStream("/voice-clips/native-siren.wav")!!.use { it.readBytes() }
        val voiceClip = requireNotNull(org.aralozkaya.msngr.protocol.MsnVoiceClip.parse(voiceBytes))
        val drawing = org.aralozkaya.msngr.protocol.InkDrawing(
            strokes = listOf(org.aralozkaya.msngr.protocol.InkStroke(listOf(
                org.aralozkaya.msngr.protocol.InkPoint(10f, 20f),
                org.aralozkaya.msngr.protocol.InkPoint(80f, 60f),
            ))),
            canvasWidthPx = 220f,
            canvasHeightPx = 90f,
        )
        val fileToShare = java.io.File(directory, "note.txt").apply { writeText("hello") }
        val photo = org.aralozkaya.msngr.data.PhotoToShare("photo.png", "hash", ByteArray(4), ByteArray(4))
        val game = org.aralozkaya.msngr.data.MsnpGameCatalogService.defaultCatalog().findEntry(101000)!!
        val client = LiveMsnp18Client(
            transport = notification,
            switchboardTransportFactory = { switchboard },
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(listOf(contact.copy(presence = Presence.Offline))) },
            fetchStorageProfile = { _, _ -> StorageProfile() },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()

            // Minimal client (0:0) disables every optional feature.
            notification.deliver(MsnpCommand("ILN", transactionId = 0, parameters = listOf("NLN", "1:${contact.email}", "1", "Peer", "0:0", "0")))
            withTimeout(2_000) { client.contacts.first { it.single().presence.isOnline } }
            assertTrue(client.sendInkMessage(contact.id, drawing).isFailure)
            assertTrue(client.sendWink(contact.id, winkRef, winkBytes).isFailure)
            assertTrue(client.sendVoiceClip(contact.id, voiceClip).isFailure)
            assertTrue(client.sendNudgeWithResult(contact.id).isFailure)
            assertTrue(client.sendFile(contact.id, fileToShare, "note.txt").isFailure)
            assertTrue(client.sharePhotos(contact.id, listOf(photo)).isFailure)
            assertTrue(client.startGame(contact.id, game).isFailure)

            // GIF-only handwriting capability sends GIF ink while keeping unsupported features blocked.
            val gifOnly = (0xA0L shl 24) or 0x04L
            notification.deliver(MsnpCommand("NLN", parameters = listOf("BSY", "1:${contact.email}", "Peer", "$gifOnly:0", "0")))
            withTimeout(2_000) {
                client.contacts.first {
                    it.single().recipientFeatures(email).inkFormat == org.aralozkaya.msngr.data.GroupInkFormat.Gif
                }
            }
            client.sendInkMessage(contact.id, drawing).getOrThrow()
            val sentInkHeaders = switchboard.sent
                .mapNotNull { it.payload?.let(::parseSwitchboardMimeHeaders) }
                .lastOrNull { it["content-type"]?.startsWith("image/") == true }
            assertEquals(Msnp18Protocol.INK_GIF_CONTENT_TYPE, sentInkHeaders?.get("content-type"))
            assertTrue(client.sendVoiceClip(contact.id, voiceClip).isFailure)

            // UBX without <Capabilities> preserves existing capabilities.
            notification.deliver(MsnpCommand("UBX", parameters = listOf("1:${contact.email}"),
                payload = "<Data><PSM>In a meeting</PSM></Data>".toByteArray()))
            withTimeout(2_000) { client.contacts.first { it.single().statusMessage == "In a meeting" } }
            assertEquals(gifOnly, client.contacts.value.single().clientCapabilities)

            // Multi-endpoint UBX with a compatible desktop endpoint and a secondary web/mobile endpoint keeps desktop features active.
            notification.deliver(MsnpCommand("UBX", parameters = listOf("1:${contact.email}"),
                payload = ("<Data><EndpointData id=\"{11111111-1111-1111-1111-111111111111}\"><Capabilities>${Msnp18Protocol.ENDPOINT_CAPABILITIES}</Capabilities></EndpointData>" +
                    "<EndpointData id=\"{22222222-2222-2222-2222-222222222222}\"><Capabilities>512:1</Capabilities></EndpointData></Data>").toByteArray()))
            withTimeout(2_000) {
                client.contacts.first { it.single().recipientFeatures(email).let { f -> f.voiceClips && f.files && f.photos && f.activities && f.winks && f.nudges } }
            }
            client.sendVoiceClip(contact.id, voiceClip).getOrThrow()
            client.sendNudgeWithResult(contact.id).getOrThrow()
            client.sendWink(contact.id, winkRef, winkBytes).getOrThrow()

            // Federated non-Live network prefix (e.g. 32 = Yahoo!) disables MSNP interactive features even with full capability bits.
            notification.deliver(MsnpCommand("NLN", parameters = listOf("NLN", "32:${contact.email}", "Peer", Msnp18Protocol.CLIENT_IDENTITY, "0")))
            withTimeout(2_000) { client.contacts.first { it.single().networkId == 32 } }
            assertEquals(org.aralozkaya.msngr.data.RecipientFeatures(), client.contacts.value.single().recipientFeatures(email))
            assertTrue(client.sendVoiceClip(contact.id, voiceClip).isFailure)
            assertTrue(client.sendNudgeWithResult(contact.id).isFailure)
            assertTrue(client.startGame(contact.id, game).isFailure)

            // Mobile/Web-only client bit disables rich features on Windows Live (1:) too.
            val mobileOnline = Msnp18Protocol.CLIENT_ID or 0x01L
            notification.deliver(MsnpCommand("NLN", parameters = listOf("NLN", "1:${contact.email}", "Peer", "$mobileOnline:${Msnp18Protocol.EXTENDED_CAPABILITIES}", "0")))
            withTimeout(2_000) { client.contacts.first { it.single().networkId == 1 && (it.single().clientCapabilities and 0x01L) != 0L } }
            assertEquals(org.aralozkaya.msngr.data.RecipientFeatures(), client.contacts.value.single().recipientFeatures(email))
            assertTrue(client.sendInkMessage(contact.id, drawing).isFailure)

            // FLN clears stored capabilities.
            notification.deliver(MsnpCommand("FLN", parameters = listOf("1:${contact.email}")))
            withTimeout(2_000) { client.contacts.first { !it.single().presence.isOnline } }
            assertEquals(0L, client.contacts.value.single().clientCapabilities)
            assertEquals(0L, client.contacts.value.single().extendedCapabilities)
            assertTrue(client.sendVoiceClip(contact.id, voiceClip).isFailure)
        } finally {
            client.close()
            directory.deleteRecursively()
        }
    }

    @Test fun officialDesktopCapabilitiesAndNumericNicknamesEnableExpectedFeatures() = runBlocking {
        var time = 0L
        val notification = ContractNotificationTransport(email)
        val switchboard = ContractSwitchboardTransport(email, contact.email)
        val directory = createTestTempDir("cap-desktop")
        val winkBytes = javaClass.getResourceAsStream("/winks/screen-punch.cab")!!.use { it.readBytes() }
        val winkRef = org.aralozkaya.msngr.protocol.WinkReference(
            MsnDisplayPicture.create(email, winkBytes, 8),
            "Screen Punch",
        )
        val voiceBytes = javaClass.getResourceAsStream("/voice-clips/native-siren.wav")!!.use { it.readBytes() }
        val voiceClip = requireNotNull(org.aralozkaya.msngr.protocol.MsnVoiceClip.parse(voiceBytes))
        val drawing = org.aralozkaya.msngr.protocol.InkDrawing(
            strokes = listOf(org.aralozkaya.msngr.protocol.InkStroke(listOf(
                org.aralozkaya.msngr.protocol.InkPoint(10f, 20f),
                org.aralozkaya.msngr.protocol.InkPoint(80f, 60f),
            ))),
            canvasWidthPx = 220f,
            canvasHeightPx = 90f,
        )
        val fileToShare = java.io.File(directory, "note.txt").apply { writeText("hello") }
        val photo = org.aralozkaya.msngr.data.PhotoToShare("photo.png", "hash", ByteArray(4), ByteArray(4))
        val game = org.aralozkaya.msngr.data.MsnpGameCatalogService.defaultCatalog().findEntry(101000)!!
        val client = LiveMsnp18Client(
            transport = notification,
            switchboardTransportFactory = { switchboard },
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(listOf(contact.copy(presence = Presence.Offline))) },
            fetchStorageProfile = { _, _ -> StorageProfile() },
            fileTransferDirectory = directory,
            nudgeLimiter = NudgeRateLimiter { time },
        )
        try {
            client.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()

            // MSNP18 ILN with an all-digit nickname must not mistake the nickname for a separate network ID.
            notification.deliver(MsnpCommand("ILN", transactionId = 0, parameters = listOf("NLN", "1:${contact.email}", "12345", "2688319548:48", "0")))
            withTimeout(2_000) { client.contacts.first { it.single().presence.isOnline && it.single().nickname == "12345" } }
            assertEquals(2_688_319_548L, client.contacts.value.single().clientCapabilities)
            assertEquals(48L, client.contacts.value.single().extendedCapabilities)

            // Live-format WLM 8.5 NLN + empty-EndpointData UBX enables desktop features except photo sharing.
            notification.deliver(MsnpCommand("NLN", parameters = listOf("NLN", "1:${contact.email}", "WLM%208.5", "2153611324:0", "0")))
            notification.deliver(MsnpCommand("UBX", parameters = listOf("1:${contact.email}"),
                payload = "<Data><PSM>On 8.5</PSM><CurrentMedia></CurrentMedia></Data>".toByteArray()))
            withTimeout(2_000) {
                client.contacts.first {
                    it.single().statusMessage == "On 8.5" && !it.single().recipientFeatures(email).photos
                }
            }
            client.sendNudgeWithResult(contact.id).getOrThrow()
            client.sendVoiceClip(contact.id, voiceClip).getOrThrow()
            client.sendWink(contact.id, winkRef, winkBytes).getOrThrow()
            client.sendInkMessage(contact.id, drawing).getOrThrow()
            client.sendFile(contact.id, fileToShare, "note.txt").getOrThrow()
            client.startGame(contact.id, game).getOrThrow()
            client.stopGame(contact.id, client.gameSessions.value.getValue(contact.id).id).getOrThrow()
            assertTrue(client.sharePhotos(contact.id, listOf(photo)).isFailure)

            // Live-format WLM 2009 NLN + UBX enables all 7 interactive desktop features.
            time += 11_000L
            notification.deliver(MsnpCommand("NLN", parameters = listOf("NLN", "1:${contact.email}", "WLM%202009", "2688319548:48", "0")))
            notification.deliver(MsnpCommand("UBX", parameters = listOf("1:${contact.email}"),
                payload = "<Data><PSM>On 2009</PSM><EndpointData id=\"{11111111-1111-1111-1111-111111111111}\"><Capabilities>2688319548:48</Capabilities></EndpointData></Data>".toByteArray()))
            withTimeout(2_000) {
                client.contacts.first {
                    it.single().statusMessage == "On 2009" && it.single().recipientFeatures(email).photos
                }
            }
            client.sendNudgeWithResult(contact.id).getOrThrow()
            client.sendVoiceClip(contact.id, voiceClip).getOrThrow()
            client.sendWink(contact.id, winkRef, winkBytes).getOrThrow()
            client.sendInkMessage(contact.id, drawing).getOrThrow()
            client.sendFile(contact.id, fileToShare, "note.txt").getOrThrow()
            client.sharePhotos(contact.id, listOf(photo)).getOrThrow()
            client.startGame(contact.id, game).getOrThrow()
        } finally {
            client.close()
            directory.deleteRecursively()
        }
    }

    @Test fun currentMediaPublishesViaUuxPreservesPsmAcrossEditsAndSyncsContactAndOwnUbx(): Unit = runBlocking {
        val notification = ContractNotificationTransport(email)
        val storageUpdates = CopyOnWriteArrayList<Pair<String, String>>()
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(listOf(contact.copy(presence = Presence.Online))) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "123!101",
                    photoResourceId = "photo-1",
                    personalStatus = "Original PSM",
                )
            },
            updateStorageDisplayPicture = { _, _, _, _ -> },
            updateStoragePersonalStatus = { _, _, profileResourceId, personalStatus ->
                storageUpdates += profileResourceId to personalStatus
            },
        )
        val repository = MessengerRepository(client)
        val track = MsnCurrentMedia.music("Bohemian Rhapsody", "Queen", "A Night at the Opera")!!
        val desktopTrack = MsnCurrentMedia.music("Desktop Track", "Artist")!!
        val contactTrack = MsnCurrentMedia.music("Peer Song", "Peer Artist")!!
        try {
            repository.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()

            // Publishing CurrentMedia sends UUX with both <PSM> and <CurrentMedia> and skips roaming storage.
            repository.updateCurrentMedia(track).getOrThrow()
            assertTrue(storageUpdates.isEmpty())
            val mediaUux = notification.sent.last { it.verb == "UUX" }.payload!!
            assertEquals("Original PSM", Msnp18Protocol.parsePersonalMessage(mediaUux))
            assertEquals(track, Msnp18Protocol.parseCurrentMedia(mediaUux))

            // Updating PSM and display picture preserves active <CurrentMedia>.
            repository.updateStatusMessage("Updated PSM").getOrThrow()
            val psmUux = notification.sent.last { it.verb == "UUX" }.payload!!
            assertEquals("Updated PSM", Msnp18Protocol.parsePersonalMessage(psmUux))
            assertEquals(track, Msnp18Protocol.parseCurrentMedia(psmUux))

            client.changeDisplayPicture(mockDisplayPictureBytes())
            val pictureUux = notification.sent.last { it.verb == "UUX" }.payload!!
            assertEquals(track, Msnp18Protocol.parseCurrentMedia(pictureUux))

            // Clearing CurrentMedia sends empty <CurrentMedia></CurrentMedia> while preserving PSM.
            repository.updateCurrentMedia(null).getOrThrow()
            val clearedUux = notification.sent.last { it.verb == "UUX" }.payload!!
            assertEquals("Updated PSM", Msnp18Protocol.parsePersonalMessage(clearedUux))
            assertNull(Msnp18Protocol.parseCurrentMedia(clearedUux))

            // Incoming contact UBX sets currentMedia, preserves across endpoint-only UBX, and clears on disabled/empty/FLN.
            val encodedContactMedia = MsnCurrentMedia.encode(contactTrack)
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:${contact.email}"),
                    payload = "<Data><PSM>Contact PSM</PSM><CurrentMedia>$encodedContactMedia</CurrentMedia></Data>".toByteArray(),
                ),
            )
            withTimeout(2_000) {
                repository.contacts.first { it.single().currentMedia == contactTrack }
            }
            assertEquals("Contact PSM", repository.contacts.value.single().statusMessage)

            // Endpoint-only UBX without <PSM> or <CurrentMedia> preserves contact currentMedia.
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:${contact.email}"),
                    payload = "<Data><EndpointData id=\"{11111111-1111-1111-1111-111111111111}\"><Capabilities>${Msnp18Protocol.ENDPOINT_CAPABILITIES}</Capabilities></EndpointData></Data>".toByteArray(),
                ),
            )
            delay(50)
            assertEquals(contactTrack, repository.contacts.value.single().currentMedia)

            // Disabled CurrentMedia flag clears contact media.
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:${contact.email}"),
                    payload = "<Data><PSM>Contact PSM</PSM><CurrentMedia>\\0Music\\00\\0{0} - {1}\\0Peer Song\\0Peer Artist\\0\\0</CurrentMedia></Data>".toByteArray(),
                ),
            )
            withTimeout(2_000) {
                repository.contacts.first { it.single().currentMedia == null }
            }

            // Re-enable then verify FLN clears contact media.
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:${contact.email}"),
                    payload = "<Data><PSM>Contact PSM</PSM><CurrentMedia>$encodedContactMedia</CurrentMedia></Data>".toByteArray(),
                ),
            )
            withTimeout(2_000) {
                repository.contacts.first { it.single().currentMedia == contactTrack }
            }
            notification.deliver(MsnpCommand("FLN", parameters = listOf("1:${contact.email}")))
            withTimeout(2_000) {
                repository.contacts.first { !it.single().presence.isOnline && it.single().currentMedia == null }
            }

            // Own-account UBX from another MPoP endpoint updates repository.profile.value.currentMedia.
            val encodedDesktopMedia = MsnCurrentMedia.encode(desktopTrack)
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:$email"),
                    payload = "<Data><PSM>Updated PSM</PSM><CurrentMedia>$encodedDesktopMedia</CurrentMedia></Data>".toByteArray(),
                ),
            )
            withTimeout(2_000) {
                repository.profile.first { it.currentMedia == desktopTrack }
            }
            assertEquals(desktopTrack, repository.profile.value.currentMedia)
        } finally {
            repository.logout()
        }
    }

    @Test fun multiClientCurrentMediaPreservesDesktopTrackAcrossPsmPictureEditsAndControllerSequence(): Unit = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val notification = ContractNotificationTransport(email)
        val client = LiveMsnp18Client(
            transport = notification,
            authenticateSso = { _, _, _, _, _ -> SsoToken("ticket", "proof", "contacts", "storage") },
            fetchAddressBook = { _, _, _ -> AddressBookSnapshot(emptyList()) },
            fetchStorageProfile = { _, _ ->
                StorageProfile(
                    profileResourceId = "123!101",
                    photoResourceId = "photo-1",
                    personalStatus = "Initial PSM",
                )
            },
            updateStorageDisplayPicture = { _, _, _, _ -> },
            updateStoragePersonalStatus = { _, _, _, _ -> },
        )
        val repository = MessengerRepository(client)
        val account = AccountIdentity.forServer(email, serverConfig, false)
        val settingsByAccount = mutableMapOf(
            account to NowPlayingSettings(
                enabled = true,
                sourceMode = NowPlayingSourceMode.SelectedAppsOnly,
                selectedPackages = setOf("com.spotify.music"),
            ),
        )
        var sessionsCallback: ((List<MediaSessionSnapshot>) -> Unit)? = null
        val browserTrack = MsnCurrentMedia.music("Browser Video", "Channel")!!
        val phoneTrackA = MsnCurrentMedia.music("Phone Track A", "Artist A")!!
        val desktopTrackB = MsnCurrentMedia.music("Desktop Track B", "Artist B")!!
        val desktopTrackC = MsnCurrentMedia.music("Desktop Track C", "Artist C")!!
        val initialSessions = listOf(
            MediaSessionSnapshot("com.android.chrome", MediaPlaybackCategory.Playing, browserTrack.title, browserTrack.artist, null, "chrome#1"),
            MediaSessionSnapshot("com.spotify.music", MediaPlaybackCategory.Playing, phoneTrackA.title, phoneTrackA.artist, null, "spotify#1"),
        )
        val sessionSource = object : NowPlayingSessionSource {
            override fun start(
                onSessionsChanged: (List<MediaSessionSnapshot>) -> Unit,
                onAccessLost: () -> Unit,
            ): Boolean {
                sessionsCallback = onSessionsChanged
                onSessionsChanged(initialSessions)
                return true
            }
            override fun stop() {
                sessionsCallback = null
            }
        }
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { acc, settings -> settingsByAccount[acc] = settings },
            checkNotificationAccess = { true },
            sessionSource = sessionSource,
            expectsLocalMediaEcho = true,
            debounceMillis = 30L,
            dispatcher = dispatcher,
        )
        try {
            repository.signIn(SignInRequest(email, password, serverConfig)).getOrThrow()
            controller.attach(repository)

            // 1. Outgoing UUX publishes Spotify track A (not browser track).
            withTimeout(2_000) {
                while (notification.sent.none {
                    it.verb == "UUX" && it.payload?.let(Msnp18Protocol::parseCurrentMedia) == phoneTrackA
                }) {
                    delay(10)
                }
            }
            assertFalse(notification.sent.any {
                it.verb == "UUX" && it.payload?.let(Msnp18Protocol::parseCurrentMedia) == browserTrack
            })
            // Simulate Escargot echoing Phone's UUX(A).
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:$email"),
                    payload = "<Data><PSM>Initial PSM</PSM><CurrentMedia>${MsnCurrentMedia.encode(phoneTrackA)}</CurrentMedia></Data>".toByteArray(),
                ),
            )
            delay(30)

            // 2. Desktop sends UBX(B).
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:$email"),
                    payload = "<Data><PSM>Initial PSM</PSM><CurrentMedia>${MsnCurrentMedia.encode(desktopTrackB)}</CurrentMedia></Data>".toByteArray(),
                ),
            )
            withTimeout(2_000) {
                repository.observedAccountMedia.first { it?.media == desktopTrackB }
            }

            // 3. Updating PSM and display picture preserves Desktop's track B in outgoing UUX payloads.
            repository.updateStatusMessage("Editing PSM").getOrThrow()
            val psmUux = notification.sent.last { it.verb == "UUX" }.payload!!
            assertEquals("Editing PSM", Msnp18Protocol.parsePersonalMessage(psmUux))
            assertEquals(desktopTrackB, Msnp18Protocol.parseCurrentMedia(psmUux))

            val uuxCountBeforePicture = notification.sent.count { it.verb == "UUX" }
            client.changeDisplayPicture(mockDisplayPictureBytes())
            assertTrue(notification.sent.count { it.verb == "UUX" } > uuxCountBeforePicture)
            val pictureUux = notification.sent.last { it.verb == "UUX" }.payload!!
            assertEquals(desktopTrackB, Msnp18Protocol.parseCurrentMedia(pictureUux))

            // 4. Phone pauses A -> no outgoing UUX clear is sent.
            val uuxCountBeforePause = notification.sent.count { it.verb == "UUX" }
            sessionsCallback?.invoke(
                listOf(
                    MediaSessionSnapshot("com.android.chrome", MediaPlaybackCategory.Playing, browserTrack.title, browserTrack.artist, null, "chrome#1"),
                    MediaSessionSnapshot("com.spotify.music", MediaPlaybackCategory.Inactive, phoneTrackA.title, phoneTrackA.artist, null, "spotify#1"),
                ),
            )
            delay(80)
            assertEquals(uuxCountBeforePause, notification.sent.count { it.verb == "UUX" })

            // 5. Phone resumes A -> outgoing UUX publishes A.
            sessionsCallback?.invoke(initialSessions)
            withTimeout(2_000) {
                while (notification.sent.count { it.verb == "UUX" } <= uuxCountBeforePause) delay(10)
            }
            assertEquals(
                phoneTrackA,
                Msnp18Protocol.parseCurrentMedia(notification.sent.last { it.verb == "UUX" }.payload!!),
            )

            // 6. Changing filter to empty selection clears CurrentMedia while preserving PSM.
            controller.updateSourceSelection(NowPlayingSourceMode.SelectedAppsOnly, emptySet())
            withTimeout(2_000) {
                while (notification.sent.last { it.verb == "UUX" }.payload?.let(Msnp18Protocol::parseCurrentMedia) != null) {
                    delay(10)
                }
            }
            val clearedUux = notification.sent.last { it.verb == "UUX" }.payload!!
            assertEquals("Editing PSM", Msnp18Protocol.parsePersonalMessage(clearedUux))
            assertNull(Msnp18Protocol.parseCurrentMedia(clearedUux))

            // 7. Desktop starts C -> Phone disables sharing -> no outgoing UUX clear is sent.
            notification.deliver(
                MsnpCommand(
                    verb = "UBX",
                    parameters = listOf("1:$email"),
                    payload = "<Data><PSM>Editing PSM</PSM><CurrentMedia>${MsnCurrentMedia.encode(desktopTrackC)}</CurrentMedia></Data>".toByteArray(),
                ),
            )
            withTimeout(2_000) {
                controller.uiState.first { it.isAccountMediaFromOtherClient && it.accountMedia == desktopTrackC }
            }
            val uuxCountBeforeDisable = notification.sent.count { it.verb == "UUX" }
            controller.setEnabled(false)
            withTimeout(2_000) {
                controller.uiState.first { !it.enabled }
            }
            delay(80)
            assertEquals(uuxCountBeforeDisable, notification.sent.count { it.verb == "UUX" })

            // LiveMsnp18Client.changeCurrentMediaIfMatches rejects mismatched expectation without sending UUX.
            assertFalse(client.changeCurrentMediaIfMatches(null, phoneTrackA))
            assertEquals(uuxCountBeforeDisable, notification.sent.count { it.verb == "UUX" })
            assertTrue(client.changeCurrentMediaIfMatches(null, desktopTrackC))
            val explicitClearPayload = notification.sent.last { it.verb == "UUX" }.payload!!
            assertTrue(notification.sent.count { it.verb == "UUX" } > uuxCountBeforeDisable)
            assertTrue(Msnp18Protocol.hasCurrentMediaElement(explicitClearPayload))
            assertNull(Msnp18Protocol.parseCurrentMedia(explicitClearPayload))
        } finally {
            controller.close()
            repository.logout()
            executor.shutdownNow()
        }
    }
}

private fun parseSwitchboardMimeHeaders(payload: ByteArray): Map<String, String> {
    val text = payload.toString(Charsets.UTF_8)
    val head = text.substringBefore("\r\n\r\n")
    return head.split("\r\n").mapNotNull { line ->
        val idx = line.indexOf(':')
        if (idx <= 0) null else line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
    }.toMap()
}

private class RecordingContactDisplayPictureCache(
    private val cached: CachedContactDisplayPicture,
) : ContactDisplayPictureCache {
    @Volatile
    private var current: CachedContactDisplayPicture? = cached

    @Volatile
    var stored: CachedContactDisplayPicture? = null

    @Volatile
    var removedContactEmail: String? = null

    override suspend fun load(
        accountEmail: String,
        contactEmails: Collection<String>,
    ): Map<String, CachedContactDisplayPicture> = current?.let { currentPicture ->
        contactEmails.associate { it.lowercase() to currentPicture }
    }.orEmpty()

    override suspend fun store(
        accountEmail: String,
        contactEmail: String,
        picture: MsnDisplayPicture,
        bytes: ByteArray,
    ) {
        val cachedPicture = CachedContactDisplayPicture(picture, bytes.copyOf())
        current = cachedPicture
        stored = cachedPicture
    }

    override suspend fun remove(
        accountEmail: String,
        contactEmail: String,
    ) {
        current = null
        removedContactEmail = contactEmail
    }
}

private class ContractNotificationTransport(
    private val signedInEmail: String,
) : MsnpTransport {
    val sent = CopyOnWriteArrayList<MsnpCommand>()
    val gracefulCloseCommands = CopyOnWriteArrayList<MsnpCommand>()
    private var incoming = Channel<MsnpCommand>(Channel.UNLIMITED)
    var readTimeoutMillis: Int? = null
        private set
    var connectedHost: String? = null
        private set
    var connectedPort: Int? = null
        private set
    private var failNextChg = false
    private var challengeBeforeAdl: String? = null
    var autoReplyXfr = true

    fun failNextChg() {
        failNextChg = true
    }

    fun deliverChallengeBeforeAdl(challenge: String) {
        challengeBeforeAdl = challenge
    }

    override suspend fun connect(host: String, port: Int, timeoutMillis: Int) {
        connectedHost = host
        connectedPort = port
        incoming = Channel(Channel.UNLIMITED)
    }

    override suspend fun send(command: MsnpCommand) {
        if (command.verb == "CHG" && failNextChg) {
            failNextChg = false
            throw IOException("mock notification write failure")
        }
        sent += command
        when (command.verb) {
            "VER" -> deliver(
                MsnpCommand("VER", command.transactionId, listOf(Msnp18Protocol.VERSION, "CVR0")),
            )
            "CVR" -> deliver(MsnpCommand("CVR", command.transactionId, listOf("14.0.8117.0416")))
            "USR" -> if (command.parameters.getOrNull(1) == "I") {
                deliver(
                    MsnpCommand(
                        "USR",
                        command.transactionId,
                        listOf("SSO", "S", "MBI_KEY_OLD", "mock-nonce"),
                    ),
                )
            } else {
                deliver(
                    MsnpCommand(
                        "USR",
                        command.transactionId,
                        listOf("OK", signedInEmail, "1", "0"),
                    ),
                )
            }
            "XFR" -> if (autoReplyXfr) {
                deliver(
                    MsnpCommand(
                        "XFR",
                        command.transactionId,
                        listOf("SB", "mock-switchboard.example:1864", "CKI", "mock-key"),
                    ),
                )
            }
            "ADL", "RML" -> {
                challengeBeforeAdl?.let { challenge ->
                    challengeBeforeAdl = null
                    deliver(MsnpCommand("CHL", 0, listOf(challenge)))
                }
                deliver(MsnpCommand(command.verb, command.transactionId, listOf("OK")))
            }
        }
    }

    override suspend fun receive(): MsnpCommand = incoming.receive()

    override fun setReadTimeout(timeoutMillis: Int) {
        readTimeoutMillis = timeoutMillis
    }

    fun deliver(command: MsnpCommand) {
        check(incoming.trySend(command).isSuccess)
    }

    fun disconnect(error: Throwable) {
        incoming.close(error)
    }

    override fun closeGracefully(command: MsnpCommand) {
        gracefulCloseCommands += command
        close()
    }

    override fun close() {
        incoming.close()
    }
}

private class ContractSwitchboardTransport(
    private val signedInEmail: String,
    private val contactEmail: String,
    private val initialParticipants: List<String> = listOf(contactEmail),
) : MsnpTransport {
    val sent = CopyOnWriteArrayList<MsnpCommand>()
    val closed = CompletableDeferred<Unit>()
    private val incoming = Channel<MsnpCommand>(Channel.UNLIMITED)
    var remotePicture: LocalDisplayPicture? = null
    var remoteWink: LocalDisplayPicture? = null
    var textDeliveryGate: CompletableDeferred<Unit>? = null
    var nudgeDeliveryGate: CompletableDeferred<Unit>? = null
    var rejectText: Boolean = false
    var rejectInvitations: Boolean = false
    var timeoutJoining: Boolean = false
    var stallJoining: Boolean = false
    var afterClose: (() -> Unit)? = null
    private var remotePeer: MsnpP2pSession? = null
    private val receivedPictures = Channel<ByteArray>(Channel.UNLIMITED)

    suspend fun requestSignedInPicture(picture: MsnDisplayPicture): ByteArray {
        requireNotNull(remotePeer).requestDisplayPicture(picture)
        return receivedPictures.receive()
    }

    override suspend fun connect(host: String, port: Int, timeoutMillis: Int) = Unit

    override suspend fun send(command: MsnpCommand) {
        sent += command
        when (command.verb) {
            "ANS" -> {
                initialParticipants.forEachIndexed { index, participant -> deliver(MsnpCommand("IRO",
                    command.transactionId, listOf((index + 1).toString(), initialParticipants.size.toString(),
                        participant, "Name", "0:0"))) }
                deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
            }
            "USR" -> deliver(
                MsnpCommand("USR", command.transactionId, listOf("OK", signedInEmail, "Mock User")),
            )
            "CAL" -> {
                if (rejectInvitations) throw IOException("Switchboard invitation failed")
                val invitee = command.parameters.first()
                deliver(MsnpCommand("CAL", command.transactionId, listOf("RINGING", "4242")))
                if (stallJoining && invitee == contactEmail) return
                if (timeoutJoining && invitee == contactEmail) {
                    incoming.close(java.net.SocketTimeoutException("Read timed out"))
                    return
                }
                deliver(MsnpCommand("JOI", parameters = listOf(invitee, "NLN", "0:0")))
            }
            "MSG" -> {
                if (command.parameters.firstOrNull() == "A") {
                    textDeliveryGate?.await()
                    if (rejectText) throw IOException("Message send failed")
                }
                val message = parseSwitchboardMime(requireNotNull(command.payload))
                if (message == SwitchboardMimeMessage.Nudge) nudgeDeliveryGate?.await()
                if (message is SwitchboardMimeMessage.P2p) {
                    val peer = remotePeer ?: MsnpP2pSession(
                        localEmail = contactEmail,
                        remoteEmail = signedInEmail,
                        sendPacket = { packet ->
                            val payload = Msnp18Protocol.p2pPayload(signedInEmail, packet)
                            deliver(
                                MsnpCommand(
                                    verb = "MSG",
                                    parameters = listOf(
                                        contactEmail,
                                        "Mock Contact",
                                        payload.size.toString(),
                                    ),
                                    payload = payload,
                                ),
                            )
                        },
                        localPicture = { remotePicture },
                        localWink = { hash -> remoteWink?.takeIf { it.metadata.sha1d == hash } },
                        onDisplayPicture = { receivedPictures.trySend(it) },
                    ).also { remotePeer = it }
                    peer.handle(message.bytes)
                }
                if (command.parameters.firstOrNull() == "D") {
                    deliver(MsnpCommand("ACK", command.transactionId))
                }
            }
        }
    }

    override suspend fun receive(): MsnpCommand = incoming.receive()

    fun deliver(command: MsnpCommand) {
        check(incoming.trySend(command).isSuccess)
    }

    override fun close() {
        incoming.close()
        if (closed.complete(Unit)) afterClose?.invoke()
    }
}

private class EndpointSwitchboardTransport(
    private val signedInEmail: String,
    private val ownEndpointId: String,
    private val picturesByEndpoint: Map<String, LocalDisplayPicture?>,
) : MsnpTransport {
    val requestedEndpoints = CopyOnWriteArrayList<String>()
    private var incoming = Channel<MsnpCommand>(Channel.UNLIMITED)
    private val remotePeers = ConcurrentHashMap<String, MsnpP2pSession>()

    override suspend fun connect(host: String, port: Int, timeoutMillis: Int) {
        incoming = Channel(Channel.UNLIMITED)
    }

    override suspend fun send(command: MsnpCommand) {
        when (command.verb) {
            "USR" -> incoming.trySend(MsnpCommand("USR", command.transactionId, listOf("OK", signedInEmail, "User")))
            "CAL" -> {
                val invitee = command.parameters.first()
                incoming.trySend(MsnpCommand("CAL", command.transactionId, listOf("RINGING", "4242")))
                incoming.trySend(MsnpCommand("JOI", parameters = listOf(invitee, "NLN", "0:0")))
            }
            "MSG" -> {
                val message = parseSwitchboardMime(requireNotNull(command.payload))
                if (message is SwitchboardMimeMessage.P2p) {
                    val destEndpoint = message.destination?.substringAfter(';', "")?.trim('{', '}') ?: return
                    requestedEndpoints += destEndpoint
                    val peer = remotePeers.computeIfAbsent(destEndpoint) { ep ->
                        MsnpP2pSession(
                            localEmail = signedInEmail,
                            remoteEmail = signedInEmail,
                            localEndpointId = ep,
                            remoteEndpointId = ownEndpointId,
                            sendPacket = { packet ->
                                val payload = Msnp18Protocol.p2pPayload(
                                    destination = "$signedInEmail;{$ownEndpointId}",
                                    packet = packet,
                                    source = "$signedInEmail;{$ep}",
                                )
                                incoming.trySend(
                                    MsnpCommand(
                                        verb = "MSG",
                                        parameters = listOf(
                                            "$signedInEmail;{$ep}",
                                            "User",
                                            payload.size.toString(),
                                        ),
                                        payload = payload,
                                    ),
                                )
                            },
                            localPicture = { picturesByEndpoint[ep] },
                            onDisplayPicture = {},
                        )
                    }
                    peer.handle(message.bytes)
                }
                if (command.parameters.firstOrNull() == "D") {
                    incoming.trySend(MsnpCommand("ACK", command.transactionId))
                }
            }
        }
    }

    override suspend fun receive(): MsnpCommand = incoming.receive()
    override fun setReadTimeout(timeoutMillis: Int) = Unit
    override fun close() {
        incoming.close()
    }
}
