package org.aralozkaya.msngr

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import org.aralozkaya.msngr.protocol.CurrentMedia
import org.aralozkaya.msngr.protocol.MsnCurrentMedia

internal enum class MediaPlaybackCategory {
    Playing,
    Transitioning,
    Inactive,
}

internal data class MediaSessionSnapshot(
    val packageName: String,
    val playbackCategory: MediaPlaybackCategory,
    val title: String?,
    val artist: String?,
    val album: String?,
    val sessionKey: String = packageName,
)

internal data class SelectedMediaSession(
    val snapshot: MediaSessionSnapshot,
    val media: CurrentMedia,
)

internal data class DiscoverableMediaApp(
    val packageName: String,
    val label: String,
    val isActiveSession: Boolean = false,
    val isInstalled: Boolean = true,
)

/** Pure selection rules for picking the active track across system media sessions. */
internal object NowPlayingMediaSelector {
    fun filterEligibleSessions(
        sessions: List<MediaSessionSnapshot>,
        ownPackageName: String,
        sourceMode: NowPlayingSourceMode = NowPlayingSourceMode.AllApps,
        selectedPackages: Set<String> = emptySet(),
    ): List<MediaSessionSnapshot> {
        val nonSelf = sessions.filterNot { it.packageName.equals(ownPackageName, ignoreCase = true) }
        return when (sourceMode) {
            NowPlayingSourceMode.AllApps -> nonSelf
            NowPlayingSourceMode.SelectedAppsOnly -> {
                if (selectedPackages.isEmpty()) return emptyList()
                val allowed = selectedPackages.mapTo(HashSet()) { it.trim() }
                nonSelf.filter { it.packageName in allowed }
            }
        }
    }

    fun selectWinningSession(
        sessions: List<MediaSessionSnapshot>,
        ownPackageName: String,
        sourceMode: NowPlayingSourceMode = NowPlayingSourceMode.AllApps,
        selectedPackages: Set<String> = emptySet(),
    ): SelectedMediaSession? {
        val eligible = filterEligibleSessions(sessions, ownPackageName, sourceMode, selectedPackages)
        val playing = eligible
            .asSequence()
            .filter { it.playbackCategory == MediaPlaybackCategory.Playing }
            .mapNotNull { snapshot -> toCurrentMedia(snapshot)?.let { SelectedMediaSession(snapshot, it) } }
            .firstOrNull()
        if (playing != null) return playing
        return eligible
            .asSequence()
            .filter { it.playbackCategory == MediaPlaybackCategory.Transitioning }
            .mapNotNull { snapshot -> toCurrentMedia(snapshot)?.let { SelectedMediaSession(snapshot, it) } }
            .firstOrNull()
    }

    fun selectCurrentMedia(
        sessions: List<MediaSessionSnapshot>,
        ownPackageName: String,
        sourceMode: NowPlayingSourceMode = NowPlayingSourceMode.AllApps,
        selectedPackages: Set<String> = emptySet(),
    ): CurrentMedia? = selectWinningSession(sessions, ownPackageName, sourceMode, selectedPackages)?.media

    fun classifyPlaybackState(state: Int?): MediaPlaybackCategory = when (state) {
        PlaybackState.STATE_PLAYING -> MediaPlaybackCategory.Playing
        PlaybackState.STATE_BUFFERING,
        PlaybackState.STATE_CONNECTING,
        PlaybackState.STATE_SKIPPING_TO_NEXT,
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
        PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM,
        PlaybackState.STATE_FAST_FORWARDING,
        PlaybackState.STATE_REWINDING -> MediaPlaybackCategory.Transitioning
        else -> MediaPlaybackCategory.Inactive
    }

    fun toCurrentMedia(snapshot: MediaSessionSnapshot): CurrentMedia? {
        val title = snapshot.title?.trim().orEmpty()
        if (title.isEmpty()) return null
        return MsnCurrentMedia.music(
            title = title,
            artist = snapshot.artist.orEmpty(),
            album = snapshot.album.orEmpty(),
        )
    }
}

/**
 * Discovers Android media apps from targeted package visibility queries, active media sessions,
 * and previously saved selections.
 */
internal object NowPlayingAppDiscovery {
    private const val ACTION_MEDIA_BROWSER_SERVICE = "android.media.browse.MediaBrowserService"
    private const val ACTION_MEDIA3_SESSION_SERVICE = "androidx.media3.session.MediaSessionService"
    private const val ACTION_MEDIA3_LIBRARY_SERVICE = "androidx.media3.session.MediaLibraryService"

