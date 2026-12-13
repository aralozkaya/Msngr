package org.aralozkaya.msngr

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.aralozkaya.msngr.data.MessengerRepository
import org.aralozkaya.msngr.data.ObservedAccountMedia
import org.aralozkaya.msngr.protocol.CurrentMedia
import org.aralozkaya.msngr.protocol.MsnCurrentMedia

internal data class NowPlayingUiState(
    val accountKey: String? = null,
    val enabled: Boolean = false,
    val sourceMode: NowPlayingSourceMode? = null,
    val selectedPackages: Set<String> = emptySet(),
    val requiresSourceSetup: Boolean = false,
    val hasNotificationAccess: Boolean = false,
    val detectedMedia: CurrentMedia? = null,
    val accountMedia: CurrentMedia? = null,
    val isAccountMediaFromOtherClient: Boolean = false,
    val activeSessionPackages: Set<String> = emptySet(),
) {
    val isConfigured: Boolean get() = sourceMode != null
}

/**
 * Tracks per-session playback transitions so duplicate callbacks, metadata refreshes, and
 * brief buffering flickers do not look like fresh playback starts.
 */
internal class SessionPlaybackTracker {
    private data class TrackedSession(
        val stableCategory: MediaPlaybackCategory,
        val mediaKey: String?,
    )

    private val sessionsByKey = mutableMapOf<String, TrackedSession>()

    fun reset() {
        sessionsByKey.clear()
    }

    fun update(
        eligibleSessions: List<MediaSessionSnapshot>,
        winningSession: SelectedMediaSession?,
        treatAsBaseline: Boolean,
    ): Boolean {
        val activeKeys = eligibleSessions.mapTo(HashSet()) { it.sessionKey }
        sessionsByKey.keys.retainAll(activeKeys)

        var winningHadFreshEvent = false
        val winningKey = winningSession?.snapshot?.sessionKey

        for (snapshot in eligibleSessions) {
            val previous = sessionsByKey[snapshot.sessionKey]
            val media = NowPlayingMediaSelector.toCurrentMedia(snapshot)
            val mediaKey = media?.let(MsnCurrentMedia::encode)

            val newStableCategory = when (snapshot.playbackCategory) {
                MediaPlaybackCategory.Playing -> MediaPlaybackCategory.Playing
                MediaPlaybackCategory.Transitioning -> {
                    if (previous?.stableCategory == MediaPlaybackCategory.Playing) {
                        MediaPlaybackCategory.Playing
                    } else {
                        MediaPlaybackCategory.Transitioning
                    }
                }
                MediaPlaybackCategory.Inactive -> MediaPlaybackCategory.Inactive
            }

            val isNowActive = snapshot.playbackCategory != MediaPlaybackCategory.Inactive && mediaKey != null
            val wasActive = previous != null &&
                previous.stableCategory != MediaPlaybackCategory.Inactive &&
                previous.mediaKey != null

            val isFreshEvent = !treatAsBaseline && isNowActive && (
                previous == null ||
                    !wasActive ||
                    previous.mediaKey != mediaKey
                )

            if (snapshot.sessionKey == winningKey && isFreshEvent) {
                winningHadFreshEvent = true
            }

            sessionsByKey[snapshot.sessionKey] = TrackedSession(
                stableCategory = newStableCategory,
                mediaKey = mediaKey,
            )
        }

        return winningHadFreshEvent
    }
}

/**
 * Coordinates the opt-in "What I'm listening to?" feature with [NowPlayingSessionSource],
 * applies per-account app filters, enforces migration pause before setup is confirmed, and
 * arbitrates multi-client `<CurrentMedia>` updates through [MessengerRepository].
 */
