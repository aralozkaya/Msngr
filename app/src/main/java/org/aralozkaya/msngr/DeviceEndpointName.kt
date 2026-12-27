package org.aralozkaya.msngr

import android.content.Context
import android.os.Build
import android.provider.Settings
import org.aralozkaya.msngr.data.InMemoryLocalEndpointStore
import org.aralozkaya.msngr.data.LocalEndpointStore
import org.aralozkaya.msngr.data.normalizeEndpointId
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Tracks recent per-session endpoint GUIDs created on this device for each account so a
 * reconnect or restart can hide and retire its own superseded half-open server sessions.
 */
internal class FileLocalEndpointStore(private val directory: File) : LocalEndpointStore {
    private val lock = Any()

    override fun load(accountId: String): Set<String> = synchronized(lock) {
        readOrdered(accountId).toSet()
    }

    override fun record(accountId: String, endpointId: String) = synchronized(lock) {
        val normalized = normalizeEndpointId(endpointId)?.lowercase() ?: return
        val updated = LinkedHashSet(readOrdered(accountId))
        updated.remove(normalized)
        updated.add(normalized)
        while (updated.size > InMemoryLocalEndpointStore.MAX_RETAINED_LOCAL_ENDPOINTS) {
            updated.remove(updated.first())
        }
        writeOrdered(accountId, updated)
    }

    override fun retain(accountId: String, activeIds: Set<String>) = synchronized(lock) {
        val normalized = activeIds.mapNotNull { normalizeEndpointId(it)?.lowercase() }.toSet()
        val current = readOrdered(accountId)
        val retained = current.filterTo(LinkedHashSet()) { it in normalized }
        if (retained.size == current.size) return
        writeOrdered(accountId, retained)
    }

    private fun fileFor(accountId: String): File = File(directory, "${accountId.sha256Hex()}.txt")

    private fun readOrdered(accountId: String): List<String> = runCatching {
        val file = fileFor(accountId)
        if (!file.isFile) return emptyList()
        file.readLines(StandardCharsets.UTF_8)
            .mapNotNull { normalizeEndpointId(it)?.lowercase() }
            .distinct()
            .takeLast(InMemoryLocalEndpointStore.MAX_RETAINED_LOCAL_ENDPOINTS)
    }.getOrDefault(emptyList())

    private fun writeOrdered(accountId: String, ids: Set<String>) {
        runCatching {
            val target = fileFor(accountId)
            if (ids.isEmpty()) {
                target.delete()
                return
            }
            if (!directory.exists()) directory.mkdirs()
            val temp = File(directory, "${target.name}.tmp")
            temp.writeText(ids.joinToString("\n"), StandardCharsets.UTF_8)
            if (!temp.renameTo(target)) {
                target.writeText(ids.joinToString("\n"), StandardCharsets.UTF_8)
                temp.delete()
            }
        }
    }
}

/** The name shown to the same account's other Messenger clients. */
internal fun deviceEndpointName(context: Context? = null): String = resolveDeviceEndpointName(
    readDeviceName = {
        context?.let {
            // The Settings > About phone name; reading it needs no Bluetooth permission.
            Settings.Global.getString(it.contentResolver, "device_name")
        }
    },
    model = Build.MODEL,
    fallback = context?.getString(R.string.common_device_android) ?: "Android",
)

internal fun resolveDeviceEndpointName(
    readDeviceName: () -> String?,
    model: String?,
    fallback: String = "Android",
): String =
    runCatching { readDeviceName() }.getOrNull()?.trim()?.takeIf(String::isNotEmpty)
        ?: model?.trim()?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
        ?: fallback
