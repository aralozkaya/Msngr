package org.aralozkaya.msngr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.aralozkaya.msngr.data.ChatMessage
import org.aralozkaya.msngr.data.Contact
import org.aralozkaya.msngr.data.MessengerEvent
import org.aralozkaya.msngr.data.MessengerRepository
import org.aralozkaya.msngr.data.MockServerData
import org.aralozkaya.msngr.data.MsnpClient
import org.aralozkaya.msngr.data.SignInRequest
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.protocol.CurrentMedia
import org.aralozkaya.msngr.protocol.MsnCurrentMedia
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

class NowPlayingMonitorTest {
    @Test
    fun selectorPrefersPlayingOverPausedFallsBackToTransitioningAndFiltersSelectedApps() {
        val ownPackage = "org.aralozkaya.msngr"
        val sessions = listOf(
            MediaSessionSnapshot(ownPackage, MediaPlaybackCategory.Playing, "Wink Sound", "Msngr", null),
            MediaSessionSnapshot("com.android.chrome", MediaPlaybackCategory.Playing, "Browser Video", "Channel", null),
            MediaSessionSnapshot("com.spotify.music", MediaPlaybackCategory.Playing, "Active Song", "Artist B", "Album B"),
            MediaSessionSnapshot("com.google.android.apps.youtube.music", MediaPlaybackCategory.Inactive, "Paused Track", "Artist A", null),
        )
        // All apps picks browser first per Android's session order.
        val allSelected = NowPlayingMediaSelector.selectCurrentMedia(
            sessions,
            ownPackage,
            NowPlayingSourceMode.AllApps,
        )
        assertEquals("Browser Video - Channel", allSelected?.displayText)

        // Selected apps only picks Spotify even though the browser is ahead of it.
        val spotifyOnly = NowPlayingMediaSelector.selectCurrentMedia(
            sessions,
            ownPackage,
            NowPlayingSourceMode.SelectedAppsOnly,
            setOf("com.spotify.music"),
        )
        assertEquals("Active Song - Artist B", spotifyOnly?.displayText)
        assertEquals("Album B", spotifyOnly?.album)

        // Empty selection returns null and never falls back to All apps.
        assertNull(
            NowPlayingMediaSelector.selectCurrentMedia(
                sessions,
                ownPackage,
                NowPlayingSourceMode.SelectedAppsOnly,
                emptySet(),
            ),
        )

        // Newly installed app stays excluded unless explicitly included.
        val withNewApp = sessions + MediaSessionSnapshot(
            "com.example.newplayer",
            MediaPlaybackCategory.Playing,
            "New App Track",
            "New Artist",
            null,
        )
        assertEquals(
            "Active Song - Artist B",
            NowPlayingMediaSelector.selectCurrentMedia(
                withNewApp,
                ownPackage,
                NowPlayingSourceMode.SelectedAppsOnly,
                setOf("com.spotify.music"),
            )?.displayText,
        )

        val bufferingOnly = listOf(
            MediaSessionSnapshot("com.spotify.music", MediaPlaybackCategory.Transitioning, "Next Track", "Artist C", null),
        )
        assertEquals(
            "Next Track - Artist C",
            NowPlayingMediaSelector.selectCurrentMedia(bufferingOnly, ownPackage)?.displayText,
        )

        val untitledAndPaused = listOf(
            MediaSessionSnapshot("com.spotify.music", MediaPlaybackCategory.Playing, "   ", "Artist", null),
            MediaSessionSnapshot("org.videolan.vlc", MediaPlaybackCategory.Inactive, "Stopped", "Artist", null),
        )
        assertNull(NowPlayingMediaSelector.selectCurrentMedia(untitledAndPaused, ownPackage))
    }

    @Test
    fun appDiscoveryMergesInstalledActiveAndSavedDeduplicatesAndExcludesOwnPackage() {
        val merged = NowPlayingAppDiscovery.mergeDiscoveredApps(
            installedApps = listOf(
                DiscoverableMediaApp("org.aralozkaya.msngr", "Msngr", hasResolvedLabel = true),
                DiscoverableMediaApp("com.spotify.music", "Spotify", hasResolvedLabel = true),
                DiscoverableMediaApp("org.videolan.vlc", "VLC", hasResolvedLabel = true),
            ),
            activePackages = setOf("com.android.chrome", "com.spotify.music", "org.aralozkaya.msngr"),
            savedPackages = setOf("com.spotify.music", "com.removed.player"),
            ownPackageName = "org.aralozkaya.msngr",
        )

        assertEquals(
            listOf("com.android.chrome", "com.spotify.music", "com.removed.player", "org.videolan.vlc"),
            merged.map { it.packageName },
        )
        val spotify = merged.first { it.packageName == "com.spotify.music" }
        assertTrue(spotify.isActiveSession)
        assertTrue(spotify.hasResolvedLabel)
        val saved = merged.first { it.packageName == "com.removed.player" }
        assertFalse(saved.hasResolvedLabel)
        assertFalse(saved.isActiveSession)
    }