internal class NowPlayingController internal constructor(
    private val readSettings: (AccountIdentity) -> NowPlayingSettings,
    private val writeSettings: (AccountIdentity, NowPlayingSettings) -> Unit,
    private val checkNotificationAccess: () -> Boolean,
    private val sessionSource: NowPlayingSessionSource,
    private val ownPackageName: String = "",
    private val discoverApps: (activePackages: Set<String>, savedPackages: Set<String>) -> List<DiscoverableMediaApp> = { _, _ -> emptyList() },
    private val expectsLocalMediaEcho: Boolean = true,
    private val debounceMillis: Long = 750L,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    constructor(context: Context) : this(
        readSettings = { account -> NowPlayingPrefs.read(context.applicationContext, account) },
        writeSettings = { account, settings -> NowPlayingPrefs.save(context.applicationContext, settings, account) },
        checkNotificationAccess = { NowPlayingAccess.isNotificationAccessGranted(context.applicationContext) },
        sessionSource = AndroidNowPlayingSessionSource(context.applicationContext),
        ownPackageName = context.applicationContext.packageName,
        discoverApps = { activePackages, savedPackages ->
            NowPlayingAppDiscovery.discoverApps(
                context = context.applicationContext,
                activePackages = activePackages,
                savedPackages = savedPackages,
            )
        },
        expectsLocalMediaEcho = true,
    )

    private sealed interface MediaOwnership {
        data object None : MediaOwnership
        data class Owned(val media: CurrentMedia) : MediaOwnership
        data class RemoteOwned(val media: CurrentMedia) : MediaOwnership
        data class Ambiguous(val media: CurrentMedia) : MediaOwnership
    }

    private enum class ReconcileReason {
        StartupOrAccountOrReconnect,
        SessionUpdate,
        ExplicitEnableOrConfirm,
        FilterChanged,
        ExplicitDisable,
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val publishMutex = Mutex()
    private val mutableUiState = MutableStateFlow(NowPlayingUiState())
    val uiState: StateFlow<NowPlayingUiState> = mutableUiState.asStateFlow()

    private var observedRepository: MessengerRepository? = null
    private var observationJob: Job? = null
    private var observedMediaJob: Job? = null
    private var publishJob: Job? = null

    private var activeAccount: AccountIdentity? = null
    private var monitoringActive = false
    private var isStartingMonitoring = false
    private var latestSessions: List<MediaSessionSnapshot> = emptyList()
    private val playbackTracker = SessionPlaybackTracker()

    private var ownership: MediaOwnership = MediaOwnership.None
    private var latestObservedAccountMedia: CurrentMedia? = null
    private var lastProcessedObservedSequence: Long = 0L
    private val pendingLocalEchoKeys = ArrayDeque<String>()

    private var lastPublishedKey: String? = null
    private var desiredMediaKey: String? = null
    private var desiredPublishToken: Long = 0L

    fun hasNotificationAccess(): Boolean = checkNotificationAccess()

    fun discoverMediaApps(): List<DiscoverableMediaApp> {
        val liveActive = if (checkNotificationAccess()) sessionSource.activeSessionPackages() else emptySet()
        val combinedActive = (liveActive + uiState.value.activeSessionPackages)
            .filterNot { it.equals(ownPackageName, ignoreCase = true) }
            .toSet()
        return discoverApps(combinedActive, uiState.value.selectedPackages)
    }

    fun attach(repository: MessengerRepository) {
        scope.launch {
            if (observedRepository === repository) {
                reconcile(ReconcileReason.StartupOrAccountOrReconnect)
                return@launch
            }
            observationJob?.cancel()
            observedMediaJob?.cancel()
            cancelPendingPublish()
            stopMonitoringLocked()
            observedRepository = repository
            resetAccountStateLocked(repository.signedInAccountIdentity, repository)
            observationJob = scope.launch {
                combine(
                    repository.profile.map { it.email },
                    repository.connectionIssue,
                ) { email, issue ->
                    email to issue
                }.distinctUntilChanged().collect {
                    reconcile(ReconcileReason.StartupOrAccountOrReconnect)
                }
            }
            observedMediaJob = scope.launch {
                repository.observedAccountMedia.collect { observed ->
                    handleObservedAccountMedia(observed)
                }
            }
            reconcile(ReconcileReason.StartupOrAccountOrReconnect)
        }
    }

    fun setEnabled(enabled: Boolean) {
        scope.launch {
            val account = observedRepository?.signedInAccountIdentity ?: return@launch
            val current = readSettings(account)
            writeSettings(account, current.copy(enabled = enabled))
            reconcile(if (enabled) ReconcileReason.ExplicitEnableOrConfirm else ReconcileReason.ExplicitDisable)
        }
    }

    fun confirmSourceAndEnable(
        mode: NowPlayingSourceMode,
        selectedPackages: Set<String> = emptySet(),
    ) {
        scope.launch {
            val account = observedRepository?.signedInAccountIdentity ?: return@launch
            writeSettings(
                account,
                NowPlayingSettings(
                    enabled = true,
                    sourceMode = mode,
                    selectedPackages = selectedPackages,
                ),
            )
            reconcile(ReconcileReason.ExplicitEnableOrConfirm)
        }
    }

    fun updateSourceSelection(
        mode: NowPlayingSourceMode,
        selectedPackages: Set<String> = emptySet(),
    ) {
        scope.launch {
            val account = observedRepository?.signedInAccountIdentity ?: return@launch
            val current = readSettings(account)
            writeSettings(
                account,
                current.copy(
                    sourceMode = mode,
                    selectedPackages = selectedPackages,
                ),
            )
            reconcile(ReconcileReason.FilterChanged)
        }
    }

    fun refreshState() {
        scope.launch {
            reconcile(ReconcileReason.StartupOrAccountOrReconnect)
        }
    }

    fun onNotificationAccessChanged() {
        scope.launch {
            reconcile(ReconcileReason.StartupOrAccountOrReconnect)
        }
    }

    fun close() {
        cancelPendingPublish()
        observationJob?.cancel()
        observationJob = null
        observedMediaJob?.cancel()
        observedMediaJob = null
        monitoringActive = false
        latestSessions = emptyList()
        playbackTracker.reset()
        pendingLocalEchoKeys.clear()
        lastPublishedKey = null
        ownership = MediaOwnership.None
        latestObservedAccountMedia = null
        lastProcessedObservedSequence = 0L
        sessionSource.stop()
        scope.cancel()
    }

    private fun resetAccountStateLocked(
        account: AccountIdentity?,
        repository: MessengerRepository?,
    ) {
        activeAccount = account
        ownership = MediaOwnership.None
        latestObservedAccountMedia = null
        lastProcessedObservedSequence = 0L
        pendingLocalEchoKeys.clear()
        lastPublishedKey = null
        desiredMediaKey = null
        playbackTracker.reset()
        val initialObserved = repository?.observedAccountMedia?.value
        if (account != null && initialObserved != null && initialObserved.account == account) {
            lastProcessedObservedSequence = initialObserved.sequence
            latestObservedAccountMedia = initialObserved.media
            if (initialObserved.media != null) {
                ownership = MediaOwnership.RemoteOwned(initialObserved.media)
            }
        }
    }

    private fun stopMonitoringLocked() {
        if (monitoringActive) {
            sessionSource.stop()
            monitoringActive = false
        }
        latestSessions = emptyList()
        playbackTracker.reset()
    }

    private fun cancelPendingPublish() {
        desiredPublishToken++
        publishJob?.cancel()
        publishJob = null
        desiredMediaKey = null
    }

    private fun handleObservedAccountMedia(observed: ObservedAccountMedia?) {
        if (observed == null) return
        val repo = observedRepository ?: return
        val account = activeAccount ?: repo.signedInAccountIdentity ?: return
        if (observed.account != account) return
        if (observed.sequence <= lastProcessedObservedSequence) return

        lastProcessedObservedSequence = observed.sequence
        latestObservedAccountMedia = observed.media
        val key = publishKeyFor(observed.media)

        if (pendingLocalEchoKeys.firstOrNull() == key) {
            pendingLocalEchoKeys.removeFirst()
            ownership = observed.media?.let { MediaOwnership.Owned(it) } ?: MediaOwnership.None
        } else if (observed.media != null) {
            val current = ownership
            ownership = if (current is MediaOwnership.Owned && current.media == observed.media) {
                MediaOwnership.Ambiguous(observed.media)
            } else {
                MediaOwnership.RemoteOwned(observed.media)
            }
            lastPublishedKey = null
            cancelPendingPublish()
        } else {
            lastPublishedKey = null
            cancelPendingPublish()
            ownership = MediaOwnership.None
        }

        val currentUi = mutableUiState.value
        val shownAccountMedia = accountMediaForUi(repo)
        mutableUiState.value = currentUi.copy(
            accountMedia = shownAccountMedia,
            isAccountMediaFromOtherClient = isOtherClientAccountMedia(shownAccountMedia),
        )
    }

    private fun reconcile(reason: ReconcileReason) {
        val repo = observedRepository
        val account = repo?.signedInAccountIdentity
        val connected = repo != null &&
            account != null &&
            repo.hasSignedInSession &&
            repo.connectionIssue.value == null

        if (account != activeAccount) {
            cancelPendingPublish()
            stopMonitoringLocked()
            resetAccountStateLocked(account, repo)
        }

        if (!connected) {
            cancelPendingPublish()
            pendingLocalEchoKeys.clear()
            lastPublishedKey = null
        }

        val settings = account?.let(readSettings) ?: NowPlayingSettings()
        val setupPending = settings.requiresSourceSetup
        var hasAccess = checkNotificationAccess()
        var shouldMonitor = account != null && settings.enabled && !setupPending && hasAccess
        var justStartedMonitoring = false

        if (shouldMonitor && !monitoringActive) {
            monitoringActive = true
            isStartingMonitoring = true
            val started = try {
                sessionSource.start(
                    onSessionsChanged = { sessions ->
                        if (isStartingMonitoring) {
                            latestSessions = sessions
                        } else {
                            scope.launch {
                                if (!monitoringActive) return@launch
                                latestSessions = sessions
                                reconcile(ReconcileReason.SessionUpdate)
                            }
                        }
                    },
                    onAccessLost = {
                        if (isStartingMonitoring) {
                            monitoringActive = false
                            latestSessions = emptyList()
                            playbackTracker.reset()
                        } else {
                            scope.launch {
                                stopMonitoringLocked()
                                reconcile(ReconcileReason.StartupOrAccountOrReconnect)
                            }
                        }
                    },
                )
            } finally {
                isStartingMonitoring = false
            }
            if (!started) {
                monitoringActive = false
                latestSessions = emptyList()
                playbackTracker.reset()
                hasAccess = false
                shouldMonitor = false
            } else {
                justStartedMonitoring = true
            }
        } else if (!shouldMonitor && monitoringActive) {
            stopMonitoringLocked()
        }

        val mode = settings.sourceMode
        val eligibleSessions = if (shouldMonitor && mode != null) {
            NowPlayingMediaSelector.filterEligibleSessions(
                sessions = latestSessions,
                ownPackageName = ownPackageName,
                sourceMode = mode,
                selectedPackages = settings.selectedPackages,
            )
        } else {
            emptyList()
        }
        val winningSession = if (shouldMonitor && mode != null) {
            NowPlayingMediaSelector.selectWinningSession(
                sessions = latestSessions,
                ownPackageName = ownPackageName,
                sourceMode = mode,
                selectedPackages = settings.selectedPackages,
            )
        } else {
            null
        }

        var freshPlaybackEvent = false
        if (shouldMonitor) {
            val remoteActive = ownership is MediaOwnership.RemoteOwned ||
                ownership is MediaOwnership.Ambiguous ||
                (latestObservedAccountMedia != null && ownership !is MediaOwnership.Owned)
            val treatAsBaseline = when {
                justStartedMonitoring -> remoteActive
                reason == ReconcileReason.FilterChanged -> true
                else -> false
            }
            freshPlaybackEvent = playbackTracker.update(
                eligibleSessions = eligibleSessions,
                winningSession = winningSession,
                treatAsBaseline = treatAsBaseline,
            )
        }

        val activePackages = if (shouldMonitor) {
            latestSessions.mapNotNull { snapshot ->
                snapshot.packageName.trim().takeIf {
                    it.isNotEmpty() && !it.equals(ownPackageName, ignoreCase = true)
                }
            }.toSet()
        } else {
            emptySet()
        }

        val shownAccountMedia = accountMediaForUi(repo)
        mutableUiState.value = NowPlayingUiState(
            accountKey = account?.storageKey,
            enabled = settings.enabled,
            sourceMode = settings.sourceMode,
            selectedPackages = settings.selectedPackages,
            requiresSourceSetup = setupPending,
            hasNotificationAccess = hasAccess,
            detectedMedia = winningSession?.media,
            accountMedia = shownAccountMedia,
            isAccountMediaFromOtherClient = isOtherClientAccountMedia(shownAccountMedia),
            activeSessionPackages = activePackages,
        )

        if (repo == null || account == null || !repo.hasSignedInSession || repo.connectionIssue.value != null) {
            return
        }

        // Migration pause: do not publish or clear while source setup is pending.
        if (setupPending) {
            cancelPendingPublish()
            return
        }

        if (shouldMonitor) {
            val winningMedia = winningSession?.media
            when (ownership) {
                is MediaOwnership.Owned -> {
                    val immediate = justStartedMonitoring ||
                        reason == ReconcileReason.FilterChanged ||
                        reason == ReconcileReason.ExplicitEnableOrConfirm ||
                        reason == ReconcileReason.StartupOrAccountOrReconnect
                    if (winningMedia != null) {
                        schedulePublish(repo, account, winningMedia, immediate = immediate)
                    } else {
                        schedulePublish(repo, account, null, immediate = reason == ReconcileReason.FilterChanged)
                    }
                }
                is MediaOwnership.None -> {
                    if (winningMedia != null && (
                        freshPlaybackEvent ||
                            justStartedMonitoring ||
                            reason == ReconcileReason.ExplicitEnableOrConfirm
                        )
                    ) {
                        val immediate = justStartedMonitoring || reason == ReconcileReason.ExplicitEnableOrConfirm
                        schedulePublish(repo, account, winningMedia, immediate = immediate)
                    } else {
                        cancelPendingPublish()
                    }
                }
                is MediaOwnership.RemoteOwned, is MediaOwnership.Ambiguous -> {
                    if (freshPlaybackEvent && winningMedia != null) {
                        val currentOwnerMedia = when (val own = ownership) {
                            is MediaOwnership.RemoteOwned -> own.media
                            is MediaOwnership.Ambiguous -> own.media
                            else -> null
                        }
                        if (winningMedia != currentOwnerMedia) {
                            schedulePublish(repo, account, winningMedia, immediate = false)
                        } else {
                            ownership = MediaOwnership.Ambiguous(winningMedia)
                            val updatedAccountMedia = accountMediaForUi(repo)
                            mutableUiState.value = mutableUiState.value.copy(
                                accountMedia = updatedAccountMedia,
                                isAccountMediaFromOtherClient = isOtherClientAccountMedia(updatedAccountMedia),
                            )
                        }
                    } else {
                        cancelPendingPublish()
                    }
                }
            }
        } else {
            if (ownership is MediaOwnership.Owned) {
                schedulePublish(repo, account, null, immediate = true)
            } else {
                cancelPendingPublish()
            }
        }
    }

    private fun accountMediaForUi(repo: MessengerRepository?): CurrentMedia? {
        val observed = latestObservedAccountMedia
        if (observed != null) return observed
        return when (val own = ownership) {
            is MediaOwnership.Owned -> own.media
            is MediaOwnership.RemoteOwned -> own.media
            is MediaOwnership.Ambiguous -> own.media
            MediaOwnership.None -> repo?.profile?.value?.currentMedia
        }
    }

    private fun isOtherClientAccountMedia(accountMedia: CurrentMedia?): Boolean =
        accountMedia != null &&
            (ownership is MediaOwnership.RemoteOwned || ownership is MediaOwnership.Ambiguous)

    private fun schedulePublish(
        repo: MessengerRepository,
        account: AccountIdentity,
        media: CurrentMedia?,
        immediate: Boolean,
    ) {
        val key = publishKeyFor(media)
        if (key == lastPublishedKey) {
            cancelPendingPublish()
            desiredMediaKey = key
            return
        }
        if (publishJob?.isActive == true && desiredMediaKey == key && !immediate) {
            return
        }
        publishJob?.cancel()
        val token = ++desiredPublishToken
        desiredMediaKey = key
        val capturedSeq = lastProcessedObservedSequence
        publishJob = scope.launch {
            if (!immediate && debounceMillis > 0L) {
                delay(debounceMillis)
            }
            publishMutex.withLock {
                if (observedRepository !== repo ||
                    repo.signedInAccountIdentity != account ||
                    !repo.hasSignedInSession ||
                    repo.connectionIssue.value != null ||
                    desiredPublishToken != token ||
                    desiredMediaKey != key ||
                    lastProcessedObservedSequence != capturedSeq
                ) {
                    return@withLock
                }
                try {
                    repo.updateCurrentMedia(media, account).onSuccess {
                        if (observedRepository === repo &&
                            repo.signedInAccountIdentity == account &&
                            desiredPublishToken == token &&
                            lastProcessedObservedSequence == capturedSeq
                        ) {
                            lastPublishedKey = key
                            if (expectsLocalMediaEcho) {
                                if (pendingLocalEchoKeys.size >= MAX_PENDING_ECHOES) {
                                    pendingLocalEchoKeys.removeFirst()
                                }
                                pendingLocalEchoKeys.addLast(key)
                            }
                            ownership = if (media != null) {
                                MediaOwnership.Owned(media)
                            } else {
                                MediaOwnership.None
                            }
                            val updatedAccountMedia = accountMediaForUi(repo)
                            mutableUiState.value = mutableUiState.value.copy(
                                accountMedia = updatedAccountMedia,
                                isAccountMediaFromOtherClient = isOtherClientAccountMedia(updatedAccountMedia),
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                }
            }
        }
    }

    private fun publishKeyFor(media: CurrentMedia?): String =
        if (media == null) CLEAR_KEY else MsnCurrentMedia.encode(media)

    private companion object {
        const val CLEAR_KEY = "<none>"
        const val MAX_PENDING_ECHOES = 4
    }
}

internal val Context.nowPlayingController: NowPlayingController
    get() = (applicationContext as MsngrApplication).nowPlayingController
