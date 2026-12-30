package org.aralozkaya.msngr

import android.app.Application
import android.content.Context
import org.aralozkaya.msngr.data.ConversationDraftStore
import org.aralozkaya.msngr.data.ConversationHistoryStore
import org.aralozkaya.msngr.data.ConversationStyleStore
import org.aralozkaya.msngr.data.DismissedRequestStore
import org.aralozkaya.msngr.data.FileContactDisplayPictureCache
import org.aralozkaya.msngr.data.FileConversationHistoryStore
import org.aralozkaya.msngr.data.InMemoryConversationHistoryStore
import org.aralozkaya.msngr.data.LiveMsnp18Client
import org.aralozkaya.msngr.data.MessageRequestStore
import org.aralozkaya.msngr.data.MessengerRepository
import org.aralozkaya.msngr.data.MockMsnp18Client
import org.aralozkaya.msngr.data.MsnpClient
import org.aralozkaya.msngr.data.persistentConversationDraftStore
import org.aralozkaya.msngr.data.persistentConversationStyleStore
import org.aralozkaya.msngr.data.persistentDismissedRequestStore
import org.aralozkaya.msngr.data.persistentMessageRequestStore
import org.aralozkaya.msngr.notifications.AppVisibilityTracker
import org.aralozkaya.msngr.notifications.BackgroundConnectionController
import org.aralozkaya.msngr.notifications.InAppNotificationController
import org.aralozkaya.msngr.notifications.MsngrNotificationManager
import org.aralozkaya.msngr.notifications.NotificationChannels
import org.aralozkaya.msngr.notifications.RealtimeNotificationBridge
import org.aralozkaya.msngr.notifications.SharingNotificationController
import java.io.File

class MsngrApplication : Application() {
    internal val receivedTransferStorage by lazy { ReceivedTransferStorage(this) }
    private val transferAutomation by lazy {
        TransferAutomation(
            settings = { account -> TransferPrefs.read(this, account) },
            saveFile = { account, transfer -> receivedTransferStorage.saveFile(account, transfer) },
            savePhoto = { account, share, photo -> receivedTransferStorage.savePhoto(account, share, photo) },
        )
    }
    internal val emotionSoundStore by lazy { org.aralozkaya.msngr.data.EmotionSoundStore(File(noBackupFilesDir, "emotion_sounds")) }
    internal val winkStore by lazy {
        org.aralozkaya.msngr.data.WinkStore(File(noBackupFilesDir, "winks")) {
            val catalog = org.json.JSONArray(assets.open("winks/catalog.json").bufferedReader().use { it.readText() })
            (0 until catalog.length()).map { index ->
                val item = catalog.getJSONObject(index)
                val bytes = assets.open("winks/" + item.getString("file")).use { it.readBytes() }
                val metadata = org.aralozkaya.msngr.protocol.MsnDisplayPicture.create("msngr", bytes, 8)
                    .copy(extraAttributes = mapOf("stamp" to item.getString("stamp")))
                org.aralozkaya.msngr.protocol.WinkReference(metadata, item.getString("name")) to bytes
            }
        }
    }
    internal val displayPictureSync by lazy { DisplayPictureSync(this) }
    internal val nowPlayingController by lazy { NowPlayingController(this) }
    internal val dismissedRequestStore by lazy { persistentDismissedRequestStore(this) }
    val updateManager by lazy { org.aralozkaya.msngr.updates.UpdateManager(this) }
    internal val visibilityTracker: AppVisibilityTracker = AppVisibilityTracker { isForeground ->
        if (isForeground) {
            notificationManager.dismissContactSignedInNotifications()
            nowPlayingController.refreshState()
        } else {
            inAppNotifications.dismiss()
        }
        container.currentRepository?.let { repository ->
            repository.setAppInForeground(isForeground)
            displayPictureSync.setForeground(isForeground)
            if (isForeground && SessionPrefs.canOpenAuthenticatedScreens(this)) displayPictureSync.requestRefresh(repository)
        }
    }
    internal val notificationManager by lazy { MsngrNotificationManager(this) { visibilityTracker.isForeground } }
    internal val inAppNotifications by lazy { InAppNotificationController(this, visibilityTracker) }
    internal val sharingNotifications by lazy { SharingNotificationController(this) }
    private val realtimeNotificationBridge by lazy {
        RealtimeNotificationBridge(visibilityTracker, notificationManager, inAppNotifications = inAppNotifications)
    }
    private val networkMonitor by lazy { NetworkMonitor(this) }