    fun discoverApps(
        context: Context,
        activePackages: Set<String> = emptySet(),
        savedPackages: Set<String> = emptySet(),
    ): List<DiscoverableMediaApp> {
        val pm = context.packageManager
        val discovered = linkedMapOf<String, DiscoverableMediaApp>()

        fun record(packageName: String?, resolvedLabel: CharSequence?, installed: Boolean) {
            val pkg = packageName?.trim().orEmpty()
            if (pkg.isEmpty() || pkg.equals(context.packageName, ignoreCase = true)) return
            val label = resolvedLabel?.toString()?.trim()?.takeIf(String::isNotEmpty)
                ?: resolveLabel(pm, pkg)
                ?: pkg
            val existing = discovered[pkg]
            if (existing == null) {
                discovered[pkg] = DiscoverableMediaApp(
                    packageName = pkg,
                    label = label,
                    isActiveSession = pkg in activePackages,
                    isInstalled = installed,
                )
            } else {
                val updatedLabel = if (existing.label == existing.packageName && label != pkg) label else existing.label
                discovered[pkg] = existing.copy(
                    label = updatedLabel,
                    isInstalled = existing.isInstalled || installed,
                    isActiveSession = existing.isActiveSession || pkg in activePackages,
                )
            }
        }

        val serviceActions = listOf(
            ACTION_MEDIA_BROWSER_SERVICE,
            ACTION_MEDIA3_SESSION_SERVICE,
            ACTION_MEDIA3_LIBRARY_SERVICE,
        )
        serviceActions.forEach { action ->
            queryServices(pm, Intent(action)).forEach { info ->
                val svc = info.serviceInfo
                record(svc?.packageName, info.loadLabel(pm), installed = true)
            }
        }

        queryReceivers(pm, Intent(Intent.ACTION_MEDIA_BUTTON)).forEach { info ->
            val receiver = info.activityInfo
            record(receiver?.packageName, info.loadLabel(pm), installed = true)
        }

        val activityIntents = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC),
            Intent(Intent.ACTION_VIEW).setType("audio/*"),
            Intent(Intent.ACTION_VIEW).setType("video/*"),
        )
        activityIntents.forEach { intent ->
            queryActivities(pm, intent).forEach { info ->
                val act = info.activityInfo
                record(act?.packageName, info.loadLabel(pm), installed = true)
            }
        }

        val installedList = discovered.values.toList()
        val extraPackages = (activePackages + savedPackages).distinct()
        val extras = extraPackages.mapNotNull { rawPkg ->
            val pkg = rawPkg.trim()
            if (pkg.isEmpty() || pkg.equals(context.packageName, ignoreCase = true) || pkg in discovered) {
                return@mapNotNull null
            }
            val appLabel = resolveLabel(pm, pkg)
            DiscoverableMediaApp(
                packageName = pkg,
                label = appLabel ?: pkg,
                isActiveSession = pkg in activePackages,
                isInstalled = appLabel != null,
            )
        }

        return mergeDiscoveredApps(
            installedApps = installedList + extras,
            activePackages = activePackages,
            savedPackages = savedPackages,
            ownPackageName = context.packageName,
        )
    }

    fun mergeDiscoveredApps(
        installedApps: List<DiscoverableMediaApp>,
        activePackages: Set<String>,
        savedPackages: Set<String>,
        ownPackageName: String,
    ): List<DiscoverableMediaApp> {
        val merged = linkedMapOf<String, DiscoverableMediaApp>()
        val normalizedActive = activePackages.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()
        val normalizedSaved = savedPackages.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()

        fun upsert(candidate: DiscoverableMediaApp) {
            val pkg = candidate.packageName.trim()
            if (pkg.isEmpty() || pkg.equals(ownPackageName, ignoreCase = true)) return
            val isActive = candidate.isActiveSession || pkg in normalizedActive
            val existing = merged[pkg]
            if (existing == null) {
                merged[pkg] = candidate.copy(
                    packageName = pkg,
                    label = candidate.label.trim().ifEmpty { pkg },
                    isActiveSession = isActive,
                )
            } else {
                val chosenLabel = if (existing.label == existing.packageName && candidate.label.isNotBlank()) {
                    candidate.label.trim()
                } else {
                    existing.label
                }
                merged[pkg] = existing.copy(
                    label = chosenLabel,
                    isActiveSession = existing.isActiveSession || isActive,
                    isInstalled = existing.isInstalled || candidate.isInstalled,
                )
            }
        }

        installedApps.forEach(::upsert)
        normalizedActive.forEach { pkg ->
            if (pkg !in merged) {
                upsert(DiscoverableMediaApp(packageName = pkg, label = pkg, isActiveSession = true, isInstalled = true))
            }
        }
        normalizedSaved.forEach { pkg ->
            if (pkg !in merged) {
                upsert(DiscoverableMediaApp(packageName = pkg, label = pkg, isActiveSession = pkg in normalizedActive, isInstalled = false))
            }
        }

        return merged.values.sortedWith(
            compareByDescending<DiscoverableMediaApp> { it.isActiveSession }
                .thenBy { it.label.lowercase() }
                .thenBy { it.packageName.lowercase() },
        )
    }

    private fun resolveLabel(pm: PackageManager, packageName: String): String? = runCatching {
        val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(packageName, 0)
        }
        pm.getApplicationLabel(appInfo).toString().trim().takeIf(String::isNotEmpty)
    }.getOrNull()

    private fun queryServices(pm: PackageManager, intent: Intent): List<ResolveInfo> = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(intent, 0)
        }
    }.getOrDefault(emptyList())

    private fun queryReceivers(pm: PackageManager, intent: Intent): List<ResolveInfo> = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryBroadcastReceivers(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryBroadcastReceivers(intent, 0)
        }
    }.getOrDefault(emptyList())

    private fun queryActivities(pm: PackageManager, intent: Intent): List<ResolveInfo> = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
    }.getOrDefault(emptyList())
}

