package org.aralozkaya.msngr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.app.Person
import androidx.core.content.LocusIdCompat
import androidx.core.content.edit
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.aralozkaya.msngr.data.Contact
import org.aralozkaya.msngr.notifications.MsngrNotificationManager
import java.io.File

internal data class RecentChatShortcut(
    val contactId: String,
    val label: String,
)

internal data class RecentContactPhoto(
    val accountKey: String,
    val contactId: String,
    val label: String,
    val avatarUri: String?,
)

private data class ShortcutState(
    val account: String,
    val recentChats: List<RecentChatShortcut>,
)

internal fun updatedRecentChats(
    recentChats: List<RecentChatShortcut>,
    openedChat: RecentChatShortcut,
): List<RecentChatShortcut> = buildList {
    add(openedChat)
    recentChats.forEach { recent ->
        if (none { it.contactId.equals(recent.contactId, ignoreCase = true) }) add(recent)
    }
}.take(AppShortcuts.MAX_RECENT_CHATS)

internal fun pruneLegacyShortcutIcons(root: File, activeVersion: String = AppShortcuts.ICON_FORMAT_VERSION) {
    root.listFiles()?.forEach { entry ->
        if (entry.name != activeVersion) entry.deleteRecursively()
    }
}

internal object AppShortcuts {
    private const val ACTION_OPEN_RECENT_CHAT =
        "org.aralozkaya.msngr.action.OPEN_RECENT_CHAT"
    private const val PREFS_NAME = "app_shortcuts"
    private const val KEY_ACCOUNT = "account_storage_key"
    private const val KEY_RECENT_ID_PREFIX = "recent_id_"
    private const val KEY_RECENT_LABEL_PREFIX = "recent_label_"
    private const val ICON_DIRECTORY = "shortcut_icons_v2"
    internal const val ICON_FORMAT_VERSION = "v3"
    private const val LEGACY_ICON_DIRECTORY = "shortcut_icons"
    private const val STATIC_SHORTCUT_COUNT = 1
    private const val STATUS_SHORTCUT_ID = "change_status"
    const val MAX_RECENT_CHATS = 3
    private var lastPublishedState: ShortcutState? = null

    @Synchronized
    fun refresh(context: Context) {
        val appContext = context.applicationContext
        File(appContext.filesDir, LEGACY_ICON_DIRECTORY).deleteRecursively()
        pruneLegacyShortcutIcons(iconDirectory(appContext))
        publish(appContext, readState(appContext))
    }

    @Synchronized
    fun activateAccount(context: Context, accountEmail: String) {
        val appContext = context.applicationContext
        val account = activeAccountKey(accountEmail) ?: return
        val stored = readState(appContext)
        val active = if (stored.account == account) {
            stored
        } else {
            iconDirectory(appContext).deleteRecursively()
            ShortcutState(account, emptyList()).also { writeState(appContext, it) }
        }
        if (active != lastPublishedState) {
            publish(appContext, active)
        }
    }

    suspend fun recordRecentChat(
        context: Context,
        owner: AccountIdentity,
        contactId: String,
        displayName: String,
        avatarUri: String?,
    ) {
        val appContext = context.applicationContext
        if (SessionPrefs.activeAccount() != owner) return
        val account = owner.storageKey
        val normalizedContactId = contactId.trim()
        if (normalizedContactId.isBlank()) return
        val opened = RecentChatShortcut(
            contactId = normalizedContactId,
            label = displayName
                .replace('\r', ' ')
                .replace('\n', ' ')
                .trim()
                .ifBlank { normalizedContactId },
        )
        val icon = appContext.loadAvatarBitmap(avatarUri)?.let {
            appContext.shortcutAvatarBitmap(opened.label, it)
        }
        withContext(Dispatchers.IO) {
            synchronized(this@AppShortcuts) {
                if (SessionPrefs.activeAccount() != owner) return@synchronized
                writeIcon(iconFile(appContext, account, normalizedContactId), icon)
                val stored = readState(appContext)
                val current = stored.recentChats.takeIf { stored.account == account }.orEmpty()
                val updated = updatedRecentChats(current, opened)
                val active = ShortcutState(account, updated)
                if (active != stored) writeState(appContext, active)
                current.filterNot { old -> updated.any { it.contactId.equals(old.contactId, true) } }
                    .forEach { old -> iconFile(appContext, account, old.contactId).delete() }
                publish(appContext, active)
                reportUsed(appContext, chatShortcutId(account, normalizedContactId))
            }
        }
    }

    @Synchronized
    fun clearRecentChats(context: Context) {
        val appContext = context.applicationContext
        preferences(appContext).edit { clear() }
        publish(appContext, ShortcutState("", emptyList()))
        iconDirectory(appContext).deleteRecursively()
        File(appContext.filesDir, LEGACY_ICON_DIRECTORY).deleteRecursively()
    }

    fun reportStatusUsed(context: Context) {
        reportUsed(context.applicationContext, STATUS_SHORTCUT_ID)
    }

    @Synchronized
    fun recentContactPhotos(
        context: Context,
        accountEmail: String,
        contacts: List<Contact>,
    ): List<RecentContactPhoto> {
        val state = readState(context.applicationContext)
        if (state.account != activeAccountKey(accountEmail)) return emptyList()
        return state.recentChats.mapNotNull { recent ->
            contacts.firstOrNull { it.id.equals(recent.contactId, ignoreCase = true) }?.let {
                RecentContactPhoto(state.account, recent.contactId, recent.label, it.avatarUri)
            }
        }
    }

