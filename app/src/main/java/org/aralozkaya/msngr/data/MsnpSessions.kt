package org.aralozkaya.msngr.data

import org.aralozkaya.msngr.protocol.parseProtocolXml
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.protocol.MsnpCommand
import org.w3c.dom.Element
import java.util.UUID

data class AccountSession(
    val id: String,
    val deviceName: String,
    val isCurrent: Boolean = false,
    val presence: Presence? = null,
)

/** Account UBX publications contain a complete list, including private device names. */
internal fun parseAccountSessions(payload: ByteArray, current: AccountSession,
    previous: List<AccountSession>): List<AccountSession>? = runCatching {
    if (payload.isEmpty()) return@runCatching listOf(current)
    val root = parseProtocolXml(payload, namespaceAware = false).documentElement
    if (root.tagName != "Data") return@runCatching null
    val sessions = linkedMapOf(current.id to current)
    val known = previous.associateBy(AccountSession::id)
    for (tag in listOf("EndpointData", "PrivateEndpointData")) {
        val nodes = root.getElementsByTagName(tag)
        for (index in 0 until nodes.length) {
            val node = nodes.item(index) as Element
            val id = normalizeEndpointId(node.getAttribute("id")) ?: continue
            val old = sessions[id] ?: known[id] ?: AccountSession(id, "Unnamed device")
            val name = node.getElementsByTagName("EpName").item(0)?.textContent?.trim()
            val state = node.getElementsByTagName("State").item(0)?.textContent
            sessions[id] = old.copy(
                deviceName = name?.takeIf(String::isNotBlank) ?: old.deviceName,
                isCurrent = id == current.id,
                presence = state?.let(Presence::fromMsnpCode) ?: old.presence,
            )
        }
    }
    sessions.values.toList()
}.getOrNull()

internal fun normalizeEndpointId(value: String): String? = runCatching {
    val id = value.trim().trim('{', '}')
    UUID.fromString(id).toString().takeIf { it.equals(id, ignoreCase = true) }
}.getOrNull()

internal interface LocalEndpointStore {
    fun load(accountId: String): Set<String>
    fun record(accountId: String, endpointId: String)
    fun retain(accountId: String, activeIds: Set<String>)
}

internal class InMemoryLocalEndpointStore : LocalEndpointStore {
    private val lock = Any()
    private val byAccount = HashMap<String, LinkedHashSet<String>>()

    override fun load(accountId: String): Set<String> = synchronized(lock) {
        byAccount[accountId]?.toSet().orEmpty()
    }

    override fun record(accountId: String, endpointId: String) = synchronized(lock) {
        val normalized = normalizeEndpointId(endpointId)?.lowercase() ?: return
        val set = byAccount.getOrPut(accountId) { LinkedHashSet() }
        set.remove(normalized)
        set.add(normalized)
        while (set.size > MAX_RETAINED_LOCAL_ENDPOINTS) {
            set.remove(set.first())
        }
    }

    override fun retain(accountId: String, activeIds: Set<String>) = synchronized(lock) {
        val normalized = activeIds.mapNotNull { normalizeEndpointId(it)?.lowercase() }.toSet()
        val set = byAccount[accountId] ?: return
        set.retainAll(normalized)
        if (set.isEmpty()) byAccount.remove(accountId)
    }

    companion object {
        const val MAX_RETAINED_LOCAL_ENDPOINTS = 8
    }
}

internal fun remoteLogoutRequest(command: MsnpCommand, email: String, endpointId: String): Boolean {
    if (command.verb != "UBN" || command.parameters.getOrNull(1) !in setOf("4", "8")) return false
    val sender = command.parameters.firstOrNull().orEmpty().substringAfter(':')
    if (!sender.substringBefore(';').equals(email, ignoreCase = true)) return false
    // A broadcast is also echoed to its sender. Only another session can revoke this one.
    val senderId = sender.substringAfter(';', "").let(::normalizeEndpointId)
    val body = command.payload?.toString(Charsets.UTF_8)
    return senderId != endpointId && body in setOf("gtfo", "goawyplzthxbye", "goawyplzthxbye-nomorempop")
}