/** Checks Notification access and creates system settings intents for enabling [NowPlayingListenerService]. */
internal object NowPlayingAccess {
    private const val ENABLED_NOTIFICATION_LISTENERS = "enabled_notification_listeners"

    fun listenerComponent(context: Context): ComponentName =
        ComponentName(context, NowPlayingListenerService::class.java)

    fun isNotificationAccessGranted(context: Context): Boolean {
        val component = listenerComponent(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val manager = context.getSystemService(NotificationManager::class.java)
            return manager?.isNotificationListenerAccessGranted(component) == true
        }
        val flat = Settings.Secure.getString(context.contentResolver, ENABLED_NOTIFICATION_LISTENERS)
            ?: return false
        return flat.split(':').any { entry ->
            val candidate = ComponentName.unflattenFromString(entry)
            candidate == component
        }
    }

    fun createNotificationAccessIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val detailIntent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                listenerComponent(context).flattenToString(),
            )
            if (detailIntent.resolveActivity(context.packageManager) != null) {
                return detailIntent
            }
        }
        return Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
    }

    fun createAppDetailsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )
}

internal interface NowPlayingSessionSource {
    fun start(
        onSessionsChanged: (List<MediaSessionSnapshot>) -> Unit,
        onAccessLost: () -> Unit,
    ): Boolean

    fun stop()

    fun activeSessionPackages(): Set<String> = emptySet()
}

/**
 * Observes active system [MediaController] instances via [MediaSessionManager].
 * Uses [NowPlayingListenerService] strictly as the authorization component for media session access.
 */
