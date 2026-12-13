package org.aralozkaya.msngr

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.aralozkaya.msngr.data.ChatMessage
import org.aralozkaya.msngr.data.Contact
import org.aralozkaya.msngr.data.MessengerEvent
import org.aralozkaya.msngr.data.MessengerRepository
import org.aralozkaya.msngr.data.MockServerData
import org.aralozkaya.msngr.data.MsnpClient
import org.aralozkaya.msngr.data.SignInRequest
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.notifications.BackgroundConnectionController
import org.aralozkaya.msngr.notifications.BackgroundDeliveryPrefs
import org.aralozkaya.msngr.pages.ContactProfilePage
import org.aralozkaya.msngr.pages.ProfilePage
import org.aralozkaya.msngr.pages.components.ContactRow
import org.aralozkaya.msngr.pages.components.LoggedInUserProfileCard
import org.aralozkaya.msngr.pages.components.NowPlayingUpgradePromptHost
import org.aralozkaya.msngr.protocol.CurrentMedia
import org.aralozkaya.msngr.protocol.MsnCurrentMedia
import org.aralozkaya.msngr.ui.theme.MsngrTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NowPlayingUiInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun profilePageFirstUseRequiresSourcePickerSupportsEmptySelectionAndShowsRemoteStatusSeparately() {
        val repository = compose.activity.appContainer.repositoryFor(useMockServer = true)
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val account = AccountIdentity.forServer(MockServerData.ACCOUNT_EMAIL, server, true)
        runBlocking {
            repository.signIn(
                SignInRequest(
                    MockServerData.ACCOUNT_EMAIL,
                    MockServerData.ACCOUNT_PASSWORD,
                    server,
                ),
            ).getOrThrow()
        }
        val fakeSource = FakeInstrumentedSessionSource()
        val settingsByAccount = mutableMapOf<AccountIdentity, NowPlayingSettings>()
        var accessGranted = false
        var openedNotificationSettings = 0
        var openedAppInfo = 0
        val sampleApps = listOf(
            DiscoverableMediaApp("com.spotify.music", "Spotify", isActiveSession = true, hasResolvedLabel = true),
            DiscoverableMediaApp("com.android.chrome", "Chrome", isActiveSession = false, hasResolvedLabel = true),
        )
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { acc, settings -> settingsByAccount[acc] = settings },
            checkNotificationAccess = { accessGranted },
            sessionSource = fakeSource,
            discoverApps = { _, _ -> sampleApps },
            debounceMillis = 20L,
        )
        controller.attach(repository)
        try {
            compose.setContent {
                MsngrTheme {
                    ProfilePage(
                        innerPadding = PaddingValues(),
                        scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(),
                        onProfileSaved = {},
                        nowPlayingController = controller,
                        onOpenNotificationAccessSettings = { openedNotificationSettings++ },
                        onOpenAppInfoSettings = { openedAppInfo++ },
                    )
                }
            }

            compose.onNode(hasScrollAction())
                .performScrollToNode(hasTestTag("profile-now-playing-toggle"))
            compose.onNodeWithTag("profile-now-playing-toggle").assertIsOff()

            // Without notification access, toggling prompts for permission instead of enabling.
            compose.onNodeWithTag("profile-now-playing-toggle").performClick()
            compose.onNodeWithText(
                compose.activity.getString(R.string.profile_now_playing_permission_title),
            ).assertIsDisplayed()
            compose.onNodeWithTag("profile-now-playing-open-settings").assertIsDisplayed()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                compose.onNodeWithTag("profile-now-playing-open-app-info")
                    .assertIsDisplayed()
                    .performClick()
                compose.runOnIdle { assertEquals(1, openedAppInfo) }
            }
            compose.onNodeWithTag("profile-now-playing-open-settings").performClick()
            compose.runOnIdle { assertEquals(1, openedNotificationSettings) }
            compose.onNodeWithTag("profile-now-playing-toggle").assertIsOff()

            // Grant permission on first use: toggling ON opens source picker instead of auto-enabling.
            accessGranted = true
            compose.onNodeWithTag("profile-now-playing-toggle").performClick()
            compose.onNodeWithTag("now-playing-picker-dialog").assertIsDisplayed()
            // Canceling the picker leaves sharing OFF.
            compose.onNodeWithTag("now-playing-picker-cancel").performClick()
            compose.onNodeWithTag("now-playing-picker-dialog").assertDoesNotExist()
            compose.onNodeWithTag("profile-now-playing-toggle").assertIsOff()

            // Confirming All apps enables sharing and shows source row + empty state.
            compose.onNodeWithTag("profile-now-playing-toggle").performClick()
            compose.onNodeWithTag("now-playing-picker-dialog").assertIsDisplayed()
            compose.onNodeWithTag("now-playing-mode-all").performClick()
            compose.onNodeWithTag("now-playing-picker-confirm").performClick()
            compose.onNodeWithTag("profile-now-playing-toggle").assertIsOn()
            compose.onNode(hasScrollAction())
                .performScrollToNode(hasTestTag("profile-now-playing-empty"))
            compose.onNodeWithTag("profile-now-playing-sources").assertIsDisplayed()
            compose.onNodeWithTag("profile-now-playing-empty").assertIsDisplayed()

            val track = MsnCurrentMedia.music("Bohemian Rhapsody", "Queen", "A Night at the Opera")!!
            compose.runOnIdle {
                fakeSource.emit(
                    listOf(
                        MediaSessionSnapshot(
                            packageName = "com.spotify.music",
                            playbackCategory = MediaPlaybackCategory.Playing,
                            title = track.title,
                            artist = track.artist,
                            album = track.album,
                            sessionKey = "spotify#1",
                        ),
                    ),
                )
            }
            compose.onNode(hasScrollAction())
                .performScrollToNode(hasTestTag("profile-now-playing-preview"))
            compose.onNodeWithText("Bohemian Rhapsody - Queen").assertIsDisplayed()

            // Switch to Selected apps only with empty selection -> shows "No apps selected" and stops sharing.
            compose.onNodeWithTag("profile-now-playing-sources").performClick()
            compose.onNodeWithTag("now-playing-mode-selected").performClick()
            compose.onNodeWithTag("now-playing-picker-missing-hint").assertIsDisplayed()
            compose.onNodeWithTag("now-playing-picker-confirm").performClick()
            compose.onNode(hasScrollAction())
                .performScrollToNode(hasTestTag("profile-now-playing-empty-selection"))
            compose.onNodeWithText(
                compose.activity.getString(R.string.profile_now_playing_no_apps_selected),
            ).assertIsDisplayed()

            // Select Spotify and verify local preview is shown.
            compose.onNodeWithTag("profile-now-playing-sources").performClick()
            compose.onNodeWithTag("now-playing-app-com.spotify.music").performClick()
            compose.onNodeWithTag("now-playing-picker-confirm").performClick()
            compose.runOnIdle {
                assertEquals(NowPlayingSourceMode.SelectedAppsOnly, settingsByAccount[account]?.sourceMode)
                assertEquals(setOf("com.spotify.music"), settingsByAccount[account]?.selectedPackages)
            }
            compose.onNode(hasScrollAction())
                .performScrollToNode(hasTestTag("profile-now-playing-preview"))
            compose.onNodeWithText("Bohemian Rhapsody - Queen").assertIsDisplayed()

            // Revoked permission while enabled shows warning + grant button.
            accessGranted = false
            compose.runOnIdle { controller.refreshState() }
            compose.onNode(hasScrollAction())
                .performScrollToNode(hasTestTag("profile-now-playing-grant-access"))
            compose.onNodeWithTag("profile-now-playing-grant-access").assertIsDisplayed()

            compose.onNodeWithText(MockServerData.ACCOUNT_EMAIL)
                .performScrollTo()
                .assertIsDisplayed()
            compose.onNodeWithText("Share the song playing on your device with Messenger contacts")
                .assertDoesNotExist()
            compose.onNodeWithText("Managed by your selected community service")
                .assertDoesNotExist()

            // Toggling OFF turns the feature back off cleanly, and toggling ON again reuses saved choice without picker.
            compose.onNodeWithTag("profile-now-playing-toggle").performClick()
            compose.onNodeWithTag("profile-now-playing-toggle").assertIsOff()
            accessGranted = true
            compose.onNodeWithTag("profile-now-playing-toggle").performClick()
            compose.onNodeWithTag("now-playing-picker-dialog").assertDoesNotExist()
            compose.onNodeWithTag("profile-now-playing-toggle").assertIsOn()
            compose.onNodeWithTag("profile-now-playing-toggle").performClick()
            compose.runOnIdle {
                assertFalse(controller.uiState.value.enabled)
                assertTrue(fakeSource.stopped)
            }
        } finally {
            controller.close()
            repository.logout()
        }
    }

    @Test
    fun profilePageShowsRemoteAccountStatusSeparatelyFromLocalPreviewAndLocalEmptyState() {
        val hostRepo = compose.activity.appContainer.repositoryFor(useMockServer = true)
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val account = AccountIdentity.forServer(MockServerData.ACCOUNT_EMAIL, server, false)
        val controllableClient = object : MsnpClient {
            override val contacts = MutableStateFlow<List<Contact>>(emptyList())
            override val messages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
            override val typing = MutableStateFlow<Map<String, Boolean>>(emptyMap())
            override val events = MutableSharedFlow<MessengerEvent>(extraBufferCapacity = 16)
            override suspend fun signIn(request: SignInRequest): Result<UserProfileSnapshot> =
                Result.success(UserProfileSnapshot("User", request.email, request.initialPresence))
            override suspend fun changePresence(presence: Presence) = Unit
            override suspend fun changeNickname(nickname: String) = Unit
            override suspend fun changePersonalMessage(statusMessage: String) = Unit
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
        val mediaRepo = MessengerRepository(controllableClient, useMockServer = false)
        runBlocking {
            hostRepo.signIn(SignInRequest(MockServerData.ACCOUNT_EMAIL, MockServerData.ACCOUNT_PASSWORD, server)).getOrThrow()
            mediaRepo.signIn(SignInRequest(MockServerData.ACCOUNT_EMAIL, MockServerData.ACCOUNT_PASSWORD, server)).getOrThrow()
        }
        val fakeSource = FakeInstrumentedSessionSource()
        val settingsByAccount = mutableMapOf(
            account to NowPlayingSettings(enabled = true, sourceMode = NowPlayingSourceMode.AllApps),
        )
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { acc, settings -> settingsByAccount[acc] = settings },
            checkNotificationAccess = { true },
            sessionSource = fakeSource,
            debounceMillis = 20L,
        )
        controller.attach(mediaRepo)
        val localTrack = MsnCurrentMedia.music("Bohemian Rhapsody", "Queen")!!
        val remoteTrack = MsnCurrentMedia.music("Desktop Anthem", "Other Artist")!!
        try {
            compose.setContent {
                MsngrTheme {
                    ProfilePage(
                        innerPadding = PaddingValues(),
                        scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(),
                        onProfileSaved = {},
                        nowPlayingController = controller,
                    )
                }
            }

            compose.runOnIdle {
                fakeSource.emit(
                    listOf(
                        MediaSessionSnapshot("com.spotify.music", MediaPlaybackCategory.Playing, localTrack.title, localTrack.artist, null, "spotify#1"),
                    ),
                )
                controllableClient.events.tryEmit(MessengerEvent.OwnCurrentMediaChanged(account, remoteTrack))
            }
            compose.onNode(hasScrollAction())
                .performScrollToNode(hasTestTag("profile-now-playing-remote-status"))
            compose.onNodeWithTag("profile-now-playing-preview").assertIsDisplayed()
            compose.onNodeWithTag("profile-now-playing-preview")
                .assertTextContains(compose.activity.getString(R.string.profile_now_playing_local_preview))
            compose.onNodeWithText("Bohemian Rhapsody - Queen").assertIsDisplayed()
            compose.onNodeWithTag("profile-now-playing-remote-status").assertIsDisplayed()
            compose.onNodeWithTag("profile-now-playing-remote-status")
                .assertTextContains(compose.activity.getString(R.string.profile_now_playing_remote_sharing))
            compose.onNodeWithText("Desktop Anthem - Other Artist").assertIsDisplayed()

            // Pausing local playback shows local-only empty text while remote track stays visible.
            compose.runOnIdle { fakeSource.emit(emptyList()) }
            compose.onNode(hasScrollAction())
                .performScrollToNode(hasTestTag("profile-now-playing-empty"))
            compose.onNodeWithText(
                compose.activity.getString(R.string.profile_now_playing_nothing_playing_local),
            ).assertIsDisplayed()
            compose.onNodeWithTag("profile-now-playing-remote-status").assertIsDisplayed()
        } finally {
            controller.close()
            mediaRepo.logout()
            hostRepo.logout()
        }
    }

    @Test
    fun upgradePromptHostRequiresChoiceSupportsCancelBackToPromptAndTurnOffWithoutAccess() {
        val repository = compose.activity.appContainer.repositoryFor(useMockServer = true)
        val server = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
        val account = AccountIdentity.forServer(MockServerData.ACCOUNT_EMAIL, server, true)
        runBlocking {
            repository.signIn(
                SignInRequest(
                    MockServerData.ACCOUNT_EMAIL,
                    MockServerData.ACCOUNT_PASSWORD,
                    server,
                ),
            ).getOrThrow()
        }
        val fakeSource = FakeInstrumentedSessionSource()
        val settingsByAccount = mutableMapOf(
            account to NowPlayingSettings(enabled = true, sourceMode = null),
        )
        val controller = NowPlayingController(
            readSettings = { settingsByAccount[it] ?: NowPlayingSettings() },
            writeSettings = { acc, settings -> settingsByAccount[acc] = settings },
            checkNotificationAccess = { false },
            sessionSource = fakeSource,
            discoverApps = { _, _ ->
                listOf(DiscoverableMediaApp("com.spotify.music", "Spotify", hasResolvedLabel = true))
            },
            debounceMillis = 20L,
        )
        controller.attach(repository)
        try {
            compose.setContent {
                MsngrTheme {
                    NowPlayingUpgradePromptHost(
                        nowPlayingController = controller,
                        isAuthenticatedScreen = { true },
                    )
                }
            }

            compose.onNodeWithTag("now-playing-upgrade-dialog").assertIsDisplayed()

            // Back must not dismiss the mandatory prompt.
            Espresso.pressBack()
            compose.onNodeWithTag("now-playing-upgrade-dialog").assertIsDisplayed()

            // Opening Selected apps picker and canceling returns to the upgrade prompt.
            compose.onNodeWithTag("now-playing-upgrade-selected-apps").performClick()
            compose.onNodeWithTag("now-playing-picker-dialog").assertIsDisplayed()
            compose.onNodeWithTag("now-playing-picker-cancel").performClick()
            compose.onNodeWithTag("now-playing-upgrade-dialog").assertIsDisplayed()

            // Turn off sharing works even when notification access is missing.
            compose.onNodeWithTag("now-playing-upgrade-turn-off").performClick()
            compose.onNodeWithTag("now-playing-upgrade-dialog").assertDoesNotExist()
            compose.runOnIdle {
                assertFalse(controller.uiState.value.enabled)
                assertFalse(controller.uiState.value.requiresSourceSetup)
            }
        } finally {
            controller.close()
            repository.logout()
        }
    }

    @Test
    fun loggedInUserProfileCardShowsCurrentMediaWhenActiveAndStatusOtherwise() {
        val track = MsnCurrentMedia.music("Starlight", "Muse")!!
        val profileState = mutableStateOf(
            UserProfileSnapshot(
                username = "Aral",
                email = "aral@example.com",
                presence = Presence.Online,
                statusMessage = "At the desk",
                currentMedia = track,
            ),
        )
        compose.setContent {
            MsngrTheme {
                LoggedInUserProfileCard(
                    profile = profileState.value,
                    onPresenceSelected = {},
                    onEditProfile = {},
                )
            }
        }
        compose.onNodeWithTag("own-profile-current-media").assertIsDisplayed()
        compose.onNodeWithText("Starlight - Muse").assertIsDisplayed()
        compose.onNodeWithContentDescription(
            compose.activity.getString(R.string.current_media_listening_description, "Starlight - Muse"),
        ).assertExists()
        compose.onNodeWithText("At the desk").assertDoesNotExist()

        compose.runOnIdle {
            profileState.value = profileState.value.copy(currentMedia = null)
        }
        compose.onNodeWithTag("own-profile-current-media").assertDoesNotExist()
        compose.onNodeWithText("At the desk").assertIsDisplayed()
    }

    @Test
    fun contactRowShowsCurrentMediaOnlyWhenOnlineAndWithoutDraft() {
        val track = MsnCurrentMedia.music("Time", "Pink Floyd")!!
        val baseContact = Contact(
            id = "friend@example.com",
            nickname = "Friend",
            email = "friend@example.com",
            presence = Presence.Online,
            statusMessage = "Busy coding",
            currentMedia = track,
        )
        val contactState = mutableStateOf(baseContact)
        val hasDraftState = mutableStateOf(false)
        compose.setContent {
            MsngrTheme {
                ContactRow(
                    index = 0,
                    count = 1,
                    contact = contactState.value,
                    hasDraft = hasDraftState.value,
                    onClick = {},
                )
            }
        }
        compose.onNodeWithTag("contact-current-media-friend@example.com").assertIsDisplayed()
        compose.onNodeWithText("Time - Pink Floyd").assertIsDisplayed()
        compose.onNodeWithText("Busy coding").assertDoesNotExist()

        // Offline falls back to status message.
        compose.runOnIdle {
            contactState.value = baseContact.copy(presence = Presence.Offline)
        }
        compose.onNodeWithTag("contact-current-media-friend@example.com").assertDoesNotExist()
        compose.onNodeWithText("Busy coding").assertIsDisplayed()

        // Draft indicator keeps priority over current media while online.
        compose.runOnIdle {
            contactState.value = baseContact
            hasDraftState.value = true
        }
        compose.onNodeWithTag("contact-current-media-friend@example.com").assertDoesNotExist()
        compose.onNodeWithText(
            compose.activity.getString(R.string.contact_draft_label),
        ).assertIsDisplayed()
    }

    @Test
    fun contactProfilePageShowsStatusAndListeningToWithAlbumSupportingText() {
        val track = MsnCurrentMedia.music(
            title = "Everything In Its Right Place",
            artist = "Radiohead",
            album = "Kid A",
        )!!
        val contact = Contact(
            id = "friend@example.com",
            nickname = "Friend",
            email = "friend@example.com",
            presence = Presence.Online,
            statusMessage = "Working late",
            currentMedia = track,
        )
        compose.setContent {
            MsngrTheme {
                ContactProfilePage(
                    contact = contact,
                    innerPadding = PaddingValues(),
                    scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(),
                    onBlockContact = {},
                    onEraseHistory = {},
                )
            }
        }
        compose.onNode(hasScrollAction())
            .performScrollToNode(hasTestTag("contact-profile-current-media"))
        compose.onNodeWithText("Working late").assertIsDisplayed()
        compose.onNodeWithText(
            compose.activity.getString(R.string.current_media_listening_label),
        ).assertIsDisplayed()
        compose.onNodeWithText("Everything In Its Right Place - Radiohead").assertIsDisplayed()
        compose.onNodeWithText("Kid A").assertIsDisplayed()
    }

    @Test
    fun listenerFiltersOutAllNotificationTypesWhileMediaSessionAccessStillWorks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val component = NowPlayingAccess.listenerComponent(context)
        val serviceInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getServiceInfo(
                component,
                PackageManager.ComponentInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)
        }
        val metaData = serviceInfo.metaData
        assertNotNull(metaData)
        assertTrue(metaData!!.containsKey(NotificationListenerService.META_DATA_DEFAULT_FILTER_TYPES))
        assertEquals("", metaData.getString(NotificationListenerService.META_DATA_DEFAULT_FILTER_TYPES))
        assertEquals(
            "conversations|alerting|silent|ongoing",
            metaData.getString(NotificationListenerService.META_DATA_DISABLED_FILTER_TYPES),
        )

        val wasGranted = NowPlayingAccess.isNotificationAccessGranted(context)
        var session: MediaSession? = null
        try {
            if (!wasGranted) {
                runNotificationShellCommand(
                    "cmd notification allow_listener ${component.flattenToString()}",
                )
            }
            val grantDeadline = SystemClock.elapsedRealtime() + 3_000L
            while (!NowPlayingAccess.isNotificationAccessGranted(context) &&
                SystemClock.elapsedRealtime() < grantDeadline
            ) {
                SystemClock.sleep(100)
            }
            assertTrue(NowPlayingAccess.isNotificationAccessGranted(context))

            compose.runOnUiThread {
                session = MediaSession(context, "now-playing-filter-test").apply {
                    setMetadata(
                        MediaMetadata.Builder()
                            .putString(MediaMetadata.METADATA_KEY_TITLE, "Paranoid Android")
                            .putString(MediaMetadata.METADATA_KEY_ARTIST, "Radiohead")
                            .build(),
                    )
                    setPlaybackState(
                        PlaybackState.Builder()
                            .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                            .build(),
                    )
                    isActive = true
                }
            }

            val mediaSessionManager = context.getSystemService(MediaSessionManager::class.java)!!
            var matchingController: MediaController? = null
            val sessionDeadline = SystemClock.elapsedRealtime() + 3_000L
            while (SystemClock.elapsedRealtime() < sessionDeadline) {
                val candidate = mediaSessionManager.getActiveSessions(component).firstOrNull { controller ->
                    controller.packageName == context.packageName &&
                        controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) == "Paranoid Android" &&
                        controller.playbackState?.state == PlaybackState.STATE_PLAYING
                }
                if (candidate != null) {
                    matchingController = candidate
                    break
                }
                SystemClock.sleep(100)
            }
            assertNotNull(matchingController)
            assertEquals("Radiohead", matchingController?.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST))
        } finally {
            compose.runOnUiThread {
                session?.run {
                    isActive = false
                    release()
                }
            }
            if (!wasGranted) {
                runNotificationShellCommand(
                    "cmd notification disallow_listener ${component.flattenToString()}",
                )
            }
        }
    }

    private fun runNotificationShellCommand(command: String) {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
    }

    private class FakeInstrumentedSessionSource : NowPlayingSessionSource {
        var stopped = false
            private set
        private var onSessionsChanged: ((List<MediaSessionSnapshot>) -> Unit)? = null

        override fun start(
            onSessionsChanged: (List<MediaSessionSnapshot>) -> Unit,
            onAccessLost: () -> Unit,
        ): Boolean {
            stopped = false
            this.onSessionsChanged = onSessionsChanged
            return true
        }

        override fun stop() {
            stopped = true
            onSessionsChanged = null
        }

        fun emit(sessions: List<MediaSessionSnapshot>) {
            onSessionsChanged?.invoke(sessions)
        }
    }
}