    val container: AppContainer by lazy {
        val contactPictures = FileContactDisplayPictureCache(File(filesDir, "contact_display_pictures"))
        AppContainer(
            clientFactory = { useMockServer ->
                if (useMockServer) {
                    MockMsnp18Client(photoCacheDirectory = File(cacheDir, "mock-photos"))
                } else {
                    LiveMsnp18Client(
                        winkStore = winkStore,
                        fileTransferDirectory = File(noBackupFilesDir, "file_transfers"),
                        endpointName = { deviceEndpointName(this) },
                        localEndpointStore = FileLocalEndpointStore(File(noBackupFilesDir, "msnp_session_endpoints")),
                        contactDisplayPictureCache = contactPictures,
                        categoryMembershipOverlayStore = CategoryPrefs.overlayStore(this),
                        useRoamingProfile = { account ->
                            DisplayPictureSyncPrefs.usesSamePictureAndStatusEverywhere(this, account)
                        },
                        savedLocalDisplayPicture = { account ->
                            OwnDisplayPictureStore.read(this, account)
                        },
                        signInSiblingPresenceWaitMillis = 1_500L,
                    )
                }
            },
            onRepositoryCreated = { repository ->
                transferAutomation.attach(repository)
                realtimeNotificationBridge.attach(repository)
                sharingNotifications.attach(repository)
                displayPictureSync.attach(repository)
                nowPlayingController.attach(repository)
                displayPictureSync.setForeground(visibilityTracker.isForeground)
                repository.setAppInForeground(visibilityTracker.isForeground)
            },
            awaitNetworkAccess = networkMonitor::awaitInternetAccess,
            conversationHistoryStore = FileConversationHistoryStore(
                directory = File(noBackupFilesDir, "conversation_history"),
                legacyFile = File(noBackupFilesDir, "conversation_history.bin"),
            ),
            messengerPlusEnabled = { MessengerPlusPrefs.isEnabled(this) },
            conversationDraftStore = persistentConversationDraftStore(this),
            conversationStyleStore = persistentConversationStyleStore(this),
            messageRequestStore = persistentMessageRequestStore(this),
            dismissedRequestStore = dismissedRequestStore,
            onConversationRead = { contactId ->
                notificationManager.dismissConversation(contactId)
                inAppNotifications.dismissConversation(contactId)
            },
            onRemoteSignOut = { account ->
                SessionPrefs.recordRemoteSignOut(this, account) {
                    sharingNotifications.dismissAll()
                    BackgroundConnectionController.stop(this)
                    AppShortcuts.clearRecentChats(this)
                }
            },
            signOutOtherSessionsOnSignIn = { account ->
                SessionPrefs.signsOutOtherSessionsOnSignIn(this, account)
            },
            onOwnPresenceChanged = { account, presence ->
                SessionPrefs.savePresence(this, presence, account)
            },
            onReconnected = { repository, account, serverProfile ->
                restoreSignedInProfile(
                    repository = repository,
                    serverProfile = serverProfile,
                    presence = repository.profile.value.presence,
                    account = account,
                )
            },
        )
    }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(visibilityTracker)
        NotificationChannels.createAll(this)
        updateManager.initialize(this)
        AppShortcuts.refresh(this)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        NotificationChannels.createAll(this)
        AppShortcuts.refresh(this)
    }
}

class AppContainer(
    private val clientFactory: (useMockServer: Boolean) -> MsnpClient = { useMockServer ->
        if (useMockServer) MockMsnp18Client() else LiveMsnp18Client()
    },
    private val onRepositoryCreated: (MessengerRepository) -> Unit = {},
    private val awaitNetworkAccess: suspend () -> Unit = {},
    private val conversationHistoryStore: ConversationHistoryStore =
        InMemoryConversationHistoryStore(),
    private val messengerPlusEnabled: () -> Boolean = { true },
    private val conversationDraftStore: ConversationDraftStore = ConversationDraftStore(),
    private val onConversationRead: (String) -> Unit = {},
    private val onRemoteSignOut: (AccountIdentity) -> Unit = {},
    private val signOutOtherSessionsOnSignIn: (AccountIdentity) -> Boolean = { false },
    private val conversationStyleStore: ConversationStyleStore = ConversationStyleStore(),
    private val messageRequestStore: MessageRequestStore = MessageRequestStore(),
    private val dismissedRequestStore: DismissedRequestStore = DismissedRequestStore(),
    private val onOwnPresenceChanged: (AccountIdentity, org.aralozkaya.msngr.enums.Presence) -> Unit = { _, _ -> },
    private val onReconnected: suspend (MessengerRepository, AccountIdentity, UserProfileSnapshot) -> Unit = { _, _, _ -> },
) {
    private var repository: MessengerRepository? = null
    private var repositoryUsesMockServer: Boolean? = null

    @Synchronized
    fun repositoryFor(useMockServer: Boolean): MessengerRepository {
        val current = repository
        if (current != null && repositoryUsesMockServer == useMockServer) return current

        current?.retire()
        return MessengerRepository(
            client = clientFactory(useMockServer),
            awaitNetworkAccess = awaitNetworkAccess,
            historyStore = conversationHistoryStore,
            draftStore = conversationDraftStore,
            styleStore = conversationStyleStore,
            messageRequestStore = messageRequestStore,
            dismissedRequestStore = dismissedRequestStore,
            messengerPlusEnabled = messengerPlusEnabled,
            onConversationRead = onConversationRead,
            useMockServer = useMockServer,
            onRemoteSignOut = onRemoteSignOut,
            signOutOtherSessionsOnSignIn = signOutOtherSessionsOnSignIn,
            onOwnPresenceChanged = onOwnPresenceChanged,
            onReconnected = onReconnected,
        ).also {
            repository = it
            repositoryUsesMockServer = useMockServer
            onRepositoryCreated(it)
        }
    }

    @Synchronized
    internal fun repositoryForRestore(useMockServer: Boolean): MessengerRepository? {
        val current = repository
        if (current != null && repositoryUsesMockServer != useMockServer && !current.retireIfIdle()) return null
        return repositoryFor(useMockServer)
    }

    internal val currentRepository: MessengerRepository?
        @Synchronized get() = repository

    val messengerRepository: MessengerRepository
        @Synchronized get() = checkNotNull(repository) {
            "The MSNP backend must be selected by a successful login first."
        }
}

val Context.appContainer: AppContainer
    get() = (applicationContext as MsngrApplication).container

internal val Context.currentMessengerRepository: MessengerRepository?
    get() = (applicationContext as? MsngrApplication)?.container?.currentRepository