internal class AndroidNowPlayingSessionSource(
    private val context: Context,
) : NowPlayingSessionSource {
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaSessionManager: MediaSessionManager? = null
    private var activeSessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var currentOnSessionsChanged: ((List<MediaSessionSnapshot>) -> Unit)? = null
    private var currentOnAccessLost: (() -> Unit)? = null
    private val callbacksByToken =
        LinkedHashMap<MediaSession.Token, Pair<MediaController, MediaController.Callback>>()
    private val tokenIds = HashMap<MediaSession.Token, Long>()
    private var nextTokenId = 1L
    private var orderedTokens: List<MediaSession.Token> = emptyList()

    override fun start(
        onSessionsChanged: (List<MediaSessionSnapshot>) -> Unit,
        onAccessLost: () -> Unit,
    ): Boolean {
        stop()
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            ?: return false
        val component = NowPlayingAccess.listenerComponent(context)
        val listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            syncControllers(controllers)
        }
        synchronized(lock) {
            mediaSessionManager = manager
            activeSessionsListener = listener
            currentOnSessionsChanged = onSessionsChanged
            currentOnAccessLost = onAccessLost
        }
        return try {
            manager.addOnActiveSessionsChangedListener(listener, component, mainHandler)
            syncControllers(manager.getActiveSessions(component))
            true
        } catch (_: SecurityException) {
            stop()
            onAccessLost()
            false
        }
    }

    override fun stop() {
        val manager: MediaSessionManager?
        val listener: MediaSessionManager.OnActiveSessionsChangedListener?
        val registered: List<Pair<MediaController, MediaController.Callback>>
        synchronized(lock) {
            manager = mediaSessionManager
            listener = activeSessionsListener
            mediaSessionManager = null
            activeSessionsListener = null
            currentOnSessionsChanged = null
            currentOnAccessLost = null
            registered = callbacksByToken.values.toList()
            callbacksByToken.clear()
            tokenIds.clear()
            orderedTokens = emptyList()
        }
        if (manager != null && listener != null) {
            runCatching { manager.removeOnActiveSessionsChangedListener(listener) }
        }
        registered.forEach { (controller, callback) ->
            runCatching { controller.unregisterCallback(callback) }
        }
    }

    override fun activeSessionPackages(): Set<String> {
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            ?: return emptySet()
        val component = NowPlayingAccess.listenerComponent(context)
        return runCatching {
            manager.getActiveSessions(component)
                .mapNotNull { it.packageName?.trim()?.takeIf(String::isNotEmpty) }
                .toSet()
        }.getOrDefault(emptySet())
    }

    private fun syncControllers(controllers: List<MediaController>?) {
        val list = controllers.orEmpty()
        val stale = mutableListOf<Pair<MediaController, MediaController.Callback>>()
        val toRegister = mutableListOf<Pair<MediaController, MediaController.Callback>>()
        synchronized(lock) {
            if (activeSessionsListener == null) return
            val incomingByToken = LinkedHashMap<MediaSession.Token, MediaController>()
            list.forEach { controller ->
                incomingByToken.putIfAbsent(controller.sessionToken, controller)
            }
            val currentTokens = incomingByToken.keys
            val iterator = callbacksByToken.entries.iterator()
            while (iterator.hasNext()) {
                val (token, pair) = iterator.next()
                if (token !in currentTokens) {
                    stale += pair
                    iterator.remove()
                    tokenIds.remove(token)
                }
            }
            incomingByToken.forEach { (token, controller) ->
                if (token !in callbacksByToken) {
                    val callback = controllerCallback(token)
                    callbacksByToken[token] = controller to callback
                    tokenIds[token] = nextTokenId++
                    toRegister += controller to callback
                }
            }
            orderedTokens = currentTokens.toList()
        }
        stale.forEach { (controller, callback) ->
            runCatching { controller.unregisterCallback(callback) }
        }
        toRegister.forEach { (controller, callback) ->
            runCatching { controller.registerCallback(callback, mainHandler) }
        }
        emitCurrentSelection()
    }

    private fun controllerCallback(token: MediaSession.Token): MediaController.Callback =
        object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                emitCurrentSelection()
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                emitCurrentSelection()
            }

            override fun onSessionDestroyed() {
                val removed = synchronized(lock) {
                    orderedTokens = orderedTokens.filterNot { it == token }
                    tokenIds.remove(token)
                    callbacksByToken.remove(token)
                }
                if (removed != null) {
                    runCatching { removed.first.unregisterCallback(removed.second) }
                    emitCurrentSelection()
                }
            }
        }

    private fun emitCurrentSelection() {
        val onChanged: ((List<MediaSessionSnapshot>) -> Unit)?
        val snapshots: List<MediaSessionSnapshot>
        synchronized(lock) {
            onChanged = currentOnSessionsChanged ?: return
            snapshots = orderedTokens.mapNotNull { token ->
                val controller = callbacksByToken[token]?.first ?: return@mapNotNull null
                val tokenId = tokenIds[token] ?: 0L
                snapshotOf(controller, tokenId)
            }
        }
        onChanged?.invoke(snapshots)
    }

    private fun snapshotOf(controller: MediaController, tokenId: Long): MediaSessionSnapshot? = runCatching {
        val metadata = controller.metadata
        val title = metadata?.firstNonBlank(
            MediaMetadata.METADATA_KEY_TITLE,
            MediaMetadata.METADATA_KEY_DISPLAY_TITLE,
        )
        val artist = metadata?.firstNonBlank(
            MediaMetadata.METADATA_KEY_ARTIST,
            MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
            MediaMetadata.METADATA_KEY_AUTHOR,
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
        )
        val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)
        val packageName = controller.packageName.orEmpty()
        MediaSessionSnapshot(
            packageName = packageName,
            playbackCategory = NowPlayingMediaSelector.classifyPlaybackState(controller.playbackState?.state),
            title = title,
            artist = artist,
            album = album,
            sessionKey = "$packageName#$tokenId",
        )
    }.getOrNull()

    private fun MediaMetadata.firstNonBlank(vararg keys: String): String? {
        for (key in keys) {
            val value = getString(key)?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return null
    }
}
