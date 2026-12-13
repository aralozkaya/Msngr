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
import org.aralozkaya.msngr.data.ObservedMediaSource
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
 * Tracks per-session playback transitions so duplicate callbacks, metadata refreshes,
 * buffering metadata before playback starts, and recreated session tokens for an already-playing
 * track do not look like fresh playback starts.
 */
internal class SessionPlaybackTracker {
    private data class TrackedSession(
        val wasPlaying: Boolean,
        val lastPlayingMediaKey: String?,
    )

    private val sessionsByKey = mutableMapOf<String, TrackedSession>()
    private var previousPlayingKeysByPackage: Map<String, Set<String>> = emptyMap()

    fun reset() {
        sessionsByKey.clear()
        previousPlayingKeysByPackage = emptyMap()
    }

    fun update(
        eligibleSessions: List<MediaSessionSnapshot>,
        winningSession: SelectedMediaSession?,
        treatAsBaseline: Boolean,
    ): Boolean {
        val activeKeys = eligibleSessions.mapTo(HashSet()) { it.sessionKey }
        sessionsByKey.keys.retainAll(activeKeys)

        var winningHadFreshPlaybackStart = false
        val winningKey = winningSession?.snapshot?.sessionKey
        val currentPlayingByPackage = mutableMapOf<String, MutableSet<String>>()

        for (snapshot in eligibleSessions) {
            val previous = sessionsByKey[snapshot.sessionKey]
            val media = NowPlayingMediaSelector.toCurrentMedia(snapshot)
            val mediaKey = media?.let(MsnCurrentMedia::encode)

            val isPlaying = snapshot.playbackCategory == MediaPlaybackCategory.Playing && mediaKey != null
            val isTransitioning = snapshot.playbackCategory == MediaPlaybackCategory.Transitioning

            val newWasPlaying = when {
                isPlaying -> true
                isTransitioning -> previous?.wasPlaying == true
                else -> false
            }
            val newLastPlayingMediaKey = when {
                isPlaying -> mediaKey
                isTransitioning -> previous?.lastPlayingMediaKey
                else -> null
            }

            if (newWasPlaying && newLastPlayingMediaKey != null) {
                currentPlayingByPackage
                    .getOrPut(snapshot.packageName) { mutableSetOf() }
                    .add(newLastPlayingMediaKey)
            }

            val isFreshPlaybackStart = !treatAsBaseline && isPlaying && (
                if (previous != null) {
                    !previous.wasPlaying || previous.lastPlayingMediaKey != mediaKey
                } else {
                    mediaKey !in previousPlayingKeysByPackage[snapshot.packageName].orEmpty()
                }
            )

            if (snapshot.sessionKey == winningKey && isFreshPlaybackStart) {
                winningHadFreshPlaybackStart = true
            }

            sessionsByKey[snapshot.sessionKey] = TrackedSession(
                wasPlaying = newWasPlaying,
                lastPlayingMediaKey = newLastPlayingMediaKey,
            )
        }

        previousPlayingKeysByPackage = currentPlayingByPackage
        return winningHadFreshPlaybackStart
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

    private data class PendingLocalEcho(
        val key: String,
        val expectedSequence: Long,
        val isClear: Boolean,
    )

    private var ownership: MediaOwnership = MediaOwnership.None
    private var hasObservedAccountMedia: Boolean = false
    private var latestObservedAccountMedia: CurrentMedia? = null
    private var lastProcessedObservedSequence: Long = 0L
    private val pendingLocalEchoes = ArrayDeque<PendingLocalEcho>()

    private var lastPublishedKey: String? = null
    private var desiredMediaKey: String? = null
    private var desiredPublishToken: Long = 0L
    private var pendingOfflineMediaKey: String? = null
    private var pendingOfflineSessionKey: String? = null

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
        pendingOfflineMediaKey = null
        pendingOfflineSessionKey = null
        playbackTracker.reset()
        pendingLocalEchoes.clear()
        lastPublishedKey = null
        ownership = MediaOwnership.None
        hasObservedAccountMedia = false
        latestObservedAccountMedia = null
        lastProcessedObservedSequence = 0L
        pendingOfflineMediaKey = null
        pendingOfflineSessionKey = null
        sessionSource.stop()
        scope.cancel()
    }

