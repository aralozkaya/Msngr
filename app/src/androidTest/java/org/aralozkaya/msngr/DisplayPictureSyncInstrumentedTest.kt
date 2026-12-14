@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.aralozkaya.msngr

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.aralozkaya.msngr.data.AddressBookSnapshot
import org.aralozkaya.msngr.data.ClearedUserTile
import org.aralozkaya.msngr.data.LiveMsnp18Client
import org.aralozkaya.msngr.data.MessengerEvent
import org.aralozkaya.msngr.data.MessengerRepository
import org.aralozkaya.msngr.data.MockMsnp18Client
import org.aralozkaya.msngr.data.MsnpClient
import org.aralozkaya.msngr.data.SignInRequest
import org.aralozkaya.msngr.data.SsoToken
import org.aralozkaya.msngr.data.StorageProfile
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.pages.ConnectionSettingsScreen
import org.aralozkaya.msngr.pages.DisplayPictureConflictDialog
import org.aralozkaya.msngr.protocol.DisplayPictureFormat
import org.aralozkaya.msngr.protocol.DisplayPictureLimits
import org.aralozkaya.msngr.protocol.Msnp18Protocol
import org.aralozkaya.msngr.protocol.MsnpCommand
import org.aralozkaya.msngr.protocol.MsnpTransport
import org.aralozkaya.msngr.ui.theme.MsngrTheme
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class DisplayPictureSyncInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var context: Context
    private lateinit var directory: File
    private lateinit var repository: MessengerRepository
    private lateinit var client: PictureClient
    private lateinit var sync: DisplayPictureSync
    private val email = "display-picture-sync@example.test"
    private val account get() = AccountIdentity.forLogin(email, useMockServer = true)
    private val old get() = context.assets.open("display_pictures/beach_chairs.png").use { it.readBytes() }
    private val new get() = context.assets.open("display_pictures/animatedusertile3.gif").use { it.readBytes() }

    @Before fun prepare() {
        SessionPrefs.logout()
        val target = compose.activity
        val prefix = "picture_sync_test_${UUID.randomUUID()}_"
        directory = File(target.noBackupFilesDir, prefix).apply { mkdirs() }
        context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun createDeviceProtectedStorageContext(): Context = this
            override fun getNoBackupFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "msngr_session_secure_keyset") target.applicationContext.getSharedPreferences(name, mode)
                else super.getSharedPreferences(prefix + name, mode)
        }
        login()
        client = PictureClient()
        repository = MessengerRepository(client, useMockServer = true)
        sync = DisplayPictureSync(context)
    }

    @After fun cleanup() {
        sync.close()
        repository.logout()
        SessionPrefs.rememberedProfiles(context).forEach { SessionPrefs.disableRememberedCredentials(context, account = it.accountIdentity) }
        SessionPrefs.logout()
        directory.deleteRecursively()
        AccountPreferences.reload(compose.activity)
    }

    @Test fun foregroundPollingDetectsRemovalWithoutRelaunchAndDoesNotReopenDismissedChoice() = runBlocking {
        val profile = connect(IncomingDisplayPicture(old, true))
        sync.close()
        sync = DisplayPictureSync(context, pollIntervalMillis = 30)
        sync.restore(repository, profile)
        sync.attach(repository)
        sync.setForeground(true)
        client.incoming = IncomingDisplayPicture(null, true)
        val conflict = withTimeout(3_000) { sync.state.first { it.conflict != null }.conflict!! }
        assertNull(conflict.incoming.bytes)
        assertArrayEquals(old, conflict.local.bytes)
        sync.dismiss(conflict.id)
        delay(150)
        assertNull(sync.state.value.conflict)
        assertArrayEquals(old, OwnDisplayPictureStore.read(context, account).bytes)
        val poll = client.pauseFetches()
        withTimeout(3_000) { poll.started.await() }
        val fetches = client.fetches
        sync.setForeground(false)
        withTimeout(3_000) { poll.finished.await() }
        assertFalse(poll.release.isCompleted)
        delay(100)
        assertEquals(fetches, client.fetches)
    }

    @Test fun accountInvalidationFetchesRemovalInBackgroundAndExplicitSaveRetiresTheConflict() = runBlocking {
        sync.restore(repository, connect(IncomingDisplayPicture(old, true)))
        sync.attach(repository)
        client.incoming = IncomingDisplayPicture(null, true)
        client.events.emit(MessengerEvent.OwnDisplayPictureChanged(account))
        withTimeout(3_000) { sync.state.first { it.conflict != null } }
        sync.saveProfile(repository, "You", new.displayPictureDataUri(), new,
            pictureChanged = true, statusMessage = "").getOrThrow()
        assertNull(sync.state.value.conflict)
        assertArrayEquals(new, OwnDisplayPictureStore.read(context, account).bytes)
        sync.refresh(repository)
        assertNull(sync.state.value.conflict)
        assertEquals(1, client.published.size)
    }

    @Test fun anInFlightDownloadCannotReplaceANewerLocalSnapshot() = runBlocking {
        sync.restore(repository, connect(IncomingDisplayPicture(old, true)))
        DisplayPictureSyncPrefs.setBehavior(context, DisplayPictureSyncBehavior.AlwaysIncoming)
        client.incoming = IncomingDisplayPicture(null, true)
        val fetch = client.pauseFetches()
        val refresh = async(Dispatchers.IO) { sync.refresh(repository) }
        withTimeout(3_000) { fetch.started.await() }
        OwnDisplayPictureStore.write(context, account, new)
        fetch.release.complete(Unit)
        refresh.await()
        assertArrayEquals(new, OwnDisplayPictureStore.read(context, account).bytes)
        assertArrayEquals(new, context.loadDisplayPictureBytes(repository.profile.value.avatarUri))
        assertNull(sync.state.value.conflict)
    }

    @Test fun aConflictChoiceIsRecheckedWhenTheOtherEndpointChangesAgain() = runBlocking {
        sync.restore(repository, connect(IncomingDisplayPicture(old, true)))
        client.incoming = IncomingDisplayPicture(new, true)
        sync.refresh(repository)
        val first = requireNotNull(sync.state.value.conflict)
        client.incoming = IncomingDisplayPicture(null, true)
        sync.resolve(repository, first.id, incoming = true)
        val latest = requireNotNull(sync.state.value.conflict)
        assertNotEquals(first.id, latest.id)
        assertNull(latest.incoming.bytes)
        assertArrayEquals(old, OwnDisplayPictureStore.read(context, account).bytes)
        assertTrue(client.published.isEmpty())
        sync.resolve(repository, latest.id, incoming = true)
        assertNull(sync.state.value.conflict)
        assertNull(OwnDisplayPictureStore.read(context, account).bytes)
    }

    @Test fun aTextOnlySaveDoesNotRemoveANewerPictureWhileTheEditorHadAnOlderDraft() = runBlocking {
        sync.restore(repository, connect(IncomingDisplayPicture(old, true)))
        val draftAvatar = repository.profile.value.avatarUri
        DisplayPictureSyncPrefs.setBehavior(context, DisplayPictureSyncBehavior.AlwaysIncoming)
        client.incoming = IncomingDisplayPicture(new, true)
        sync.refresh(repository)
        sync.saveProfile(repository, "Renamed", draftAvatar, null,
            pictureChanged = false, statusMessage = "").getOrThrow()
        assertTrue(client.published.isEmpty())
        assertArrayEquals(new, OwnDisplayPictureStore.read(context, account).bytes)
        assertArrayEquals(new, context.loadDisplayPictureBytes(repository.profile.value.avatarUri))
    }

    @Test fun firstLoginUsesServerDirectlyUnderEveryPolicyIncludingNoPicture() = runBlocking {
        val profile = connect(IncomingDisplayPicture(new, true))
        for (behavior in DisplayPictureSyncBehavior.entries) for (bytes in listOf(new, null)) {
            OwnDisplayPictureStore.clear(context, account)
            DisplayPictureSyncPrefs.setBehavior(context, behavior)
            val fresh = DisplayPictureSync(context)
            fresh.restore(repository, profile.copy(avatarUri = bytes?.displayPictureDataUri()))
            assertNull(fresh.state.value.conflict)
            assertTrue(OwnDisplayPictureStore.read(context, account).initialized)
            assertArrayEquals(bytes, OwnDisplayPictureStore.read(context, account).bytes)
            assertTrue(client.published.isEmpty())
        }
    }

    @Test fun changedServerPictureSurvivesControllerRestartUntilUserChoosesIncoming() = runBlocking {
        val profile = connect(IncomingDisplayPicture(old, true))
        sync.restore(repository, profile)
        client.incoming = IncomingDisplayPicture(new, true)
        val relaunched = DisplayPictureSync(context)
        relaunched.refresh(repository)
        assertEquals(1, client.fetches)
        val conflict = requireNotNull(relaunched.state.value.conflict)
        assertArrayEquals(old, conflict.local.bytes)
        assertArrayEquals(new, conflict.incoming.bytes)
        assertArrayEquals(old, OwnDisplayPictureStore.read(context, account).bytes)
        assertArrayEquals(old, context.loadDisplayPictureBytes(repository.profile.value.avatarUri))
        assertTrue(client.published.isEmpty())
        relaunched.resolve(repository, conflict.id, incoming = true)
        assertNull(relaunched.state.value.conflict)
        assertArrayEquals(new, OwnDisplayPictureStore.read(context, account).bytes)
        assertArrayEquals(new, context.loadDisplayPictureBytes(SessionPrefs.readUserProfile(context).avatarUri))
        assertTrue(client.published.isEmpty())
        relaunched.refresh(repository)
        assertNull(relaunched.state.value.conflict)
    }

    @Test fun firstForegroundSignInDoesNotCompareAgainBeforeTheNextLaunch() = runBlocking {
        val profile = connect(IncomingDisplayPicture(old, true))
        sync.restore(repository, profile, skipNextRefresh = true)
        client.incoming = IncomingDisplayPicture(new, true)
        sync.requestRefresh(repository)
        assertEquals(0, client.fetches)
        assertNull(sync.state.value.conflict)
        sync.refresh(repository)
        assertEquals(1, client.fetches)
        assertNotNull(sync.state.value.conflict)
    }

    @Test fun keepingLocalPublishesItsOriginalBytesAndFailedUploadCanBeRetried() = runBlocking {
        connect(IncomingDisplayPicture(new, true))
        OwnDisplayPictureStore.write(context, account, old)
        sync.refresh(repository)
        val conflict = requireNotNull(sync.state.value.conflict)
        client.uploadFailure = IOException("Storage is unavailable. Try again.")
        sync.resolve(repository, conflict.id, incoming = false)
        assertNotNull(sync.state.value.conflict)
        assertEquals("Storage is unavailable. Try again.", sync.state.value.error)
        assertFalse(sync.state.value.busy)
        assertArrayEquals(old, OwnDisplayPictureStore.read(context, account).bytes)
        client.uploadFailure = null
        sync.resolve(repository, conflict.id, incoming = false)
        assertArrayEquals(old, client.published.single())
        assertNull(sync.state.value.conflict)
        sync.refresh(repository)
        assertNull(sync.state.value.conflict)
    }

    @Test fun alwaysIncomingAndAlwaysLocalResolveWithoutPrompting() = runBlocking {
        connect(IncomingDisplayPicture(new, true))
        OwnDisplayPictureStore.write(context, account, old)
        DisplayPictureSyncPrefs.setBehavior(context, DisplayPictureSyncBehavior.AlwaysIncoming)
        sync.refresh(repository)
        assertNull(sync.state.value.conflict)
        assertArrayEquals(new, OwnDisplayPictureStore.read(context, account).bytes)
        assertTrue(client.published.isEmpty())
        OwnDisplayPictureStore.write(context, account, old)
        DisplayPictureSyncPrefs.setBehavior(context, DisplayPictureSyncBehavior.AlwaysLocal)
        sync.refresh(repository)
        assertNull(sync.state.value.conflict)
        assertArrayEquals(old, client.published.single())
        assertArrayEquals(old, OwnDisplayPictureStore.read(context, account).bytes)
    }

    @Test fun explicitLocalAndServerRemovalsAreComparedAndResolvedAsRealChoices() = runBlocking {
        connect(IncomingDisplayPicture(new, true))
        OwnDisplayPictureStore.write(context, account, null)
        sync.refresh(repository)
        assertNull(sync.state.value.conflict?.local?.uri)
        assertNotNull(sync.state.value.conflict)
        DisplayPictureSyncPrefs.setBehavior(context, DisplayPictureSyncBehavior.AlwaysLocal)
        sync.refresh(repository)
        assertEquals(1, client.published.size)
        assertNull(client.published.single())
        assertTrue(OwnDisplayPictureStore.read(context, account).initialized)
        OwnDisplayPictureStore.write(context, account, old)
        client.incoming = IncomingDisplayPicture(null, true)
        DisplayPictureSyncPrefs.setBehavior(context, DisplayPictureSyncBehavior.AskEveryTime)
        sync.refresh(repository)
        val conflict = requireNotNull(sync.state.value.conflict)
        assertNull(conflict.incomingUri)
        sync.resolve(repository, conflict.id, incoming = true)
        assertNull(repository.profile.value.avatarUri)
        assertTrue(OwnDisplayPictureStore.read(context, account).initialized)
        assertNull(OwnDisplayPictureStore.read(context, account).bytes)
    }

    @Test fun failedAndInvalidFetchesPreserveLocalAndDoNotInitializeFirstLogin() = runBlocking {
        val profile = connect(IncomingDisplayPicture())
        sync.restore(repository, profile)
        assertFalse(OwnDisplayPictureStore.read(context, account).initialized)
        client.incoming = IncomingDisplayPicture(byteArrayOf(1, 2, 3), true)
        sync.refresh(repository)
        assertFalse(OwnDisplayPictureStore.read(context, account).initialized)
        OwnDisplayPictureStore.write(context, account, old)
        for (incoming in listOf(IncomingDisplayPicture(), IncomingDisplayPicture(byteArrayOf(1, 2), true))) {
            client.incoming = incoming
            sync.refresh(repository)
            assertArrayEquals(old, OwnDisplayPictureStore.read(context, account).bytes)
            assertArrayEquals(old, context.loadDisplayPictureBytes(repository.profile.value.avatarUri))
            assertNull(sync.state.value.conflict)
        }
    }

    @Test fun identicalBytesWithDifferentUrisDoNotAskAndInlineSaveRestoresAfterSignOut() = runBlocking {
        connect(IncomingDisplayPicture(new, true))
        SessionPrefs.saveUserProfile(context, "You", Presence.Online, new.displayPictureDataUri())
        val fileUri = SessionPrefs.readUserProfile(context).avatarUri
        assertTrue(fileUri?.startsWith("file:") == true)
        SessionPrefs.logout()
        SessionPrefs.activateRememberedSession(context)
        assertArrayEquals(new, context.loadDisplayPictureBytes(SessionPrefs.readUserProfile(context).avatarUri))
        sync.refresh(repository)
        assertNull(sync.state.value.conflict)
        assertTrue(client.published.isEmpty())
    }

    @Test fun deferredChoiceIsPreservedForTheNextLaunchAndNotImmediatelyReopened() = runBlocking {
        connect(IncomingDisplayPicture(new, true))
        OwnDisplayPictureStore.write(context, account, old)
        sync.refresh(repository)
        sync.dismiss(requireNotNull(sync.state.value.conflict).id)
        sync.refresh(repository)
        assertNull(sync.state.value.conflict)
        assertArrayEquals(old, OwnDisplayPictureStore.read(context, account).bytes)
        val nextLaunch = DisplayPictureSync(context)
        nextLaunch.refresh(repository)
        assertNotNull(nextLaunch.state.value.conflict)
    }

    @Test fun fetchForPreviousAccountCannotChangeAnotherAccountsPictureOrPreferences() = runBlocking {
        connect(IncomingDisplayPicture(new, true))
        OwnDisplayPictureStore.write(context, account, old)
        DisplayPictureSyncPrefs.setBehavior(context, DisplayPictureSyncBehavior.AlwaysIncoming)
        val fetch = client.pauseFetches()
        val refresh = async(Dispatchers.IO) { sync.refresh(repository) }
        withTimeout(3_000) { fetch.started.await() }
        SessionPrefs.completeLogin(context, "other@example.test", "password", true, ProviderOptions.ESCARGOT,
            ServerOverrides(), useMockServer = true)
        fetch.release.complete(Unit)
        refresh.await()
        val other = requireNotNull(SessionPrefs.preferenceAccount(context))
        assertFalse(OwnDisplayPictureStore.read(context, other).initialized)
        assertEquals(DisplayPictureSyncBehavior.AskEveryTime, DisplayPictureSyncPrefs.behavior(context))
        assertArrayEquals(old, OwnDisplayPictureStore.read(context, account).bytes)
        assertNull(sync.state.value.conflict)
    }

    @Test fun forgettingAccountDeletesItsSavedPictureAndPolicy() {
        OwnDisplayPictureStore.write(context, account, old)
        DisplayPictureSyncPrefs.setBehavior(context, DisplayPictureSyncBehavior.AlwaysLocal)
        SessionPrefs.disableRememberedCredentials(context, account = account)
        assertFalse(OwnDisplayPictureStore.read(context, account).initialized)
        assertEquals(DisplayPictureSyncBehavior.AskEveryTime, DisplayPictureSyncPrefs.behavior(context, account))
    }

    @Test fun comparisonModalPlacesOldPictureArrowAndIncomingPictureInOrderAndHandlesBusyState() {
        val local = OwnDisplayPictureStore.write(context, account, old)
        val conflict = DisplayPictureConflict(account, local, IncomingDisplayPicture(new, true))
        var state by mutableStateOf(DisplayPictureSyncState(conflict))
        var oldChoices = 0; var newChoices = 0; var dismissals = 0
        compose.setContent {
            MsngrTheme { DisplayPictureConflictDialog(conflict, state, { oldChoices++ }, { newChoices++ }, { dismissals++ }) }
        }
        val left = compose.onNodeWithTag("old-display-picture").fetchSemanticsNode().boundsInRoot
        val arrow = compose.onNodeWithContentDescription("Changed to").fetchSemanticsNode().boundsInRoot
        val right = compose.onNodeWithTag("incoming-display-picture").fetchSemanticsNode().boundsInRoot
        assertTrue(left.right < arrow.left && arrow.right < right.left)
        screenshot("display-picture-conflict")
        compose.onNodeWithTag("keep-local-picture").performClick()
        compose.onNodeWithTag("use-incoming-picture").performClick()
        assertEquals(1, oldChoices); assertEquals(1, newChoices)
        compose.runOnIdle { state = state.copy(busy = true) }
        compose.onNodeWithTag("keep-local-picture").assertIsNotEnabled()
        compose.onNodeWithTag("use-incoming-picture").assertIsNotEnabled()
        compose.onNodeWithText("Not now").assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(busy = false, error = "Try again") }
        compose.onNodeWithTag("picture-sync-error").assertExists()
        compose.onNodeWithTag("use-incoming-picture").assertIsEnabled()
        compose.onNodeWithText("Not now").performClick()
        assertEquals(1, dismissals)
    }

    @Test fun connectionSettingDefaultsToAskAndPersistsEveryChoice() {
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                MsngrTheme { ConnectionSettingsScreen(PaddingValues(), TopAppBarDefaults.pinnedScrollBehavior(), {}) }
            }
        }
        assertEquals(DisplayPictureSyncBehavior.AskEveryTime, DisplayPictureSyncPrefs.behavior(context))
        compose.onNodeWithTag("display-picture-sync-setting").performScrollTo().performClick()
        compose.onNodeWithTag("picture-sync-AskEveryTime").assertIsSelected()
        screenshot("display-picture-sync-setting")
        for (behavior in DisplayPictureSyncBehavior.entries) {
            compose.onNodeWithTag("picture-sync-${behavior.name}").performClick()
            assertEquals(behavior, DisplayPictureSyncPrefs.behavior(context))
            compose.onNodeWithTag("display-picture-sync-setting").performScrollTo().performClick()
            compose.onNodeWithTag("picture-sync-${behavior.name}").assertIsSelected()
        }
    }

    @Test fun saveProfileAwaitsStatusFailureAndMarksPendingPublishUntilSucceeded() = runBlocking {
        sync.restore(repository, connect(IncomingDisplayPicture(old, true)))
        val avatarUri = repository.profile.value.avatarUri

        client.statusFailure = IOException("storage offline")
        val failed = sync.saveProfile(
            repository,
            "You",
            avatarUri,
            null,
            pictureChanged = false,
            statusMessage = "Pending edit",
        )
        assertTrue(failed.isFailure)
        val pendingMerge = SessionPrefs.mergeSignedInProfile(
            context,
            UserProfileSnapshot("You", email, Presence.Online, statusMessage = "From server"),
            account,
        )
        assertEquals("Pending edit", pendingMerge.profile.statusMessage)
        assertTrue(pendingMerge.shouldPublishStatusMessage)

        client.statusFailure = null
        sync.saveProfile(
            repository,
            "You",
            avatarUri,
            null,
            pictureChanged = false,
            statusMessage = "Synced edit",
        ).getOrThrow()
        assertEquals(listOf("Synced edit"), client.publishedStatuses)

        val syncedMerge = SessionPrefs.mergeSignedInProfile(
            context,
            UserProfileSnapshot("You", email, Presence.Online, statusMessage = "From PC"),
            account,
        )
        assertEquals("From PC", syncedMerge.profile.statusMessage)
        // Non-empty server status still needs UUX on the newly signed-in MSNP session.
        assertTrue(syncedMerge.shouldPublishStatusMessage)
    }

    @Test fun mergeSignedInProfileAdoptsServerUpdatesAndConfirmedDeletionsWithoutOverwritingPendingOrEscargotEdits() {
        SessionPrefs.saveUserProfile(
            context,
            username = "You",
            presence = Presence.Online,
            avatarUri = null,
            statusMessage = "Old phone status",
            saveDisplayPicture = false,
        )
        SessionPrefs.recordServerStatusMessage(context, "Old phone status", account)

        val remoteUpdated = SessionPrefs.mergeSignedInProfile(
            context,
            UserProfileSnapshot("You", email, Presence.Online, statusMessage = "From desktop"),
            account,
        )
        assertEquals("From desktop", remoteUpdated.profile.statusMessage)
        assertTrue(remoteUpdated.shouldPublishStatusMessage)

        val remoteCleared = SessionPrefs.mergeSignedInProfile(
            context,
            UserProfileSnapshot("You", email, Presence.Online, statusMessage = ""),
            account,
        )
        assertEquals("", remoteCleared.profile.statusMessage)
        assertFalse(remoteCleared.shouldPublishStatusMessage)

        // When no server status was ever recorded (e.g. Escargot without GetProfile PSM), preserve local.
        SessionPrefs.saveUserProfile(
            context,
            username = "You",
            presence = Presence.Online,
            avatarUri = null,
            statusMessage = "Local Escargot status",
            saveDisplayPicture = false,
        )
        SessionPrefs.recordServerStatusMessage(context, "", account)
        val escargotPreserved = SessionPrefs.mergeSignedInProfile(
            context,
            UserProfileSnapshot("You", email, Presence.Online, statusMessage = ""),
            account,
        )
        assertEquals("Local Escargot status", escargotPreserved.profile.statusMessage)
        assertTrue(escargotPreserved.shouldPublishStatusMessage)

        // Pending offline edit overrides even a newer server status until published.
        SessionPrefs.saveUserProfile(
            context,
            username = "You",
            presence = Presence.Online,
            avatarUri = null,
            statusMessage = "Offline edit",
            saveDisplayPicture = false,
        )
        SessionPrefs.recordServerStatusMessage(context, "From desktop", account)
        SessionPrefs.setPendingStatusMessagePublish(context, true, account)
        val pendingWins = SessionPrefs.mergeSignedInProfile(
            context,
            UserProfileSnapshot("You", email, Presence.Online, statusMessage = "Other client"),
            account,
        )
        assertEquals("Offline edit", pendingWins.profile.statusMessage)
        assertTrue(pendingWins.shouldPublishStatusMessage)
    }

    @Test fun roamingSettingDefaultsOnAndHidesDisplayPictureChangesWhenTurnedOff() {
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                MsngrTheme { ConnectionSettingsScreen(PaddingValues(), TopAppBarDefaults.pinnedScrollBehavior(), {}) }
            }
        }
        assertTrue(DisplayPictureSyncPrefs.usesSamePictureAndStatusEverywhere(context, account))
        compose.onNodeWithTag("roaming-profile-setting").performScrollTo().assertExists()
        compose.onNodeWithTag("display-picture-sync-setting").performScrollTo().assertExists()

        compose.onNodeWithTag("roaming-profile-setting").performScrollTo().performClick()
        assertFalse(DisplayPictureSyncPrefs.usesSamePictureAndStatusEverywhere(context, account))
        compose.onNodeWithTag("display-picture-sync-setting").assertDoesNotExist()

        compose.onNodeWithTag("roaming-profile-setting").performScrollTo().performClick()
        assertTrue(DisplayPictureSyncPrefs.usesSamePictureAndStatusEverywhere(context, account))
        compose.onNodeWithTag("display-picture-sync-setting").performScrollTo().assertExists()

        DisplayPictureSyncPrefs.setUsesSamePictureAndStatusEverywhere(context, false, account)
        SessionPrefs.disableRememberedCredentials(context, account = account)
        assertTrue(DisplayPictureSyncPrefs.usesSamePictureAndStatusEverywhere(context, account))
    }

    @Test fun roamingDisabledKeepsLocalPictureAndStatusAcrossSignInAndRefresh() = runBlocking {
        OwnDisplayPictureStore.write(context, account, old)
        SessionPrefs.saveUserProfile(
            context,
            username = "You",
            presence = Presence.Online,
            avatarUri = null,
            statusMessage = "Local device status",
            saveDisplayPicture = false,
        )
        SessionPrefs.recordServerStatusMessage(context, "Old server status", account)
        DisplayPictureSyncPrefs.setUsesSamePictureAndStatusEverywhere(context, false, account)

        val merged = SessionPrefs.mergeSignedInProfile(
            context,
            UserProfileSnapshot("You", email, Presence.Online, statusMessage = "From PC"),
            account,
        )
        assertEquals("Local device status", merged.profile.statusMessage)
        assertTrue(merged.shouldPublishStatusMessage)

        val profile = connect(IncomingDisplayPicture(new, true))
        sync.restore(repository, profile)
        sync.refresh(repository)

        assertNull(sync.state.value.conflict)
        assertEquals(0, client.fetches)
        assertTrue(client.published.isEmpty())
        assertArrayEquals(old, OwnDisplayPictureStore.read(context, account).bytes)
        assertArrayEquals(old, context.loadDisplayPictureBytes(repository.profile.value.avatarUri))
    }

    @Test fun reencodingServerDoesNotCauseConflictLoopAfterExplicitSave() = runBlocking {
        val reencoded = old + byteArrayOf(0x11, 0x22)
        client.serverTransform = { reencoded.copyOf() }
        sync.restore(repository, connect(IncomingDisplayPicture(null, true)))
        sync.saveProfile(repository, "You", old.displayPictureDataUri(), old,
            pictureChanged = true, statusMessage = "").getOrThrow()
        assertEquals(reencoded.sha256Hex(), OwnDisplayPictureStore.read(context, account).syncedServerHash)
        client.adopted.clear()

        repeat(3) {
            sync.refresh(repository)
            assertNull(sync.state.value.conflict)
            assertArrayEquals(old, OwnDisplayPictureStore.read(context, account).bytes)
            assertArrayEquals(old, context.loadDisplayPictureBytes(repository.profile.value.avatarUri))
        }
        assertEquals(1, client.published.size)
        assertEquals(3, client.adopted.size)
        assertTrue(client.adopted.all { it?.contentEquals(old) == true })
    }

    @Test fun flatteningServerPreservesAnimatedGifAcrossPollsAndSignInRestoresUnderEveryPolicy() = runBlocking {
        val flattenedStatic = old // Server flattens the animated GIF into a static PNG.
        client.serverTransform = { flattenedStatic.copyOf() }
        sync.restore(repository, connect(IncomingDisplayPicture(null, true)))
        sync.saveProfile(repository, "You", new.displayPictureDataUri(), new,
            pictureChanged = true, statusMessage = "").getOrThrow()
        assertEquals(flattenedStatic.sha256Hex(), OwnDisplayPictureStore.read(context, account).syncedServerHash)

        for (behavior in DisplayPictureSyncBehavior.entries) {
            DisplayPictureSyncPrefs.setBehavior(context, behavior)
            client.incoming = IncomingDisplayPicture(flattenedStatic, true)
            val freshRepo = MessengerRepository(client, useMockServer = true)
            val relaunched = DisplayPictureSync(context)
            try {
                val profile = freshRepo.signIn(SignInRequest(email, "password",
                    ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides()))).getOrThrow()
                relaunched.restore(freshRepo, profile)
                relaunched.refresh(freshRepo)
                assertNull(relaunched.state.value.conflict)
                assertArrayEquals(new, OwnDisplayPictureStore.read(context, account).bytes)
                assertArrayEquals(new, context.loadDisplayPictureBytes(freshRepo.profile.value.avatarUri))
            } finally {
                relaunched.close()
                freshRepo.logout()
            }
        }
        assertEquals(1, client.published.size)
        assertTrue(client.adopted.last()?.contentEquals(new) == true)
    }

    @Test fun genuineRemoteChangeStillPromptsAndKeepingLocalStopsTheLoop() = runBlocking {
        val reencoded = old + byteArrayOf(0x33)
        val remoteChanged = old + byteArrayOf(0x44)
        client.serverTransform = { reencoded.copyOf() }
        sync.restore(repository, connect(IncomingDisplayPicture(null, true)))
        sync.saveProfile(repository, "You", old.displayPictureDataUri(), old,
            pictureChanged = true, statusMessage = "").getOrThrow()

        client.incoming = IncomingDisplayPicture(remoteChanged, true)
        sync.refresh(repository)
        val conflict = requireNotNull(sync.state.value.conflict)
        assertArrayEquals(old, conflict.local.bytes)
        assertArrayEquals(remoteChanged, conflict.incoming.bytes)

        client.serverTransform = { (old + byteArrayOf(0x55)).copyOf() }
        client.incoming = IncomingDisplayPicture(remoteChanged, true)
        sync.resolve(repository, conflict.id, incoming = false)
        assertNull(sync.state.value.conflict)
        sync.refresh(repository)
        assertNull(sync.state.value.conflict)
        assertArrayEquals(old, OwnDisplayPictureStore.read(context, account).bytes)
    }

    @Test fun uploadedPictureMatcherAcceptsReencodedAndFlattenedCopiesAndRejectsDifferentPictures() {
        val beachChairs = old
        val chessPieces = context.assets.open("display_pictures/chess_pieces.png").use { it.readBytes() }
        val fallGif = context.assets.open("display_pictures/fall.gif").use { it.readBytes() }

        val decodedPng = requireNotNull(BitmapFactory.decodeByteArray(beachChairs, 0, beachChairs.size))
        val scaledPng = Bitmap.createScaledBitmap(decodedPng, 64, 64, true)
        val reencodedJpeg = java.io.ByteArrayOutputStream().apply {
            scaledPng.compress(Bitmap.CompressFormat.JPEG, 75, this)
        }.toByteArray()
        decodedPng.recycle()
        scaledPng.recycle()

        val decodedGifFrame = requireNotNull(BitmapFactory.decodeByteArray(fallGif, 0, fallGif.size))
        val flattenedGifPng = java.io.ByteArrayOutputStream().apply {
            decodedGifFrame.compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        decodedGifFrame.recycle()

        assertTrue(matchesUploadedDisplayPicture(beachChairs, reencodedJpeg))
        assertTrue(matchesUploadedDisplayPicture(fallGif, flattenedGifPng))
        assertFalse(matchesUploadedDisplayPicture(beachChairs, chessPieces))
        assertFalse(matchesUploadedDisplayPicture(fallGif, beachChairs))
        assertFalse(matchesUploadedDisplayPicture(beachChairs, byteArrayOf(1, 2, 3, 4)))
    }

    @Test fun encodeRoamingDisplayPicturePngHandlesAnimatedGifAndOversizedJpeg() {
        val animatedGif = context.assets.open("display_pictures/animatedusertile1.gif").use { it.readBytes() }
        val gifPng = requireNotNull(encodeRoamingDisplayPicturePng(animatedGif))
        assertEquals(DisplayPictureFormat.PNG, DisplayPictureFormat.detect(gifPng))
        assertTrue(gifPng.size <= DisplayPictureLimits.MAX_BYTES)
        assertFalse(ClearedUserTile.matches(gifPng))
        assertTrue(matchesUploadedDisplayPicture(animatedGif, gifPng))

        // Build a 512x512 photo-like textured JPEG <= 200 KB whose full-res PNG exceeds 200 KB.
        val width = 512
        val height = 512
        val texturedBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        var state = 0x12345678
        for (y in 0 until height) {
            for (x in 0 until width) {
                state = state * 1664525 + 1013904223
                val grain = ((state ushr 24) and 0x1F) - 16
                val r = ((x * 255 / width) + grain).coerceIn(0, 255)
                val g = ((y * 255 / height) + grain).coerceIn(0, 255)
                val b = ((((x xor y) * 255) / width) + grain).coerceIn(0, 255)
                pixels[y * width + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        texturedBitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        val jpegBytes = java.io.ByteArrayOutputStream().apply {
            texturedBitmap.compress(Bitmap.CompressFormat.JPEG, 70, this)
        }.toByteArray()
        texturedBitmap.recycle()
        val decodedJpeg = requireNotNull(BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size))
        val fullResPng = java.io.ByteArrayOutputStream().apply {
            decodedJpeg.compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        decodedJpeg.recycle()
        assertTrue(jpegBytes.size <= DisplayPictureLimits.MAX_BYTES)
        assertTrue(fullResPng.size > DisplayPictureLimits.MAX_BYTES)

        val resizedPng = requireNotNull(encodeRoamingDisplayPicturePng(jpegBytes))
        assertEquals(DisplayPictureFormat.PNG, DisplayPictureFormat.detect(resizedPng))
        assertTrue(resizedPng.size <= DisplayPictureLimits.MAX_BYTES)
        val resizedBitmap = requireNotNull(BitmapFactory.decodeByteArray(resizedPng, 0, resizedPng.size))
        assertTrue(resizedBitmap.width < width || resizedBitmap.height < height)
        resizedBitmap.recycle()
        assertFalse(ClearedUserTile.matches(resizedPng))
        assertTrue(matchesUploadedDisplayPicture(jpegBytes, resizedPng))
    }

    @Test fun escargotStylePngFallbackPreservesOriginalGifAndAvoidsConflictLoop() = runBlocking {
        val escargotAccount = AccountIdentity.forLogin(email, ProviderOptions.ESCARGOT, useMockServer = false)
        SessionPrefs.logout()
        SessionPrefs.completeLogin(context, email, "password", true, ProviderOptions.ESCARGOT,
            ServerOverrides(), useMockServer = false)
        DisplayPictureSyncPrefs.setBehavior(context, DisplayPictureSyncBehavior.AskEveryTime)
        val slots = linkedMapOf<String, ByteArray>("png" to ClearedUserTile.bytes())
        val transport = FakeEscargotTransport(email)
        val liveClient = LiveMsnp18Client(
            transport = transport,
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
            },
            removeStorageDisplayPicture = { _, _, _, _ -> },
        )
        val liveRepo = MessengerRepository(liveClient, useMockServer = false)
        val liveSync = DisplayPictureSync(context)
        try {
            val serverConfig = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())
            val signInProfile = liveRepo.signIn(SignInRequest(email, "password", serverConfig)).getOrThrow()
            liveSync.restore(liveRepo, signInProfile, expected = escargotAccount)

            // Simulate Escargot state after removal (ClearedUserTile in .png slot).
            liveSync.saveProfile(liveRepo, "You", null, null, pictureChanged = true, statusMessage = "").getOrThrow()
            assertTrue(ClearedUserTile.matches(requireNotNull(slots["png"])))

            // Upload animated GIF -> fallback updates .png slot while local keeps exact GIF.
            val gifBytes = new
            liveSync.saveProfile(liveRepo, "You", gifBytes.displayPictureDataUri(), gifBytes,
                pictureChanged = true, statusMessage = "").getOrThrow()
            val storedGif = OwnDisplayPictureStore.read(context, escargotAccount)
            assertArrayEquals(gifBytes, storedGif.bytes)
            assertEquals(slots["png"]!!.sha256Hex(), storedGif.syncedServerHash)
            assertNull(liveSync.state.value.conflict)

            liveSync.refresh(liveRepo)
            assertNull(liveSync.state.value.conflict)
            assertArrayEquals(gifBytes, OwnDisplayPictureStore.read(context, escargotAccount).bytes)

            val relaunchedSync = DisplayPictureSync(context)
            try {
                val restoredProfile = liveRepo.signIn(SignInRequest(email, "password", serverConfig)).getOrThrow()
                relaunchedSync.restore(liveRepo, restoredProfile, expected = escargotAccount)
                relaunchedSync.refresh(liveRepo)
                assertNull(relaunchedSync.state.value.conflict)
                assertArrayEquals(gifBytes, OwnDisplayPictureStore.read(context, escargotAccount).bytes)
            } finally {
                relaunchedSync.close()
            }

            // Also upload JPEG -> fallback updates .png slot while local keeps exact JPEG.
            val decoded = requireNotNull(BitmapFactory.decodeByteArray(old, 0, old.size))
            val jpegBytes = java.io.ByteArrayOutputStream().apply {
                decoded.compress(Bitmap.CompressFormat.JPEG, 85, this)
            }.toByteArray()
            decoded.recycle()
            liveSync.saveProfile(liveRepo, "You", jpegBytes.displayPictureDataUri(), jpegBytes,
                pictureChanged = true, statusMessage = "").getOrThrow()
            val storedJpeg = OwnDisplayPictureStore.read(context, escargotAccount)
            assertArrayEquals(jpegBytes, storedJpeg.bytes)
            assertEquals(slots["png"]!!.sha256Hex(), storedJpeg.syncedServerHash)
            liveSync.refresh(liveRepo)
            assertNull(liveSync.state.value.conflict)
            assertArrayEquals(jpegBytes, OwnDisplayPictureStore.read(context, escargotAccount).bytes)
        } finally {
            liveSync.close()
            liveRepo.logout()
            OwnDisplayPictureStore.clear(context, escargotAccount)
        }
    }

    @Test fun adoptingSiblingAnimatedGifPersistsSyncedServerHashAndPreventsStaticConflictAfterDesktopLeaves() = runBlocking {
        val animatedGif = context.assets.open("display_pictures/animatedusertile1.gif").use { it.readBytes() }
        val flattenedPng = encodeRoamingDisplayPicturePng(animatedGif)!!
        client.incoming = IncomingDisplayPicture(animatedGif, true)
        client.setSyncedMapping(animatedGif, flattenedPng)

        sync.restore(repository, connect(client.incoming))
        assertEquals(flattenedPng.sha256Hex(), OwnDisplayPictureStore.read(context, account).syncedServerHash)
        assertArrayEquals(animatedGif, OwnDisplayPictureStore.read(context, account).bytes)

        // Desktop logs out so subsequent refreshes receive the flattened static storage PNG.
        client.incoming = IncomingDisplayPicture(flattenedPng, true)
        repeat(2) {
            sync.refresh(repository)
            assertNull(sync.state.value.conflict)
            assertArrayEquals(animatedGif, OwnDisplayPictureStore.read(context, account).bytes)
        }
    }

    @Test fun uploadedPictureMatcherHandlesAnimatedGifLogicalCanvasAndLetterboxedSquareTile() {
        val wide = Bitmap.createBitmap(120, 60, Bitmap.Config.ARGB_8888).apply {
            val canvas = android.graphics.Canvas(this)
            canvas.drawColor(android.graphics.Color.rgb(20, 110, 210))
            val paint = android.graphics.Paint().apply { color = android.graphics.Color.rgb(230, 180, 30) }
            canvas.drawRect(30f, 10f, 90f, 50f, paint)
        }
        val uploadedBytes = java.io.ByteArrayOutputStream().apply {
            wide.compress(Bitmap.CompressFormat.JPEG, 90, this)
        }.toByteArray()
        val letterboxed = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply {
            val canvas = android.graphics.Canvas(this)
            canvas.drawColor(android.graphics.Color.BLACK)
            canvas.drawBitmap(wide, null, android.graphics.Rect(0, 24, 96, 72), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        }
        wide.recycle()
        val storedBytes = java.io.ByteArrayOutputStream().apply {
            letterboxed.compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        letterboxed.recycle()
        assertTrue(matchesUploadedDisplayPicture(uploadedBytes, storedBytes))

        val animatedGif = context.assets.open("display_pictures/animatedusertile1.gif").use { it.readBytes() }
        val flattenedPng = encodeRoamingDisplayPicturePng(animatedGif)!!
        assertTrue(matchesUploadedDisplayPicture(animatedGif, flattenedPng))
    }

    private fun login() = SessionPrefs.completeLogin(context, email, "password", true, ProviderOptions.ESCARGOT,
        ServerOverrides(), useMockServer = true)

    private suspend fun connect(incoming: IncomingDisplayPicture): UserProfileSnapshot {
        client.incoming = incoming
        return repository.signIn(SignInRequest(email, "password",
            ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides()))).getOrThrow()
    }

    private class FetchGate {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
    }

    private class PictureClient : MsnpClient by MockMsnp18Client(signInDelayMillis = 0) {
        override val events = MutableSharedFlow<MessengerEvent>(extraBufferCapacity = 16)
        @Volatile var incoming = IncomingDisplayPicture()
        @Volatile var serverTransform: (ByteArray) -> ByteArray = { it }
        @Volatile private var lastSyncedServerMapping: Pair<String, String>? = null
        private val fetchCount = AtomicInteger()
        val fetches get() = fetchCount.get()
        var uploadFailure: Exception? = null
        var statusFailure: Exception? = null
        @Volatile private var gate: FetchGate? = null
        fun pauseFetches() = FetchGate().also { gate = it }
        val published = mutableListOf<ByteArray?>()
        val adopted = mutableListOf<ByteArray?>()
        val publishedStatuses = mutableListOf<String>()
        override suspend fun signIn(request: SignInRequest) = Result.success(UserProfileSnapshot("You", request.email,
            request.initialPresence, incoming.bytes?.takeIf { org.aralozkaya.msngr.protocol.DisplayPictureFormat.detect(it) != null }?.displayPictureDataUri(),
            displayPictureFetched = incoming.fetched))
        override suspend fun fetchOwnDisplayPicture(): IncomingDisplayPicture {
            fetchCount.incrementAndGet()
            gate?.let {
                it.started.complete(Unit)
                try { it.release.await() } finally { it.finished.complete(Unit) }
            }
            return incoming
        }
        fun setSyncedMapping(local: ByteArray, stored: ByteArray) {
            lastSyncedServerMapping = local.sha256Hex() to stored.sha256Hex()
        }
        override fun syncedDisplayPictureStorageHash(localBytes: ByteArray?): String? {
            val hash = localBytes?.sha256Hex() ?: return null
            return lastSyncedServerMapping?.takeIf { it.first == hash }?.second
        }
        override suspend fun changeDisplayPicture(image: ByteArray?) {
            uploadFailure?.let { throw it }
            published += image?.copyOf()
            val stored = image?.let(serverTransform)?.copyOf()
            lastSyncedServerMapping = if (image != null && stored != null) {
                image.sha256Hex() to stored.sha256Hex()
            } else {
                null
            }
            incoming = IncomingDisplayPicture(stored, true)
        }
        override suspend fun adoptIncomingDisplayPicture(image: ByteArray?) {
            adopted += image?.copyOf()
        }
        override suspend fun changePersonalMessage(statusMessage: String) {
            statusFailure?.let { throw it }
            publishedStatuses += statusMessage
        }
    }

    private class FakeEscargotTransport(private val signedInEmail: String) : MsnpTransport {
        private var incoming = kotlinx.coroutines.channels.Channel<MsnpCommand>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        override suspend fun connect(host: String, port: Int, timeoutMillis: Int) {
            incoming = kotlinx.coroutines.channels.Channel(kotlinx.coroutines.channels.Channel.UNLIMITED)
        }
        override suspend fun send(command: MsnpCommand) {
            when (command.verb) {
                "VER" -> incoming.trySend(MsnpCommand("VER", command.transactionId, listOf(Msnp18Protocol.VERSION, "CVR0")))
                "CVR" -> incoming.trySend(MsnpCommand("CVR", command.transactionId, listOf("14.0.8117.0416")))
                "USR" -> if (command.parameters.getOrNull(1) == "I") {
                    incoming.trySend(MsnpCommand("USR", command.transactionId, listOf("SSO", "S", "MBI_KEY_OLD", "mock-nonce")))
                } else {
                    incoming.trySend(MsnpCommand("USR", command.transactionId, listOf("OK", signedInEmail, "1", "0")))
                }
                "ADL", "RML" -> incoming.trySend(MsnpCommand(command.verb, command.transactionId, listOf("OK")))
            }
        }
        override suspend fun receive(): MsnpCommand = incoming.receive()
        override fun setReadTimeout(timeoutMillis: Int) = Unit
        override fun close() { incoming.close() }
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        // Window entry animations run on the platform clock, outside Compose's test clock.
        android.os.SystemClock.sleep(300)
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: requireNotNull(compose.activity.getExternalFilesDir(null))
        output.mkdirs()
        try { File(output, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }
}
