package org.aralozkaya.msngr.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.aralozkaya.msngr.protocol.MsnDisplayPicture
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import org.aralozkaya.msngr.sha256Hex

internal data class CachedContactDisplayPicture(
    val picture: MsnDisplayPicture,
    val bytes: ByteArray,
)

internal interface ContactDisplayPictureCache {
    suspend fun load(
        accountEmail: String,
        contactEmails: Collection<String>,
    ): Map<String, CachedContactDisplayPicture>

    suspend fun store(
        accountEmail: String,
        contactEmail: String,
        picture: MsnDisplayPicture,
        bytes: ByteArray,
    )

    suspend fun remove(
        accountEmail: String,
        contactEmail: String,
    )
}

internal object EmptyContactDisplayPictureCache : ContactDisplayPictureCache {
    override suspend fun load(
        accountEmail: String,
        contactEmails: Collection<String>,
    ): Map<String, CachedContactDisplayPicture> = emptyMap()

    override suspend fun store(
        accountEmail: String,
        contactEmail: String,
        picture: MsnDisplayPicture,
        bytes: ByteArray,
    ) = Unit

    override suspend fun remove(
        accountEmail: String,
        contactEmail: String,
    ) = Unit
}

/** Account-scoped, hash-validated storage for contact display pictures. */
internal class FileContactDisplayPictureCache(
    private val rootDirectory: File,
) : ContactDisplayPictureCache {
    private val mutex = Mutex()

    override suspend fun load(
        accountEmail: String,
        contactEmails: Collection<String>,
    ): Map<String, CachedContactDisplayPicture> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val accountDirectory = accountDirectory(accountEmail)
            val contacts = contactEmails.asSequence()
                .map(String::normalizedCacheIdentity)
                .filter(String::isNotEmpty)
                .distinct()
                .map { contact -> contact to "${contact.sha256Hex()}.dp" }
                .toList()
            val retainedFiles = contacts.mapTo(HashSet(contacts.size)) { it.second }
            accountDirectory.mediaFiles("dp").forEach { file ->
                if (file.name !in retainedFiles) file.delete()
            }
            contacts.mapNotNull { (normalizedContact, fileName) ->
                readRecord(File(accountDirectory, fileName), normalizedContact)
                    ?.let { normalizedContact to it }
            }.toMap()
        }
    }

    override suspend fun store(
        accountEmail: String,
        contactEmail: String,
        picture: MsnDisplayPicture,
        bytes: ByteArray,
    ) = withContext(Dispatchers.IO) {
        val normalizedContact = contactEmail.normalizedCacheIdentity()
        if (!picture.creator.normalizedCacheIdentity().equals(normalizedContact, ignoreCase = true) ||
            bytes.size > MAX_PICTURE_BYTES ||
            !picture.matches(bytes)
        ) {
            return@withContext
        }
        mutex.withLock {
            val target = recordFile(accountEmail, normalizedContact)
            target.parentFile?.mkdirs()
            val metadata = picture.toXml().toByteArray(StandardCharsets.UTF_8)
            if (metadata.size > MAX_METADATA_BYTES) return@withLock
            target.replaceMediaFile { stream ->
                DataOutputStream(stream).apply {
                    writeInt(RECORD_MAGIC)
                    writeInt(RECORD_VERSION)
                    writeInt(metadata.size)
                    write(metadata)
                    writeInt(bytes.size)
                    write(bytes)
                }
            }
        }
    }

    override suspend fun remove(
        accountEmail: String,
        contactEmail: String,
    ) = withContext(Dispatchers.IO) {
        val normalizedContact = contactEmail.normalizedCacheIdentity()
        if (normalizedContact.isEmpty()) return@withContext
        mutex.withLock {
            val target = recordFile(accountEmail, normalizedContact).recoverMediaFile()
            if (!target.delete() && target.exists()) {
                // If the file is writable but cannot be unlinked, invalidate it in place.
                // readRecord rejects empty files, including after the next sign-in.
                target.writeBytes(byteArrayOf())
            }
            val temporary = File(target.parentFile, "${target.name}.tmp")
            check(temporary.delete() || !temporary.exists()) { "Could not remove temporary picture record." }
        }
    }

    private fun readRecord(
        file: File,
        normalizedContact: String,
    ): CachedContactDisplayPicture? {
        if (!file.isFile) return null
        if (file.length() !in MIN_RECORD_BYTES..MAX_RECORD_BYTES) {
            file.delete()
            return null
        }
        return runCatching {
            DataInputStream(FileInputStream(file)).use { input ->
                require(input.readInt() == RECORD_MAGIC)
                require(input.readInt() == RECORD_VERSION)
                val metadataSize = input.readInt()
                require(metadataSize in 1..MAX_METADATA_BYTES)
                val metadata = ByteArray(metadataSize).also(input::readFully)
                val pictureSize = input.readInt()
                require(pictureSize in 1..MAX_PICTURE_BYTES)
                val bytes = ByteArray(pictureSize).also(input::readFully)
                require(input.read() == -1)
                val picture = requireNotNull(
                    MsnDisplayPicture.parse(String(metadata, StandardCharsets.UTF_8)),
                )
                require(picture.creator.normalizedCacheIdentity().equals(normalizedContact, true))
                require(picture.matches(bytes))
                CachedContactDisplayPicture(picture, bytes)
            }
        }.getOrElse {
            file.delete()
            null
        }
    }

    private fun recordFile(accountEmail: String, contactEmail: String): File =
        File(accountDirectory(accountEmail), "${contactEmail.sha256Hex()}.dp")

    private fun accountDirectory(accountEmail: String): File = File(
        rootDirectory,
        accountEmail.normalizedCacheIdentity().sha256Hex(),
    )

    private companion object {
        const val RECORD_MAGIC = 0x4D534450 // MSDP
        const val RECORD_VERSION = 1
        const val MAX_PICTURE_BYTES = 1024 * 1024
        const val MAX_METADATA_BYTES = 16 * 1024
        const val MIN_RECORD_BYTES = 4L * 4L + 2L
        const val MAX_RECORD_BYTES = 4L * 4L + MAX_METADATA_BYTES + MAX_PICTURE_BYTES
    }
}

private fun String.normalizedCacheIdentity(): String {
    val withoutEndpoint = trim().substringBefore(';')
    val prefix = withoutEndpoint.substringBefore(':', missingDelimiterValue = "")
    return (if (prefix.toIntOrNull() != null) withoutEndpoint.substringAfter(':') else withoutEndpoint)
        .lowercase()
}