    @Test
    fun controllerIsOffByDefaultAndDoesNotClearRemoteMediaOnSignIn() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val client = RecordingMediaClient()
        val repository = MessengerRepository(client)
        val source = FakeNowPlayingSessionSource()
        val settingsByAccount = mutableMapOf<AccountIdentity, NowPlayingSettings>()
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { account, settings -> settingsByAccount[account] = settings },
            checkNotificationAccess = { true },
            sessionSource = source,
            debounceMillis = 40L,
            dispatcher = dispatcher,
        )
        try {
            val request = SignInRequest(
                MockServerData.ACCOUNT_EMAIL,
                MockServerData.ACCOUNT_PASSWORD,
                ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides()),
            )
            repository.signIn(request).getOrThrow()
            controller.attach(repository)
            delay(80)

            assertFalse(controller.uiState.value.enabled)
            assertFalse(controller.uiState.value.requiresSourceSetup)
            assertFalse(source.isStarted)
            assertTrue(client.mediaPublications.isEmpty())
        } finally {
            controller.close()
            repository.logout()
            executor.shutdownNow()
        }
    }

    @Test
    fun controllerDebouncesTransitionsClearsOnPauseOrDisableAndPreservesStatusMessage() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val client = RecordingMediaClient()
        val repository = MessengerRepository(client)
        val source = FakeNowPlayingSessionSource()
        val settingsByAccount = mutableMapOf<AccountIdentity, NowPlayingSettings>()
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { account, settings -> settingsByAccount[account] = settings },
            checkNotificationAccess = { true },
            sessionSource = source,
            debounceMillis = 80L,
            dispatcher = dispatcher,
        )
        val trackA = MsnCurrentMedia.music("Song A", "Artist A")!!
        val trackB = MsnCurrentMedia.music("Song B", "Artist B")!!
        val trackC = MsnCurrentMedia.music("Song C", "Artist C")!!
        try {
            val request = SignInRequest(
                MockServerData.ACCOUNT_EMAIL,
                MockServerData.ACCOUNT_PASSWORD,
                ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides()),
            )
            repository.signIn(request).getOrThrow()
            repository.updateStatusMessage("Keep this PSM").getOrThrow()
            controller.attach(repository)

            source.initialSessions = listOf(snapshot("com.spotify.music", trackA))
            controller.confirmSourceAndEnable(NowPlayingSourceMode.AllApps)
            withTimeout(2_000) {
                controller.uiState.first { it.enabled && it.detectedMedia == trackA }
            }
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != trackA) delay(10)
            }
            assertEquals("Keep this PSM", repository.profile.value.statusMessage)

            // Rapid transitions should coalesce into only the final track.
            source.emitSessions(listOf(snapshot("com.spotify.music", trackB)))
            delay(15)
            source.emitSessions(listOf(snapshot("com.spotify.music", trackC)))
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != trackC) delay(10)
            }
            assertFalse(trackB in client.mediaPublications)

            // Pausing clears <CurrentMedia> while leaving statusMessage untouched.
            source.emitSessions(emptyList())
            withTimeout(2_000) {
                while (client.mediaPublications.isEmpty() || client.mediaPublications.last() != null) delay(10)
            }
            assertNull(repository.profile.value.currentMedia)
            assertEquals("Keep this PSM", repository.profile.value.statusMessage)

            // Play again, then disable immediately clears without waiting for debounce.
            source.emitSessions(listOf(snapshot("com.spotify.music", trackA)))
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != trackA) delay(10)
            }
            controller.setEnabled(false)
            withTimeout(2_000) {
                controller.uiState.first { !it.enabled && it.detectedMedia == null }
            }
            withTimeout(2_000) {
                while (client.mediaPublications.last() != null) delay(10)
            }
            assertFalse(source.isStarted)
            assertEquals("Keep this PSM", repository.profile.value.statusMessage)
        } finally {
            controller.close()
            repository.logout()
            executor.shutdownNow()
        }
    }

    @Test
    fun controllerHandlesPermissionRevocationReconnectAccountSwitchAndLogout() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val client = RecordingMediaClient()
        val repository = MessengerRepository(client)
        val source = FakeNowPlayingSessionSource()
        var accessGranted = true
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val accountOne = AccountIdentity.forServer("one@example.com", server, false)
        val settingsByAccount = mutableMapOf(
            accountOne to NowPlayingSettings(enabled = true, sourceMode = NowPlayingSourceMode.AllApps),
        )
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { account, settings -> settingsByAccount[account] = settings },
            checkNotificationAccess = { accessGranted },
            sessionSource = source,
            debounceMillis = 30L,
            dispatcher = dispatcher,
        )
        val track = MsnCurrentMedia.music("Reconnect Song", "Artist")!!
        try {
            source.initialSessions = listOf(snapshot("com.spotify.music", track))
            controller.attach(repository)
            repository.signIn(SignInRequest("one@example.com", "pw", server)).getOrThrow()
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != track) delay(10)
            }

            // Connection lost -> reconnect re-publishes current media.
            val beforeReconnectCount = client.mediaPublications.size
            client.events.emit(MessengerEvent.ConnectionLost("Dropped"))
            withTimeout(2_000) {
                repository.connectionIssue.first { it != null }
            }
            repeat(3) { withContext(dispatcher) {} }
            repository.reconnect().getOrThrow()
            withTimeout(2_000) {
                while (client.mediaPublications.size <= beforeReconnectCount) delay(10)
            }
            assertEquals(track, client.mediaPublications.last())

            // Revoking permission stops monitoring and clears published media.
            accessGranted = false
            source.emitAccessLost()
            withTimeout(2_000) {
                controller.uiState.first { !it.hasNotificationAccess && it.detectedMedia == null }
            }
            withTimeout(2_000) {
                while (client.mediaPublications.last() != null) delay(10)
            }
            assertFalse(source.isStarted)

            // Restore permission, verify logout stops monitoring, and account two stays off by default.
            accessGranted = true
            controller.refreshState()
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != track) delay(10)
            }
            assertTrue(source.isStarted)

            repository.logout()
            withTimeout(2_000) {
                controller.uiState.first { !it.enabled && it.detectedMedia == null }
            }
            assertFalse(source.isStarted)

            val publicationsBeforeAccountTwo = client.mediaPublications.size
            repository.signIn(SignInRequest("two@example.com", "pw", server)).getOrThrow()
            delay(80)
            assertEquals(publicationsBeforeAccountTwo, client.mediaPublications.size)
            assertFalse(controller.uiState.value.enabled)
            assertFalse(source.isStarted)
        } finally {
            controller.close()
            repository.logout()
            executor.shutdownNow()
        }
    }

    @Test
    fun controllerPausesPublicationDuringPendingMigrationAndCompletesOnEmptySelection() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val client = RecordingMediaClient()
        val repository = MessengerRepository(client)
        val source = FakeNowPlayingSessionSource()
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val legacyEnabledAccount = AccountIdentity.forServer("legacy@example.com", server, false)
        val legacyDisabledAccount = AccountIdentity.forServer("off@example.com", server, false)
        val settingsByAccount = mutableMapOf(
            legacyEnabledAccount to NowPlayingSettings(enabled = true, sourceMode = null),
            legacyDisabledAccount to NowPlayingSettings(enabled = false, sourceMode = null),
        )
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { account, settings -> settingsByAccount[account] = settings },
            checkNotificationAccess = { true },
            sessionSource = source,
            debounceMillis = 30L,
            dispatcher = dispatcher,
        )
        val track = MsnCurrentMedia.music("Song A", "Artist A")!!
        try {
            source.initialSessions = listOf(snapshot("com.spotify.music", track))
            controller.attach(repository)

            // Legacy enabled account with missing sourceMode pauses publication on background sign-in and reconnect.
            repository.signIn(SignInRequest("legacy@example.com", "pw", server)).getOrThrow()
            withTimeout(2_000) {
                controller.uiState.first { it.requiresSourceSetup }
            }
            delay(80)
            assertFalse(source.isStarted)
            assertTrue(client.mediaPublications.isEmpty())

            client.events.emit(MessengerEvent.ConnectionLost("Dropped"))
            withTimeout(2_000) { repository.connectionIssue.first { it != null } }
            repeat(3) { withContext(dispatcher) {} }
            repository.reconnect().getOrThrow()
            delay(80)
            assertTrue(controller.uiState.value.requiresSourceSetup)
            assertFalse(source.isStarted)
            assertTrue(client.mediaPublications.isEmpty())

            // Saving an empty SelectedAppsOnly selection completes setup without falling back to AllApps.
            controller.confirmSourceAndEnable(NowPlayingSourceMode.SelectedAppsOnly, emptySet())
            withTimeout(2_000) {
                controller.uiState.first {
                    !it.requiresSourceSetup &&
                        it.enabled &&
                        it.sourceMode == NowPlayingSourceMode.SelectedAppsOnly &&
                        it.selectedPackages.isEmpty()
                }
            }
            delay(80)
            assertTrue(client.mediaPublications.isEmpty())
            assertNull(controller.uiState.value.detectedMedia)

            // Account with sharing off does not prompt for setup.
            repository.signIn(SignInRequest("off@example.com", "pw", server)).getOrThrow()
            withTimeout(2_000) {
                controller.uiState.first { !it.enabled && !it.requiresSourceSetup }
            }
            assertFalse(source.isStarted)
            assertTrue(client.mediaPublications.isEmpty())
        } finally {
            controller.close()
            repository.logout()
            executor.shutdownNow()
        }
    }

    @Test
    fun controllerFollowsLatestPlaybackEventAcrossMultipleClientsAndIgnoresBufferingAndDuplicates() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val client = RecordingMediaClient()
        val repository = MessengerRepository(client)
        val source = FakeNowPlayingSessionSource()
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val account = AccountIdentity.forServer("multi@example.com", server, false)
        val settingsByAccount = mutableMapOf(
            account to NowPlayingSettings(
                enabled = true,
                sourceMode = NowPlayingSourceMode.SelectedAppsOnly,
                selectedPackages = setOf("com.spotify.music"),
            ),
        )
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { acc, settings -> settingsByAccount[acc] = settings },
            checkNotificationAccess = { true },
            sessionSource = source,
            expectsLocalMediaEcho = true,
            debounceMillis = 30L,
            dispatcher = dispatcher,
        )
        val trackA = MsnCurrentMedia.music("Song A", "Artist A")!!
        val trackB = MsnCurrentMedia.music("Desktop B", "Artist B")!!
        val trackC = MsnCurrentMedia.music("Desktop C", "Artist C")!!
        val browserTrack = MsnCurrentMedia.music("Browser Clip", "Tube")!!
        try {
            source.initialSessions = listOf(
                snapshot("com.android.chrome", browserTrack),
                snapshot("com.spotify.music", trackA),
            )
            controller.attach(repository)
            repository.signIn(SignInRequest("multi@example.com", "pw", server)).getOrThrow()
            // 1. Phone shares A (browser excluded). Simulate Escargot echoing A back once.
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != trackA) delay(10)
            }
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackA))
            delay(30)

            // 2. Desktop shares B -> B stays visible, UI distinguishes remote status from local preview.
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackB))
            withTimeout(2_000) {
                controller.uiState.first {
                    it.isAccountMediaFromOtherClient &&
                        it.accountMedia == trackB &&
                        it.detectedMedia == trackA
                }
            }
            val publicationsAtB = client.mediaPublications.size

            // Duplicate metadata callback and buffering flicker do not displace B.
            source.emitSessions(
                listOf(
                    snapshot("com.android.chrome", browserTrack),
                    snapshot("com.spotify.music", trackA, MediaPlaybackCategory.Transitioning),
                ),
            )
            delay(60)
            source.emitSessions(
                listOf(
                    snapshot("com.android.chrome", browserTrack),
                    snapshot("com.spotify.music", trackA, MediaPlaybackCategory.Playing),
                ),
            )
            delay(60)
            assertEquals(publicationsAtB, client.mediaPublications.size)

            // 3. Phone reconnects while A is still playing -> B stays visible.
            client.events.emit(MessengerEvent.ConnectionLost("Dropped"))
            withTimeout(2_000) { repository.connectionIssue.first { it != null } }
            repeat(3) { withContext(dispatcher) {} }
            client.nextSignInMedia = trackB
            repository.reconnect().getOrThrow()
            delay(80)
            assertEquals(publicationsAtB, client.mediaPublications.size)
            assertEquals(trackB, controller.uiState.value.accountMedia)

            // 4. Phone pauses A -> B stays visible (no destructive clear!).
            source.emitSessions(
                listOf(
                    snapshot("com.android.chrome", browserTrack),
                    snapshot("com.spotify.music", trackA, MediaPlaybackCategory.Inactive),
                ),
            )
            delay(80)
            assertEquals(publicationsAtB, client.mediaPublications.size)

            // 5. Phone resumes A -> A becomes visible again.
            source.emitSessions(
                listOf(
                    snapshot("com.android.chrome", browserTrack),
                    snapshot("com.spotify.music", trackA, MediaPlaybackCategory.Playing),
                ),
            )
            withTimeout(2_000) {
                while (client.mediaPublications.size <= publicationsAtB) delay(10)
            }
            assertEquals(trackA, client.mediaPublications.last())
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackA))

            // 6. Desktop starts C -> Phone disables sharing -> C stays visible (no clear).
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackC))
            withTimeout(2_000) {
                controller.uiState.first { it.isAccountMediaFromOtherClient && it.accountMedia == trackC }
            }
            val publicationsBeforeDisable = client.mediaPublications.size
            controller.setEnabled(false)
            withTimeout(2_000) {
                controller.uiState.first { !it.enabled }
            }
            delay(80)
            assertEquals(publicationsBeforeDisable, client.mediaPublications.size)
        } finally {
            controller.close()
            repository.logout()
            executor.shutdownNow()
        }
    }

    @Test
    fun controllerPreservesRemoteMediaDuringMigrationConfirmationAndWhenIdenticalOrSuperseded() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val client = RecordingMediaClient()
        val repository = MessengerRepository(client)
        val source = FakeNowPlayingSessionSource()
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val account = AccountIdentity.forServer("edge@example.com", server, false)
        val settingsByAccount = mutableMapOf(
            account to NowPlayingSettings(enabled = true, sourceMode = null),
        )
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { acc, settings -> settingsByAccount[acc] = settings },
            checkNotificationAccess = { true },
            sessionSource = source,
            expectsLocalMediaEcho = true,
            debounceMillis = 30L,
            dispatcher = dispatcher,
        )
        val trackA = MsnCurrentMedia.music("Shared Song", "Artist")!!
        val trackB = MsnCurrentMedia.music("Desktop Song", "Other Artist")!!
        val trackD = MsnCurrentMedia.music("Delayed Song", "Delayed Artist")!!
        try {
            source.initialSessions = listOf(snapshot("com.spotify.music", trackA))
            controller.attach(repository)
            repository.signIn(SignInRequest("edge@example.com", "pw", server)).getOrThrow()

            // Desktop shares B while Phone migration setup is pending.
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackB))
            withTimeout(2_000) {
                controller.uiState.first { it.requiresSourceSetup && it.accountMedia == trackB }
            }
            // Confirming migration must use the initial snapshot as baseline and NOT displace B.
            controller.confirmSourceAndEnable(NowPlayingSourceMode.AllApps)
            withTimeout(2_000) {
                controller.uiState.first { !it.requiresSourceSetup && it.detectedMedia == trackA }
            }
            delay(80)
            assertTrue(client.mediaPublications.isEmpty())
            assertTrue(controller.uiState.value.isAccountMediaFromOtherClient)

            // Delayed in-flight send superseded by newer Desktop UBX must not steal ownership or overwrite profile.
            val gateEntered = CompletableDeferred<Unit>()
            val sendGate = CompletableDeferred<Unit>()
            client.gateEntered = gateEntered
            client.nextMediaGate = sendGate
            val seqBeforeDesktop = repository.currentObservedMediaSequence
            source.emitSessions(listOf(snapshot("com.spotify.music", trackD)))
            withTimeout(2_000) { gateEntered.await() }
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackB))
            withTimeout(2_000) {
                repository.observedAccountMedia.first {
                    it != null && it.sequence > seqBeforeDesktop && it.media == trackB
                }
                repository.profile.first { it.currentMedia == trackB }
            }
            sendGate.complete(Unit)
            delay(60)
            assertEquals(trackB, repository.profile.value.currentMedia)
            assertTrue(controller.uiState.value.isAccountMediaFromOtherClient)

            // Identical track on both devices: Phone starts A, gets its own echo, then receives
            // an unsolicited UBX(A) from Desktop -> becomes ambiguous and avoids destructive clear on pause.
            source.emitSessions(emptyList())
            val trackZ = MsnCurrentMedia.music("Unique Track", "Solo Artist")!!
            source.emitSessions(listOf(snapshot("com.spotify.music", trackZ)))
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != trackZ) delay(10)
            }
            // Server echo of Phone's UUX(trackZ)
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackZ))
            delay(30)
            // Unsolicited UBX(trackZ) from Desktop playing the identical track
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackZ))
            withTimeout(2_000) {
                controller.uiState.first { it.isAccountMediaFromOtherClient && it.accountMedia == trackZ }
            }
            val publicationsBeforePause = client.mediaPublications.size
            source.emitSessions(emptyList())
            delay(80)
            assertEquals(publicationsBeforePause, client.mediaPublications.size)
        } finally {
            controller.close()
            repository.logout()
            executor.shutdownNow()
        }
    }

    @Test
    fun controllerAppliesFilterChangesImmediatelyWhenPhoneOwnsAndPreservesRemoteStatus() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val client = RecordingMediaClient()
        val repository = MessengerRepository(client)
        val source = FakeNowPlayingSessionSource()
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val account = AccountIdentity.forServer("filter@example.com", server, false)
        val settingsByAccount = mutableMapOf(
            account to NowPlayingSettings(
                enabled = true,
                sourceMode = NowPlayingSourceMode.SelectedAppsOnly,
                selectedPackages = setOf("com.spotify.music"),
            ),
        )
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { acc, settings -> settingsByAccount[acc] = settings },
            checkNotificationAccess = { true },
            sessionSource = source,
            debounceMillis = 500L,
            dispatcher = dispatcher,
        )
        val spotifyTrack = MsnCurrentMedia.music("Spotify Song", "Artist 1")!!
        val ytTrack = MsnCurrentMedia.music("YT Song", "Artist 2")!!
        val desktopTrack = MsnCurrentMedia.music("Desktop Song", "Artist 3")!!
        try {
            source.initialSessions = listOf(
                snapshot("com.spotify.music", spotifyTrack),
                snapshot("com.google.android.apps.youtube.music", ytTrack),
            )
            controller.attach(repository)
            repository.signIn(SignInRequest("filter@example.com", "pw", server)).getOrThrow()
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != spotifyTrack) delay(10)
            }

            // Excluding Spotify while YT Music is playing immediately switches to YT Music (faster than debounceMillis).
            controller.updateSourceSelection(
                NowPlayingSourceMode.SelectedAppsOnly,
                setOf("com.google.android.apps.youtube.music"),
            )
            withTimeout(250) {
                while (client.mediaPublications.lastOrNull() != ytTrack) delay(10)
            }
            assertEquals(ytTrack, controller.uiState.value.detectedMedia)

            // Clearing filter to empty set immediately clears owned status while preserving enabled state.
            controller.updateSourceSelection(NowPlayingSourceMode.SelectedAppsOnly, emptySet())
            withTimeout(250) {
                while (client.mediaPublications.last() != null) delay(10)
            }
            assertTrue(controller.uiState.value.enabled)
            assertNull(controller.uiState.value.detectedMedia)

            // When another client owns status, filter change updates local preview immediately without displacing Desktop.
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, desktopTrack))
            withTimeout(2_000) {
                controller.uiState.first { it.isAccountMediaFromOtherClient && it.accountMedia == desktopTrack }
            }
            val publicationsBeforeFilter = client.mediaPublications.size
            controller.updateSourceSelection(NowPlayingSourceMode.SelectedAppsOnly, setOf("com.spotify.music"))
            withTimeout(2_000) {
                controller.uiState.first { it.detectedMedia == spotifyTrack }
            }
            delay(80)
            assertEquals(publicationsBeforeFilter, client.mediaPublications.size)
            assertEquals(desktopTrack, controller.uiState.value.accountMedia)
        } finally {
            controller.close()
            repository.logout()
            executor.shutdownNow()
        }
    }

    @Test
    fun controllerIgnoresBufferingMetadataAndRecreatedTokensAndKeepsPendingSendOnDuplicates(): Unit = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val client = RecordingMediaClient()
        val repository = MessengerRepository(client)
        val source = FakeNowPlayingSessionSource()
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val account = AccountIdentity.forServer("trackers@example.com", server, false)
        val settingsByAccount = mutableMapOf(
            account to NowPlayingSettings(
                enabled = true,
                sourceMode = NowPlayingSourceMode.SelectedAppsOnly,
                selectedPackages = setOf("com.spotify.music"),
            ),
        )
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { acc, settings -> settingsByAccount[acc] = settings },
            checkNotificationAccess = { true },
            sessionSource = source,
            expectsLocalMediaEcho = true,
            debounceMillis = 60L,
            dispatcher = dispatcher,
        )
        val desktopB = MsnCurrentMedia.music("Desktop B", "Artist B")!!
        val bufferingC = MsnCurrentMedia.music("Next Track C", "Artist C")!!
        val freshD = MsnCurrentMedia.music("Fresh D", "Artist D")!!
        try {
            controller.attach(repository)
            repository.signIn(SignInRequest("trackers@example.com", "pw", server)).getOrThrow()

            // Desktop shares B.
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, desktopB))
            withTimeout(2_000) {
                controller.uiState.first { it.isAccountMediaFromOtherClient && it.accountMedia == desktopB }
            }

            // Buffering metadata for C shows in local preview but does NOT displace Desktop B.
            source.emitSessions(listOf(snapshot("com.spotify.music", bufferingC, MediaPlaybackCategory.Transitioning, "spotify#1")))
            withTimeout(2_000) {
                controller.uiState.first { it.detectedMedia == bufferingC }
            }
            delay(100)
            assertTrue(client.mediaPublications.isEmpty())

            // When C actually enters Playing, it replaces Desktop B.
            source.emitSessions(listOf(snapshot("com.spotify.music", bufferingC, MediaPlaybackCategory.Playing, "spotify#1")))
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != bufferingC) delay(10)
            }
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, bufferingC))
            delay(20)

            // Desktop takes over with B again; recreated session token for already-playing C does NOT displace B.
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, desktopB))
            withTimeout(2_000) {
                controller.uiState.first { it.isAccountMediaFromOtherClient && it.accountMedia == desktopB }
            }
            val publicationsAtB = client.mediaPublications.size
            source.emitSessions(listOf(snapshot("com.spotify.music", bufferingC, MediaPlaybackCategory.Playing, "spotify#2")))
            delay(100)
            assertEquals(publicationsAtB, client.mediaPublications.size)

            // Buffering with an untitled snapshot keeps playing history so resuming the same track does not displace B.
            source.emitSessions(
                listOf(
                    MediaSessionSnapshot(
                        packageName = "com.spotify.music",
                        playbackCategory = MediaPlaybackCategory.Transitioning,
                        title = null,
                        artist = null,
                        album = null,
                        sessionKey = "spotify#2",
                    ),
                ),
            )
            delay(40)
            source.emitSessions(listOf(snapshot("com.spotify.music", bufferingC, MediaPlaybackCategory.Playing, "spotify#2")))
            delay(100)
            assertEquals(publicationsAtB, client.mediaPublications.size)

            // Fresh track D schedules debounced send; duplicate snapshot before debounce completes does not cancel it.
            source.emitSessions(listOf(snapshot("com.spotify.music", freshD, MediaPlaybackCategory.Playing, "spotify#2")))
            delay(20)
            source.emitSessions(listOf(snapshot("com.spotify.music", freshD, MediaPlaybackCategory.Playing, "spotify#2")))
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != freshD) delay(10)
            }
            withTimeout(2_000) {
                controller.uiState.first { it.accountMedia == freshD && !it.isAccountMediaFromOtherClient }
            }
        } finally {
            controller.close()
            repository.logout()
            executor.shutdownNow()
        }
    }

    @Test
    fun controllerInvalidatesSupersededEchoCandidateAndPublishesNewlySelectedPlayingAppWhenUnowned() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val client = RecordingMediaClient()
        val repository = MessengerRepository(client)
        val source = FakeNowPlayingSessionSource()
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val account = AccountIdentity.forServer("echo@example.com", server, false)
        val settingsByAccount = mutableMapOf(
            account to NowPlayingSettings(
                enabled = true,
                sourceMode = NowPlayingSourceMode.SelectedAppsOnly,
                selectedPackages = emptySet(),
            ),
        )
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { acc, settings -> settingsByAccount[acc] = settings },
            checkNotificationAccess = { true },
            sessionSource = source,
            expectsLocalMediaEcho = true,
            debounceMillis = 30L,
            dispatcher = dispatcher,
        )
        val trackA = MsnCurrentMedia.music("Song A", "Artist A")!!
        val trackB = MsnCurrentMedia.music("Song B", "Artist B")!!
        try {
            source.initialSessions = listOf(snapshot("com.spotify.music", trackA))
            controller.attach(repository)
            repository.signIn(SignInRequest("echo@example.com", "pw", server)).getOrThrow()
            delay(60)
            assertTrue(client.mediaPublications.isEmpty())

            // Selecting an already-playing app when unowned publishes immediately.
            controller.updateSourceSelection(NowPlayingSourceMode.SelectedAppsOnly, setOf("com.spotify.music"))
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != trackA) delay(10)
            }

            // Before Phone's echo for A is handled, Desktop sends B (invalidating A's echo candidate)
            // and then Desktop starts A. Pausing Phone must NOT clear Desktop's A.
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackB))
            withTimeout(2_000) {
                controller.uiState.first { it.isAccountMediaFromOtherClient && it.accountMedia == trackB }
            }
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackA))
            withTimeout(2_000) {
                controller.uiState.first { it.isAccountMediaFromOtherClient && it.accountMedia == trackA }
            }
            val publicationsBeforePause = client.mediaPublications.size
            source.emitSessions(emptyList())
            delay(80)
            assertEquals(publicationsBeforePause, client.mediaPublications.size)
        } finally {
            controller.close()
            repository.logout()
            executor.shutdownNow()
        }
    }

    @Test
    fun repositoryPreservesLiveClearDuringReconnectAndRejectsStaleSequenceOnClear() = runBlocking {
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val account = AccountIdentity.forServer("reconn@example.com", server, false)
        val trackA = MsnCurrentMedia.music("Song A", "Artist A")!!
        val trackB = MsnCurrentMedia.music("Song B", "Artist B")!!

        // Simulate a reconnect where signIn snapshots stale B, then a live desktop clear arrives before commit.
        val reconnectGate = CompletableDeferred<Unit>()
        val reconnectEntered = CompletableDeferred<Unit>()
        val reconnectingClient = object : RecordingMediaClient() {
            var first = true
            override suspend fun signIn(request: SignInRequest): Result<UserProfileSnapshot> {
                if (first) {
                    first = false
                    return Result.success(
                        UserProfileSnapshot("reconn", request.email, request.initialPresence, currentMedia = trackB),
                    )
                }
                reconnectEntered.complete(Unit)
                reconnectGate.await()
                return Result.success(
                    UserProfileSnapshot("reconn", request.email, request.initialPresence, currentMedia = trackB),
                )
            }
        }
        val reconnectRepo = MessengerRepository(reconnectingClient)
        try {
            reconnectRepo.signIn(SignInRequest("reconn@example.com", "pw", server)).getOrThrow()
            reconnectingClient.events.emit(MessengerEvent.ConnectionLost("Drop"))
            withTimeout(2_000) { reconnectRepo.connectionIssue.first { it != null } }

            var reconnectResult: Result<UserProfileSnapshot>? = null
            val job = launch(Dispatchers.Default) {
                reconnectResult = reconnectRepo.reconnect()
            }
            withTimeout(2_000) { reconnectEntered.await() }
            reconnectingClient.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, null))
            withTimeout(2_000) {
                reconnectRepo.observedAccountMedia.first { it != null && it.media == null }
            }
            reconnectGate.complete(Unit)
            job.join()
            assertTrue(reconnectResult?.isSuccess == true)
            assertNull(reconnectResult?.getOrNull()?.currentMedia)
            assertNull(reconnectRepo.profile.value.currentMedia)
            assertNull(reconnectRepo.observedAccountMedia.value?.media)

            // setLocalProfile with currentMedia = null (as profile restoration passes) preserves a live clear.
            reconnectRepo.setLocalProfile(
                UserProfileSnapshot("reconn", "reconn@example.com", Presence.Online, currentMedia = null),
                account = account,
            )
            assertNull(reconnectRepo.profile.value.currentMedia)

            // Guarded clear is rejected if observation sequence changed before updateCurrentMedia runs,
            // even when the client's currentServerMedia matches expectedPreviousMedia.
            reconnectingClient.currentServerMedia = trackB
            val seqBefore = reconnectRepo.currentObservedMediaSequence
            reconnectingClient.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackA))
            withTimeout(2_000) {
                reconnectRepo.observedAccountMedia.first { it != null && it.sequence > seqBefore }
            }
            val countBefore = reconnectingClient.mediaPublications.size
            val rejected = reconnectRepo.updateCurrentMedia(
                media = null,
                account = account,
                expectedObservedSequence = seqBefore,
                expectedPreviousMedia = trackB,
                requireExpectedPrevious = true,
            )
            assertTrue(rejected.isFailure)
            assertEquals(countBefore, reconnectingClient.mediaPublications.size)

            // setLocalProfile with currentMedia = null also preserves a live active track (trackA).
            reconnectRepo.setLocalProfile(
                UserProfileSnapshot("reconn", "reconn@example.com", Presence.Online, currentMedia = null),
                account = account,
            )
            assertEquals(trackA, reconnectRepo.profile.value.currentMedia)

            // Reconnect returning empty currentMedia without a live observation clears stale non-null observation.
            val emptyReconnectGate = CompletableDeferred<Unit>()
            val emptyReconnectClient = object : RecordingMediaClient() {
                override suspend fun signIn(request: SignInRequest): Result<UserProfileSnapshot> {
                    emptyReconnectGate.await()
                    return Result.success(
                        UserProfileSnapshot("reconn", request.email, request.initialPresence, currentMedia = null),
                    )
                }
            }
            val emptyReconnectRepo = MessengerRepository(emptyReconnectClient)
            try {
                emptyReconnectGate.complete(Unit)
                emptyReconnectRepo.signIn(SignInRequest("reconn@example.com", "pw", server)).getOrThrow()
                emptyReconnectClient.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackB))
                withTimeout(2_000) {
                    emptyReconnectRepo.observedAccountMedia.first { it?.media == trackB }
                }
                emptyReconnectClient.events.emit(MessengerEvent.ConnectionLost("Drop"))
                withTimeout(2_000) { emptyReconnectRepo.connectionIssue.first { it != null } }
                emptyReconnectRepo.reconnect().getOrThrow()
                assertNull(emptyReconnectRepo.profile.value.currentMedia)
                assertNull(emptyReconnectRepo.observedAccountMedia.value?.media)

                // A gated repository write that completes normally after a newer observation does not overwrite profile.
                val sendGate = CompletableDeferred<Unit>()
                val gateEntered = CompletableDeferred<Unit>()
                emptyReconnectClient.gateEntered = gateEntered
                emptyReconnectClient.nextMediaGate = sendGate
                val seqBeforeSend = emptyReconnectRepo.currentObservedMediaSequence
                var sendResult: Result<Unit>? = null
                val sendJob = launch(Dispatchers.Default) {
                    sendResult = emptyReconnectRepo.updateCurrentMedia(
                        media = trackA,
                        account = account,
                        expectedObservedSequence = seqBeforeSend,
                    )
                }
                withTimeout(2_000) { gateEntered.await() }
                emptyReconnectClient.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, trackB))
                withTimeout(2_000) {
                    emptyReconnectRepo.observedAccountMedia.first { it != null && it.sequence > seqBeforeSend && it.media == trackB }
                }
                sendGate.complete(Unit)
                sendJob.join()
                assertTrue(sendResult?.isSuccess == true)
                assertEquals(trackB, emptyReconnectRepo.profile.value.currentMedia)
            } finally {
                emptyReconnectRepo.logout()
            }

            // MockMsnp18Client rejects guarded media writes when expectedCurrent does not match.
            val mockClient = org.aralozkaya.msngr.data.MockMsnp18Client()
            mockClient.changeCurrentMedia(trackA)
            assertFalse(mockClient.changeCurrentMediaIfMatches(null, trackB))
            assertTrue(mockClient.changeCurrentMediaIfMatches(null, trackA))
        } finally {
            reconnectRepo.logout()
        }
    }

    @Test
    fun controllerPublishesTrackStartedOfflineOnReconnectOnlyWhenUnowned() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val account = AccountIdentity.forServer("offline@example.com", server, false)
        val trackA = MsnCurrentMedia.music("Offline Start A", "Artist A")!!
        val trackB = MsnCurrentMedia.music("Remote B", "Artist B")!!
        var reconnectProfileMedia: CurrentMedia? = null
        val client = object : RecordingMediaClient() {
            override suspend fun signIn(request: SignInRequest): Result<UserProfileSnapshot> =
                Result.success(
                    UserProfileSnapshot("offline", request.email, request.initialPresence, currentMedia = reconnectProfileMedia),
                )
        }
        val repository = MessengerRepository(client)
        val source = FakeNowPlayingSessionSource()
        val settingsByAccount = mutableMapOf(
            account to NowPlayingSettings(enabled = true, sourceMode = NowPlayingSourceMode.AllApps),
        )
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { acc, settings -> settingsByAccount[acc] = settings },
            checkNotificationAccess = { true },
            sessionSource = source,
            debounceMillis = 30L,
            dispatcher = dispatcher,
        )
        try {
            controller.attach(repository)
            repository.signIn(SignInRequest("offline@example.com", "pw", server)).getOrThrow()
            delay(40)

            // Disconnect while idle, then start A offline -> reconnect publishes A.
            client.events.emit(MessengerEvent.ConnectionLost("Dropped"))
            withTimeout(2_000) { repository.connectionIssue.first { it != null } }
            repeat(3) { withContext(dispatcher) {} }

            source.emitSessions(listOf(snapshot("com.spotify.music", trackA)))
            delay(60)
            assertTrue(client.mediaPublications.isEmpty())

            repository.reconnect().getOrThrow()
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != trackA) delay(10)
            }

            // Clear, disconnect, start A offline while Desktop publishes B -> reconnect preserves B.
            source.emitSessions(emptyList())
            withTimeout(2_000) {
                while (client.mediaPublications.last() != null) delay(10)
            }
            val publicationsBeforeSecondDisconnect = client.mediaPublications.size
            client.events.emit(MessengerEvent.ConnectionLost("Dropped again"))
            withTimeout(2_000) { repository.connectionIssue.first { it != null } }
            repeat(3) { withContext(dispatcher) {} }

            source.emitSessions(listOf(snapshot("com.spotify.music", trackA)))
            delay(60)
            reconnectProfileMedia = trackB
            repository.reconnect().getOrThrow()
            delay(80)
            assertEquals(publicationsBeforeSecondDisconnect, client.mediaPublications.size)
            assertEquals(trackB, controller.uiState.value.accountMedia)
            assertTrue(controller.uiState.value.isAccountMediaFromOtherClient)

            // Disconnect while RemoteOwned(B), start A offline, pass through untitled buffering,
            // then empty reconnect snapshot -> A publishes on reconnect.
            client.events.emit(MessengerEvent.ConnectionLost("Dropped third"))
            withTimeout(2_000) { repository.connectionIssue.first { it != null } }
            repeat(3) { withContext(dispatcher) {} }

            val trackC = MsnCurrentMedia.music("Offline Start C", "Artist C")!!
            source.emitSessions(listOf(snapshot("com.spotify.music", trackC)))
            delay(30)
            source.emitSessions(
                listOf(
                    MediaSessionSnapshot(
                        packageName = "com.spotify.music",
                        playbackCategory = MediaPlaybackCategory.Transitioning,
                        title = null,
                        artist = null,
                        album = null,
                        sessionKey = "com.spotify.music#1",
                    ),
                ),
            )
            delay(30)
            source.emitSessions(listOf(snapshot("com.spotify.music", trackC)))
            delay(30)
            reconnectProfileMedia = null
            repository.reconnect().getOrThrow()
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != trackC) delay(10)
            }

            // Phone owns C without echo, disconnects, pauses offline, and reconnects empty ->
            // ownership invalidates to None without sending a rejected clear.
            client.events.emit(MessengerEvent.ConnectionLost("Dropped fourth"))
            withTimeout(2_000) { repository.connectionIssue.first { it != null } }
            repeat(3) { withContext(dispatcher) {} }

            source.emitSessions(emptyList())
            delay(30)
            val publicationsBeforeEmptyReconnect = client.mediaPublications.size
            reconnectProfileMedia = null
            repository.reconnect().getOrThrow()
            withTimeout(2_000) {
                controller.uiState.first { it.accountMedia == null && !it.isAccountMediaFromOtherClient }
            }
            delay(60)
            assertEquals(publicationsBeforeEmptyReconnect, client.mediaPublications.size)
        } finally {
            controller.close()
            repository.logout()
            executor.shutdownNow()
        }
    }

    @Test
    fun controllerRetainsUntitledTransitionAcrossReconnectAndRejectsBufferingReplacement() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val account = AccountIdentity.forServer("offline-edge@example.com", server, false)
        val trackA = MsnCurrentMedia.music("Offline Edge A", "Artist A")!!
        val trackB = MsnCurrentMedia.music("Offline Edge B", "Artist B")!!
        val desktopB = MsnCurrentMedia.music("Desktop Old B", "Artist D")!!
        val client = RecordingMediaClient()
        val repository = MessengerRepository(client)
        val source = FakeNowPlayingSessionSource()
        val settingsByAccount = mutableMapOf(
            account to NowPlayingSettings(enabled = true, sourceMode = NowPlayingSourceMode.AllApps),
        )
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { acc, settings -> settingsByAccount[acc] = settings },
            checkNotificationAccess = { true },
            sessionSource = source,
            debounceMillis = 30L,
            dispatcher = dispatcher,
        )
        try {
            controller.attach(repository)
            repository.signIn(SignInRequest("offline-edge@example.com", "pw", server)).getOrThrow()
            delay(40)

            // 1. Empty reconnect after remote track clears accountMedia in UI without stale profile fallback.
            client.events.emit(MessengerEvent.OwnCurrentMediaChanged(account, desktopB))
            withTimeout(2_000) {
                controller.uiState.first { it.isAccountMediaFromOtherClient && it.accountMedia == desktopB }
            }
            client.events.emit(MessengerEvent.ConnectionLost("Dropped remote"))
            withTimeout(2_000) { repository.connectionIssue.first { it != null } }
            repeat(3) { withContext(dispatcher) {} }
            repository.reconnect().getOrThrow()
            withTimeout(2_000) {
                controller.uiState.first { it.accountMedia == null && !it.isAccountMediaFromOtherClient }
            }

            // 2. Track starts offline, enters untitled Transitioning before reconnect completes ->
            // stays deferred during Transitioning and publishes once Playing resumes.
            client.events.emit(MessengerEvent.ConnectionLost("Dropped"))
            withTimeout(2_000) { repository.connectionIssue.first { it != null } }
            repeat(3) { withContext(dispatcher) {} }

            source.emitSessions(listOf(snapshot("com.spotify.music", trackA, sessionKey = "com.spotify.music#1")))
            delay(30)
            source.emitSessions(
                listOf(
                    MediaSessionSnapshot(
                        packageName = "com.spotify.music",
                        playbackCategory = MediaPlaybackCategory.Transitioning,
                        title = null,
                        artist = null,
                        album = null,
                        sessionKey = "com.spotify.music#1",
                    ),
                ),
            )
            delay(30)
            repository.reconnect().getOrThrow()
            delay(60)
            assertTrue(client.mediaPublications.isEmpty())

            source.emitSessions(listOf(snapshot("com.spotify.music", trackA, sessionKey = "com.spotify.music#1")))
            withTimeout(2_000) {
                while (client.mediaPublications.lastOrNull() != trackA) delay(10)
            }

            // 3. Stopping originating session #1 and introducing buffering session #2 with B's metadata
            // does NOT transfer B's offline intent to #2.
            source.emitSessions(emptyList())
            withTimeout(2_000) {
                while (client.mediaPublications.last() != null) delay(10)
            }
            val publicationsBeforeReplacement = client.mediaPublications.size
            client.events.emit(MessengerEvent.ConnectionLost("Dropped again"))
            withTimeout(2_000) { repository.connectionIssue.first { it != null } }
            repeat(3) { withContext(dispatcher) {} }

            source.emitSessions(listOf(snapshot("com.spotify.music", trackB, sessionKey = "com.spotify.music#1")))
            delay(30)
            source.emitSessions(
                listOf(
                    snapshot(
                        packageName = "com.spotify.music",
                        media = trackB,
                        category = MediaPlaybackCategory.Transitioning,
                        sessionKey = "com.spotify.music#2",
                    ),
                ),
            )
            delay(30)
            repository.reconnect().getOrThrow()
            delay(80)
            assertEquals(publicationsBeforeReplacement, client.mediaPublications.size)
        } finally {
            controller.close()
            repository.logout()
            executor.shutdownNow()
        }
    }

    private fun snapshot(
        packageName: String,
        media: CurrentMedia,
        category: MediaPlaybackCategory = MediaPlaybackCategory.Playing,
        sessionKey: String = "$packageName#1",
    ): MediaSessionSnapshot = MediaSessionSnapshot(
        packageName = packageName,
        playbackCategory = category,
        title = media.title,
        artist = media.artist,
        album = media.album,
        sessionKey = sessionKey,
    )

    private class FakeNowPlayingSessionSource : NowPlayingSessionSource {
        var initialSessions: List<MediaSessionSnapshot> = emptyList()
        var isStarted = false
            private set
        private var onSessionsChanged: ((List<MediaSessionSnapshot>) -> Unit)? = null
        private var onAccessLost: (() -> Unit)? = null

        override fun start(
            onSessionsChanged: (List<MediaSessionSnapshot>) -> Unit,
            onAccessLost: () -> Unit,
        ): Boolean {
            isStarted = true
            this.onSessionsChanged = onSessionsChanged
            this.onAccessLost = onAccessLost
            onSessionsChanged(initialSessions)
            return true
        }

        override fun stop() {
            isStarted = false
            onSessionsChanged = null
            onAccessLost = null
        }

        override fun activeSessionPackages(): Set<String> =
            initialSessions.map { it.packageName }.toSet()

        fun emitSessions(sessions: List<MediaSessionSnapshot>) {
            onSessionsChanged?.invoke(sessions)
        }

        fun emitAccessLost() {
            onAccessLost?.invoke()
        }
    }

    private open class RecordingMediaClient : MsnpClient {
        override val contacts = MutableStateFlow<List<Contact>>(emptyList())
        override val messages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
        override val typing = MutableStateFlow<Map<String, Boolean>>(emptyMap())
        override val events = MutableSharedFlow<MessengerEvent>(extraBufferCapacity = 32)
        val mediaPublications = CopyOnWriteArrayList<CurrentMedia?>()
        var currentServerMedia: CurrentMedia? = null
        var nextSignInMedia: CurrentMedia? = null
        var failNextReconnect = false
        var gateEntered: CompletableDeferred<Unit>? = null
        var nextMediaGate: CompletableDeferred<Unit>? = null

        override suspend fun signIn(request: SignInRequest): Result<UserProfileSnapshot> {
            if (failNextReconnect) return Result.failure(IOException("offline"))
            return Result.success(
                UserProfileSnapshot(
                    username = request.email.substringBefore('@'),
                    email = request.email,
                    presence = request.initialPresence,
                    currentMedia = nextSignInMedia,
                ),
            )
        }

        override suspend fun changePresence(presence: Presence) = Unit
        override suspend fun changeNickname(nickname: String) = Unit
        override suspend fun changePersonalMessage(statusMessage: String) = Unit
        override suspend fun changeCurrentMedia(media: CurrentMedia?) {
            val gate = nextMediaGate
            if (gate != null) {
                nextMediaGate = null
                gateEntered?.complete(Unit)
                gateEntered = null
                gate.await()
            }
            currentServerMedia = media
            mediaPublications += media
        }
        override suspend fun changeCurrentMediaIfMatches(
            media: CurrentMedia?,
            expectedCurrent: CurrentMedia?,
        ): Boolean {
            if (currentServerMedia != expectedCurrent) return false
            changeCurrentMedia(media)
            return true
        }
        override suspend fun changeDisplayPicture(image: ByteArray?) = Unit
        override suspend fun sendMessage(
            contactId: String,
            text: String,
            renderedEmoticonRanges: List<MsnEmoticonRange>?,
        ) = Unit
        override suspend fun sendTyping(contactId: String) = Unit
        override suspend fun sendNudge(contactId: String) = Unit
        override suspend fun blockContact(contactId: String) = Unit
        override suspend fun unblockContact(contactId: String) = Unit
        override fun markRead(contactId: String) = Unit
        override fun markUnread(contactId: String) = Unit
        override fun clearMessages() = Unit
        override fun clearMessages(contactId: String) = Unit
        override fun close() = Unit
    }
}