    suspend fun syncContactPhotos(
        context: Context,
        accountEmail: String,
        photos: List<RecentContactPhoto>,
    ) {
        if (photos.isEmpty()) return
        val appContext = context.applicationContext
        val account = activeAccountKey(accountEmail) ?: return
        photos.forEach { photo ->
            if (photo.accountKey != account) return@forEach
            val icon = appContext.loadAvatarBitmap(photo.avatarUri)?.let {
                appContext.shortcutAvatarBitmap(photo.label, it)
            }
            withContext(Dispatchers.IO) {
                synchronized(this@AppShortcuts) {
                    if (activeAccountKey(accountEmail) == account) {
                        writeIcon(iconFile(appContext, account, photo.contactId), icon)
                    }
                }
            }
        }
        synchronized(this) {
            val state = readState(appContext)
            if (state.account == account && activeAccountKey(accountEmail) == account && state.recentChats.isNotEmpty()) {
                publish(appContext, state)
            }
        }
    }

    private fun readState(context: Context): ShortcutState {
        val preferences = preferences(context)
        val account = preferences.getString(KEY_ACCOUNT, null) ?: return ShortcutState("", emptyList())
        val recentChats = (0 until MAX_RECENT_CHATS).mapNotNull { index ->
            val contactId = preferences.getString("$KEY_RECENT_ID_PREFIX$index", null)
                ?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            RecentChatShortcut(
                contactId = contactId,
                label = preferences.getString("$KEY_RECENT_LABEL_PREFIX$index", contactId)
                    .orEmpty()
                    .ifBlank { contactId },
            )
        }
        return ShortcutState(
            account = account,
            recentChats = recentChats,
        )
    }

    private fun writeState(context: Context, state: ShortcutState) {
        preferences(context).edit {
            clear()
            putString(KEY_ACCOUNT, state.account)
            state.recentChats.take(MAX_RECENT_CHATS).forEachIndexed { index, recent ->
                putString("$KEY_RECENT_ID_PREFIX$index", recent.contactId)
                putString("$KEY_RECENT_LABEL_PREFIX$index", recent.label)
            }
        }
    }

    private fun publish(context: Context, state: ShortcutState) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return
        val availableChatSlots = runCatching {
            (ShortcutManagerCompat.getMaxShortcutCountPerActivity(context) -
                STATIC_SHORTCUT_COUNT).coerceIn(0, MAX_RECENT_CHATS)
        }.getOrNull() ?: run {
            lastPublishedState = null
            return
        }
        val shortcuts = state.recentChats.take(availableChatSlots).mapIndexed { index, recent ->
            val bitmap = BitmapFactory.decodeFile(
                iconFile(context, state.account, recent.contactId).path,
            ) ?: context.shortcutAvatarBitmap(recent.label, null)
            val shortcutId = chatShortcutId(state.account, recent.contactId)
            val icon = IconCompat.createWithAdaptiveBitmap(bitmap)
            val person = Person.Builder()
                .setName(recent.label)
                .setKey(recent.contactId)
                .setIcon(icon)
                .build()
            ShortcutInfoCompat.Builder(context, shortcutId)
                .setShortLabel(recent.label)
                .setLongLabel(context.getString(R.string.shortcut_chat_long, recent.label))
                .setIcon(icon)
                .setPerson(person)
                .setLongLived(true)
                .setIsConversation()
                .setLocusId(LocusIdCompat(shortcutId))
                .setRank(index)
                .setIntent(
                    LoginActivity.createRecentChatShortcutIntent(
                        context = context,
                        accountKey = state.account,
                        contact = recent,
                        action = ACTION_OPEN_RECENT_CHAT,
                    ),
                )
                .build()
        }
        val published = runCatching {
            ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
        }.getOrDefault(false)
        lastPublishedState = state.takeIf { published }
    }

    private fun reportUsed(context: Context, shortcutId: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return
        runCatching { ShortcutManagerCompat.reportShortcutUsed(context, shortcutId) }
    }

    private fun chatShortcutId(accountKey: String, contactId: String): String =
        MsngrNotificationManager.conversationShortcutId(accountKey, contactId)

    private fun activeAccountKey(email: String): String? =
        SessionPrefs.activeAccount()?.takeIf { it.email == email.normalizedAccountEmail() }?.storageKey

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun iconDirectory(context: Context) = File(context.filesDir, ICON_DIRECTORY)

    private fun versionedIconDirectory(context: Context) = File(iconDirectory(context), ICON_FORMAT_VERSION)

    private fun iconFile(context: Context, account: String, contactId: String): File {
        val digest = "$account:$contactId".sha256Hex()
        return File(versionedIconDirectory(context), "$digest.png")
    }

    private fun writeIcon(file: File, icon: Bitmap?) {
        if (icon == null) {
            file.delete()
            return
        }
        check(file.parentFile?.mkdirs() == true || file.parentFile?.isDirectory == true)
        val temporary = File.createTempFile("shortcut_", ".png", file.parentFile)
        try {
            temporary.outputStream().use { output ->
                check(icon.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
            check(temporary.renameTo(file))
        } finally {
            temporary.delete()
        }
    }
}