@RunWith(AndroidJUnit4::class)
class NowPlayingUpgradeActivityInstrumentedTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun directChatEntryShowsMandatoryUpgradePromptSurvivesRotationAndCompletesOnEmptySelection() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val email = MockServerData.ACCOUNT_EMAIL
        val account = AccountIdentity.forLogin(email, useMockServer = true)
        val repository = context.appContainer.repositoryFor(useMockServer = true)
        var scenario: ActivityScenario<ChatActivity>? = null
        try {
            SessionPrefs.logout()
            repository.signIn(
                SignInRequest(
                    email,
                    MockServerData.ACCOUNT_PASSWORD,
                    ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides()),
                ),
            ).getOrThrow()
            SessionPrefs.completeLogin(
                context,
                email,
                MockServerData.ACCOUNT_PASSWORD,
                true,
                ProviderOptions.ESCARGOT,
                ServerOverrides(),
                useMockServer = true,
            )
            BackgroundDeliveryPrefs.setKeepsConnectionAlive(context, false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                instrumentation.uiAutomation.grantRuntimePermission(
                    context.packageName,
                    Manifest.permission.POST_NOTIFICATIONS,
                )
            }
            NowPlayingPrefs.save(context, NowPlayingSettings(enabled = true, sourceMode = null), account)
            context.nowPlayingController.refreshState()

            val contactId = repository.contacts.value.first().id
            scenario = ActivityScenario.launch(ChatActivity.createIntent(context, contactId))

            compose.waitUntil(5_000) {
                runCatching { compose.onNodeWithTag("now-playing-upgrade-dialog").assertExists() }.isSuccess
            }
            Espresso.pressBack()
            compose.onNodeWithTag("now-playing-upgrade-dialog").assertIsDisplayed()

            // Open Selected apps picker, rotate/recreate, verify picker stays open, then save empty selection.
            compose.onNodeWithTag("now-playing-upgrade-selected-apps").performClick()
            compose.onNodeWithTag("now-playing-picker-dialog").assertIsDisplayed()
            scenario.recreate()
            compose.waitUntil(5_000) {
                runCatching { compose.onNodeWithTag("now-playing-picker-dialog").assertExists() }.isSuccess
            }
            compose.onNodeWithTag("now-playing-picker-confirm").performClick()
            compose.waitUntil(5_000) {
                runCatching { compose.onNodeWithTag("now-playing-picker-dialog").assertDoesNotExist() }.isSuccess
            }
            compose.onNodeWithTag("now-playing-upgrade-dialog").assertDoesNotExist()
            val saved = NowPlayingPrefs.read(context, account)
            assertTrue(saved.enabled)
            assertEquals(NowPlayingSourceMode.SelectedAppsOnly, saved.sourceMode)
            assertTrue(saved.selectedPackages.isEmpty())
            assertFalse(saved.requiresSourceSetup)
        } finally {
            scenario?.close()
            NowPlayingPrefs.save(context, NowPlayingSettings(), account)
            context.nowPlayingController.refreshState()
            BackgroundConnectionController.stop(context)
            repository.logout()
            SessionPrefs.disableRememberedCredentials(context, account = account)
            SessionPrefs.logout()
        }
    }
}