    private fun resetAccountStateLocked(
        account: AccountIdentity?,
        repository: MessengerRepository?,
    ) {
        activeAccount = account
        ownership = MediaOwnership.None
        hasObservedAccountMedia = false
        latestObservedAccountMedia = null
        lastProcessedObservedSequence = repository?.currentObservedMediaSequence ?: 0L
        pendingLocalEchoes.clear()
        lastPublishedKey = null
        desiredMediaKey = null
        pendingOfflineMediaKey = null
        pendingOfflineSessionKey = null
        playbackTracker.reset()
        val initialObserved = repository?.observedAccountMedia?.value
        if (account != null && initialObserved != null && initialObserved.account == account) {
            lastProcessedObservedSequence = initialObserved.sequence
            hasObservedAccountMedia = true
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
        pendingOfflineMediaKey = null
        pendingOfflineSessionKey = null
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
        hasObservedAccountMedia = true
        latestObservedAccountMedia = observed.media
        val key = publishKeyFor(observed.media)
        val expectedEcho = pendingLocalEchoes.firstOrNull()
        val matchesEcho = expectedEcho != null &&
            expectedEcho.key == key &&
            expectedEcho.expectedSequence == observed.sequence &&
            (
                (!expectedEcho.isClear && ownership is MediaOwnership.Owned) ||
                    (expectedEcho.isClear && ownership is MediaOwnership.None)
                )

        if (observed.source == ObservedMediaSource.SignInSnapshot) {
            pendingLocalEchoes.clear()
            lastPublishedKey = null
            cancelPendingPublish()
            if (observed.media != null) {
                pendingOfflineMediaKey = null
                pendingOfflineSessionKey = null
                ownership = MediaOwnership.RemoteOwned(observed.media)
            } else {
                // An empty sign-in snapshot invalidates prior ownership while keeping offline playback intent.
                ownership = MediaOwnership.None
            }
        } else if (matchesEcho) {
            pendingLocalEchoes.removeFirst()
            ownership = observed.media?.let { MediaOwnership.Owned(it) } ?: MediaOwnership.None
        } else if (observed.media != null) {
            pendingLocalEchoes.clear()
            pendingOfflineMediaKey = null
            pendingOfflineSessionKey = null
            val current = ownership
            ownership = if (current is MediaOwnership.Owned && current.media == observed.media) {
                MediaOwnership.Ambiguous(observed.media)
            } else {
                MediaOwnership.RemoteOwned(observed.media)
            }
            lastPublishedKey = null
            cancelPendingPublish()
        } else {
            pendingLocalEchoes.clear()
            pendingOfflineMediaKey = null
            pendingOfflineSessionKey = null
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
        } else if (repo != null && account != null) {
            val latestObserved = repo.observedAccountMedia.value
            if (latestObserved != null &&
                latestObserved.account == account &&
                latestObserved.sequence > lastProcessedObservedSequence
            ) {
                handleObservedAccountMedia(latestObserved)
            }
        }

        if (!connected) {
            cancelPendingPublish()
            pendingLocalEchoes.clear()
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
            if (shouldMonitor && !setupPending) {
                val winningKey = winningSession?.media?.let(::publishKeyFor)
                val ownedKey = (ownership as? MediaOwnership.Owned)?.media?.let(::publishKeyFor)
                val keepUntitledTransition = winningKey == null &&
                    shouldKeepUntitledOfflineTransition(eligibleSessions)
                when {
                    winningKey != null && (freshPlaybackEvent || (ownedKey != null && ownedKey == winningKey)) -> {
                        pendingOfflineMediaKey = winningKey
                        pendingOfflineSessionKey = winningSession.snapshot.sessionKey
                    }
                    winningKey != null &&
                        pendingOfflineMediaKey == winningKey &&
                        (
                            winningSession.snapshot.sessionKey == pendingOfflineSessionKey ||
                                winningSession.snapshot.playbackCategory == MediaPlaybackCategory.Playing
                        ) -> {
                        pendingOfflineSessionKey = winningSession.snapshot.sessionKey
                    }
                    keepUntitledTransition -> Unit
                    else -> {
                        pendingOfflineMediaKey = null
                        pendingOfflineSessionKey = null
                    }
                }
            }
            return
        }

        // Migration pause: do not publish or clear while source setup is pending.
        if (setupPending) {
            pendingOfflineMediaKey = null
            pendingOfflineSessionKey = null
            cancelPendingPublish()
            return
        }

        if (shouldMonitor) {
            val winningMedia = winningSession?.media
            when (ownership) {
                is MediaOwnership.Owned -> {
                    pendingOfflineMediaKey = null
                    pendingOfflineSessionKey = null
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
                    if (winningMedia != null) {
                        val winningKey = publishKeyFor(winningMedia)
                        val hasOfflinePending = pendingOfflineMediaKey == winningKey &&
                            latestObservedAccountMedia == null
                        val canPublishNew = freshPlaybackEvent ||
                            justStartedMonitoring ||
                            reason == ReconcileReason.ExplicitEnableOrConfirm ||
                            (reason == ReconcileReason.FilterChanged && latestObservedAccountMedia == null) ||
                            hasOfflinePending
                        val keepPending = publishJob?.isActive == true &&
                            desiredMediaKey == winningKey
                        if (canPublishNew) {
                            pendingOfflineMediaKey = null
                            pendingOfflineSessionKey = null
                            val immediate = justStartedMonitoring ||
                                reason == ReconcileReason.ExplicitEnableOrConfirm ||
                                reason == ReconcileReason.FilterChanged ||
                                hasOfflinePending
                            schedulePublish(repo, account, winningMedia, immediate = immediate)
                        } else if (!keepPending) {
                            cancelPendingPublish()
                        }
                    } else {
                        if (!shouldKeepUntitledOfflineTransition(eligibleSessions) || latestObservedAccountMedia != null) {
                            pendingOfflineMediaKey = null
                            pendingOfflineSessionKey = null
                        }
                        cancelPendingPublish()
                    }
                }
                is MediaOwnership.RemoteOwned, is MediaOwnership.Ambiguous -> {
                    pendingOfflineMediaKey = null
                    pendingOfflineSessionKey = null
                    val currentOwnerMedia = when (val own = ownership) {
                        is MediaOwnership.RemoteOwned -> own.media
                        is MediaOwnership.Ambiguous -> own.media
                        else -> null
                    }
                    if (winningMedia != null) {
                        val keepPending = publishJob?.isActive == true &&
                            desiredMediaKey == publishKeyFor(winningMedia)
                        if (freshPlaybackEvent) {
                            if (winningMedia != currentOwnerMedia) {
                                schedulePublish(repo, account, winningMedia, immediate = false)
                            } else {
                                cancelPendingPublish()
                                ownership = MediaOwnership.Ambiguous(winningMedia)
                                val updatedAccountMedia = accountMediaForUi(repo)
                                mutableUiState.value = mutableUiState.value.copy(
                                    accountMedia = updatedAccountMedia,
                                    isAccountMediaFromOtherClient = isOtherClientAccountMedia(updatedAccountMedia),
                                )
                            }
                        } else if (!keepPending) {
                            cancelPendingPublish()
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

    private fun shouldKeepUntitledOfflineTransition(eligibleSessions: List<MediaSessionSnapshot>): Boolean =
        pendingOfflineMediaKey != null &&
            pendingOfflineSessionKey != null &&
            eligibleSessions.any {
                it.sessionKey == pendingOfflineSessionKey &&
                    it.playbackCategory == MediaPlaybackCategory.Transitioning
            }

    private fun accountMediaForUi(repo: MessengerRepository?): CurrentMedia? =
        when (val own = ownership) {
            is MediaOwnership.Owned -> own.media
            is MediaOwnership.RemoteOwned -> own.media
            is MediaOwnership.Ambiguous -> own.media
            MediaOwnership.None -> if (hasObservedAccountMedia) latestObservedAccountMedia else repo?.profile?.value?.currentMedia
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
                val expectedPrev = if (media == null) {
                    (ownership as? MediaOwnership.Owned)?.media ?: return@withLock
                } else {
                    null
                }
                try {
                    repo.updateCurrentMedia(
                        media = media,
                        account = account,
                        expectedObservedSequence = capturedSeq,
                        expectedPreviousMedia = expectedPrev,
                        requireExpectedPrevious = media == null,
                    ).onSuccess {
                        if (observedRepository === repo &&
                            repo.signedInAccountIdentity == account &&
                            desiredPublishToken == token &&
                            lastProcessedObservedSequence == capturedSeq
                        ) {
                            lastPublishedKey = key
                            hasObservedAccountMedia = true
                            latestObservedAccountMedia = media
                            pendingOfflineMediaKey = null
                            pendingOfflineSessionKey = null
                            if (expectsLocalMediaEcho) {
                                if (pendingLocalEchoes.size >= MAX_PENDING_ECHOES) {
                                    pendingLocalEchoes.removeFirst()
                                }
                                val nextSeq = (pendingLocalEchoes.lastOrNull()?.expectedSequence ?: capturedSeq) + 1L
                                pendingLocalEchoes.addLast(
                                    PendingLocalEcho(
                                        key = key,
                                        expectedSequence = nextSeq,
                                        isClear = media == null,
                                    ),
                                )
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
