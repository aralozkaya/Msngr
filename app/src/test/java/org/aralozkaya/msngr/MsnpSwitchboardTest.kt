package org.aralozkaya.msngr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.aralozkaya.msngr.data.LocalDisplayPicture
import org.aralozkaya.msngr.data.MockServerData
import org.aralozkaya.msngr.data.MsnpP2pSession
import org.aralozkaya.msngr.data.MsnpSwitchboardSession
import org.aralozkaya.msngr.data.SwitchboardEvent
import org.aralozkaya.msngr.data.SwitchboardInvitation
import org.aralozkaya.msngr.data.SwitchboardMimeMessage
import org.aralozkaya.msngr.data.parseSwitchboardMime
import org.aralozkaya.msngr.protocol.MsnDisplayPicture
import org.aralozkaya.msngr.protocol.Msnp18Protocol
import org.aralozkaya.msngr.protocol.MsnpCommand
import org.aralozkaya.msngr.protocol.MsnpTransport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class MsnpSwitchboardTest {
    @Test fun nativeOfferResolvesAnOwnSessionBridgeAndSurvivesClosingItBeforeAcceptance() = runBlocking {
        val directory = createTestTempDir("msngr-incoming-file")
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint = "11111111-1111-1111-1111-111111111111"
        lateinit var remote: MsnpP2pSession
        val first = ScriptedSwitchboardTransport(signedInEmail, signedInEmail, p2pSink = { remote.handle(it) })
        val second = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
        var receiver = first
        val a = MsnpSwitchboardSession(signedInEmail, machineGuid, "",
            SwitchboardInvitation("mock.example", 1864, "key", "42", signedInEmail), first,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers)
        val b = MsnpSwitchboardSession(signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key"), second,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            fileDirectory = { java.io.File(directory, "local") }, remoteEndpointId = endpoint, sharedP2pPeers = peers)
        remote = MsnpP2pSession(contactEmail, signedInEmail, { packet ->
            receiver.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")))
        }, { null }, {}, localEndpointId = endpoint, remoteEndpointId = machineGuid,
            fileDirectory = { java.io.File(directory, "remote") })
        try {
            a.connect()
            assertEquals("", a.contactEmail)
            val bytes = ByteArray(80_123) { (it * 23).toByte() }
            val file = java.io.File(directory, "native-source.png").apply { writeBytes(bytes) }
            val id = remote.offerFile(file, "native-source.png")
            withTimeout(2_000) { while (events.none { it is SwitchboardEvent.FileChanged }) kotlinx.coroutines.delay(5) }
            assertEquals(contactEmail, a.contactEmail)
            assertTrue(events.any { it == SwitchboardEvent.ContactResolved })
            a.close(); receiver = second; b.connect()
            b.acceptFile(id)
            withTimeout(5_000) { while (events.filterIsInstance<SwitchboardEvent.FileChanged>().none {
                it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete
            }) kotlinx.coroutines.delay(5) }
            val complete = events.filterIsInstance<SwitchboardEvent.FileChanged>().last().transfer
            assertArrayEquals(bytes, java.io.File(complete.localPath!!).readBytes())
        } finally { b.closeFileTransfers(); a.close(); b.close(); remote.closeFileTransfers(); directory.deleteRecursively() }
    }
    @Test fun fileAcceptanceOnAnotherSwitchboardUsesTheOriginalTransferAndStreamsWithoutBlockingAcks() = runBlocking {
        val directory = createTestTempDir("msngr-migrated-file")
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val remoteEvents = CopyOnWriteArrayList<org.aralozkaya.msngr.data.FileTransfer>()
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint = "11111111-1111-1111-1111-111111111111"
        lateinit var remote: MsnpP2pSession
        val first = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
        val second = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
        fun board(transport: MsnpTransport) = MsnpSwitchboardSession(signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key"), transport,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers)
        val a = board(first)
        val b = board(second)
        remote = MsnpP2pSession(contactEmail, signedInEmail, { packet ->
            second.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")))
        }, { null }, {}, localEndpointId = endpoint, remoteEndpointId = machineGuid,
            fileDirectory = { java.io.File(directory, "remote") }, onFileTransfer = { remoteEvents.add(it) })
        try {
            a.connect(); b.connect()
            val bytes = ByteArray(230_000) { (it * 17).toByte() }
            val file = java.io.File(directory, "source.png").apply { writeBytes(bytes) }
            val id = a.offerFile(file, "image.png")
            withTimeout(2_000) { while (remoteEvents.isEmpty()) kotlinx.coroutines.delay(5) }
            remote.acceptFile(id)
            withTimeout(5_000) { while (events.filterIsInstance<SwitchboardEvent.FileChanged>().none {
                it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete
            }) kotlinx.coroutines.delay(5) }
            assertArrayEquals(bytes, java.io.File(remoteEvents.last().localPath!!).readBytes())
            assertTrue("Migrated data must use the second bridge", second.sent.count { it.verb == "MSG" } > 100)
        } finally { a.closeFileTransfers(); b.closeFileTransfers(); a.close(); b.close(); remote.closeFileTransfers(); directory.deleteRecursively() }
    }
    @Test fun otherOwnEndpointsCanFetchPicturesAndPacketsForAnotherEndpointAreIgnored() = runBlocking {
        for (conversationContact in listOf(signedInEmail, "")) {
            val remoteId = "11111111-1111-1111-1111-111111111111"
            val bytes = mockDisplayPictureBytes()
            val picture = MsnDisplayPicture.create(signedInEmail, bytes)
            val received = CompletableDeferred<ByteArray>()
            val events = CopyOnWriteArrayList<SwitchboardEvent>()
            lateinit var peer: MsnpP2pSession
            val transport = ScriptedSwitchboardTransport(signedInEmail, signedInEmail, p2pSink = { peer.handle(it) })
            val session = MsnpSwitchboardSession(signedInEmail, machineGuid, conversationContact,
                SwitchboardInvitation("mock.example", 1864, "key", "42", signedInEmail), transport,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                localPicture = { LocalDisplayPicture(picture, bytes) }, remoteEndpointId = remoteId,
                handshakeTimeoutMillis = 1_000)
            var destination = "$signedInEmail;{22222222-2222-2222-2222-222222222222}"
            peer = MsnpP2pSession(signedInEmail, signedInEmail,
                sendPacket = { transport.deliver(MsnpCommand("MSG", parameters = listOf("$signedInEmail;{$remoteId}"),
                    payload = Msnp18Protocol.p2pPayload(destination, it, "$signedInEmail;{$remoteId}"))) },
                localPicture = { null }, onDisplayPicture = { received.complete(it) },
                localEndpointId = remoteId, remoteEndpointId = machineGuid)
            try {
                session.connect()
                peer.requestDisplayPicture(picture)
                // Reaching the following command proves the preceding packet was handled.
                val barrier = MsnpCommand("SYN")
                transport.deliver(barrier)
                withTimeout(1_000) { while (barrier !in transport.received) kotlinx.coroutines.yield() }
                assertTrue(transport.sent.none { it.verb == "MSG" })
                destination = "$signedInEmail;{$machineGuid}"
                // A fresh request avoids the remote's pending-request deduplication.
                val source = "$signedInEmail;{$remoteId}"
                peer = MsnpP2pSession(signedInEmail, signedInEmail,
                    sendPacket = { transport.deliver(MsnpCommand("MSG", parameters = listOf(source),
                        payload = Msnp18Protocol.p2pPayload(destination, it, source))) },
                    localPicture = { null }, onDisplayPicture = { received.complete(it) },
                    localEndpointId = remoteId, remoteEndpointId = machineGuid)
                transport.deliver(MsnpCommand("MSG", parameters = listOf(source), payload = Msnp18Protocol.textPayload("own echo")))
                transport.deliver(MsnpCommand("MSG", parameters = listOf(source), payload = Msnp18Protocol.nudgePayload()))
                peer.requestDisplayPicture(picture)
                assertArrayEquals(bytes, withTimeout(2_000) { received.await() })
                assertTrue(events.none { it is SwitchboardEvent.Text || it is SwitchboardEvent.Nudge })
                if (conversationContact.isEmpty()) {
                    transport.deliver(MsnpCommand("JOI", parameters = listOf(contactEmail, "Contact")))
                    withTimeout(1_000) { while (events.none { it is SwitchboardEvent.Nudge }) kotlinx.coroutines.yield() }
                    assertTrue(events.any { it == SwitchboardEvent.ContactResolved })
                    assertEquals(listOf(SwitchboardEvent.Text(signedInEmail, "own echo")), events.filterIsInstance<SwitchboardEvent.Text>())
                }
            } finally { session.close() }
        }
    }

    private val signedInEmail = "mock-user@example.com"
    private val contactEmail = MockServerData.contacts().first().email
    private val machineGuid = "00000000-0000-0000-0000-000000000000"

    @Test fun incomingReplacementKeepsOldSenderUntilAnswerAndBoundsSilentReads() = runBlocking {
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val answering = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val waiting = object : MsnpTransport by transport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    answering.complete(Unit)
                    release.await()
                }
                transport.send(command)
            }
        }
        var oldPackets = 0
        val peer = MsnpP2pSession(signedInEmail, contactEmail, { oldPackets++ }, { null }, {})
        val replacement = MsnpSwitchboardSession(signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key", "42", contactEmail), waiting,
            this, {}, sharedPictureSession = peer)
        val connecting = async { replacement.connect() }
        try {
            withTimeout(2_000) { answering.await() }
            assertEquals(listOf(10_000), transport.readTimeouts)
            val picture = MsnDisplayPicture.create(contactEmail, mockDisplayPictureBytes())
            replacement.pictureSession.requestDisplayPicture(picture)
            assertTrue(oldPackets > 0)
            release.complete(Unit)
            connecting.await()
            assertEquals(listOf(10_000, 0), transport.readTimeouts)
            val previous = oldPackets
            peer.requestDisplayPicture(picture, retry = true)
            withTimeout(2_000) { while (transport.sent.none { it.verb == "MSG" }) kotlinx.coroutines.yield() }
            assertEquals(previous, oldPackets)
        } finally { release.complete(Unit); replacement.close() }
    }

    @Test fun incomingReplacementHandlesPreAnswerP2pPacketAfterOldBoardCloses() = runBlocking {
        val bytes = mockDisplayPictureBytes()
        val picture = MsnDisplayPicture.create(signedInEmail, bytes)
        val received = CompletableDeferred<ByteArray>()
        val oldTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val oldBoard = MsnpSwitchboardSession(
            signedInEmail = signedInEmail,
            machineGuid = machineGuid,
            contactEmail = contactEmail,
            invitation = SwitchboardInvitation("mock.example", 1864, "old-key"),
            transport = oldTransport,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            eventSink = {},
            localPicture = { LocalDisplayPicture(picture, bytes) },
            handshakeTimeoutMillis = 1_000,
        )
        oldBoard.connect()
        val peer = oldBoard.pictureSession
        oldBoard.close()

        val initialPackets = mutableListOf<ByteArray>()
        var forwardToReplacement = false
        lateinit var remotePeer: MsnpP2pSession
        val transport = ScriptedSwitchboardTransport(
            signedInEmail = signedInEmail,
            contactEmail = contactEmail,
            p2pSink = { packet -> remotePeer.handle(packet) },
        )
        remotePeer = MsnpP2pSession(
            localEmail = contactEmail,
            remoteEmail = signedInEmail,
            sendPacket = { packet ->
                if (forwardToReplacement) {
                    transport.deliver(message(Msnp18Protocol.p2pPayload(signedInEmail, packet)))
                } else {
                    initialPackets += packet
                }
            },
            localPicture = { null },
            onDisplayPicture = { received.complete(it) },
        )
        remotePeer.requestDisplayPicture(picture)
        assertTrue(initialPackets.isNotEmpty())
        forwardToReplacement = true

        val waiting = object : MsnpTransport by transport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    transport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", contactEmail, "NLN", "0:0")),
                    )
                    initialPackets.forEach { packet ->
                        transport.deliver(message(Msnp18Protocol.p2pPayload(signedInEmail, packet)))
                    }
                    transport.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                } else {
                    transport.send(command)
                }
            }
        }
        val replacement = MsnpSwitchboardSession(
            signedInEmail = signedInEmail,
            machineGuid = machineGuid,
            contactEmail = contactEmail,
            invitation = SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail),
            transport = waiting,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            eventSink = {},
            localPicture = { LocalDisplayPicture(picture, bytes) },
            sharedPictureSession = peer,
            handshakeTimeoutMillis = 1_000,
        )
        try {
            replacement.connect()
            assertFalse(replacement.isClosed)
            assertArrayEquals(bytes, withTimeout(2_000) { received.await() })
            assertTrue(transport.sent.any { it.verb == "MSG" })
        } finally {
            replacement.close()
        }
    }

    @Test fun incomingTextBeforeHandshakeFailureIsStillDelivered() = runBlocking {
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val failing = object : MsnpTransport by transport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    transport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", contactEmail, "NLN", "0:0")),
                    )
                    transport.deliver(message(Msnp18Protocol.textPayload("hello before bye")))
                    transport.deliver(MsnpCommand("BYE", parameters = listOf(contactEmail)))
                } else {
                    transport.send(command)
                }
            }
        }
        val session = MsnpSwitchboardSession(
            signedInEmail = signedInEmail,
            machineGuid = machineGuid,
            contactEmail = contactEmail,
            invitation = SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail),
            transport = failing,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            eventSink = events::add,
            handshakeTimeoutMillis = 1_000,
        )
        try {
            assertTrue(runCatching { session.connect() }.isFailure)
            assertTrue(session.isClosed)
            assertTrue(events.contains(SwitchboardEvent.Text(contactEmail, "hello before bye")))
        } finally {
            session.close()
        }
    }

    @Test fun ownSessionPreAnswerTextResolvesContactBeforeLaterIro() = runBlocking {
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val ownEchoSender = "$signedInEmail;{11111111-1111-1111-1111-111111111111}"
        val ordered = object : MsnpTransport by transport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    transport.deliver(
                        MsnpCommand(
                            "MSG",
                            parameters = listOf(ownEchoSender, "Me", "0"),
                            payload = Msnp18Protocol.textPayload("my echo"),
                        ),
                    )
                    transport.deliver(message(Msnp18Protocol.textPayload("first contact")))
                    transport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "other@example.com", "NLN", "0:0")),
                    )
                    transport.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                } else {
                    transport.send(command)
                }
            }
        }
        val session = MsnpSwitchboardSession(
            signedInEmail = signedInEmail,
            machineGuid = machineGuid,
            contactEmail = "",
            invitation = SwitchboardInvitation("mock.example", 1864, "own-key", "4242", signedInEmail),
            transport = ordered,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            eventSink = events::add,
            handshakeTimeoutMillis = 1_000,
        )
        try {
            session.connect()
            assertEquals(contactEmail, session.contactEmail)
            assertTrue(events.contains(SwitchboardEvent.Text(signedInEmail, "my echo")))
            assertTrue(events.contains(SwitchboardEvent.Text(contactEmail, "first contact")))
        } finally {
            session.close()
        }
    }

    @Test fun incomingReplacementCompletesIncomingFileBeforeFailedHandshake() = runBlocking {
        val directory = createTestTempDir("msngr-pre-answer-file")
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint = "11111111-1111-1111-1111-111111111111"
        val heldPackets = CopyOnWriteArrayList<ByteArray>()
        val packetHeld = CompletableDeferred<Unit>()
        lateinit var remote: MsnpP2pSession
        val first = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
        val a = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key"), first,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
        )
        remote = MsnpP2pSession(
            contactEmail, signedInEmail,
            sendPacket = { packet ->
                val v2 = org.aralozkaya.msngr.data.P2pV2Packet.parse(packet)
                if (v2 != null && v2.sessionId != 0L && v2.tfCombination and 6 == 6) {
                    heldPackets += packet
                    packetHeld.complete(Unit)
                } else {
                    first.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                        Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")))
                }
            },
            localPicture = { null }, onDisplayPicture = {},
            localEndpointId = endpoint, remoteEndpointId = machineGuid,
            fileDirectory = { java.io.File(directory, "remote") },
        )
        val second = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val failing = object : MsnpTransport by second {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    second.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint}", "NLN", "0:0")),
                    )
                    heldPackets.forEach { packet ->
                        second.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")))
                    }
                    second.deliver(MsnpCommand("BYE", parameters = listOf(contactEmail)))
                } else {
                    second.send(command)
                }
            }
        }
        val replacement = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), failing,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
            handshakeTimeoutMillis = 1_000,
        )
        try {
            a.connect()
            val bytes = ByteArray(100) { (it * 7).toByte() }
            val file = java.io.File(directory, "tiny.bin").apply { writeBytes(bytes) }
            val id = remote.offerFile(file, "tiny.bin")
            withTimeout(2_000) { while (events.none { it is SwitchboardEvent.FileChanged }) kotlinx.coroutines.delay(5) }
            a.acceptFile(id)
            withTimeout(2_000) { packetHeld.await() }
            a.close()

            assertTrue(runCatching { replacement.connect() }.isFailure)
            assertTrue(replacement.isClosed)
            val complete = events.filterIsInstance<SwitchboardEvent.FileChanged>()
                .firstOrNull { it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete }
                ?.transfer
            assertTrue("Expected completed incoming file before handshake failed", complete != null)
            assertArrayEquals(bytes, java.io.File(complete!!.localPath!!).readBytes())
        } finally {
            a.closeFileTransfers(); replacement.closeFileTransfers(); a.close(); replacement.close()
            remote.closeFileTransfers(); directory.deleteRecursively()
        }
    }

    @Test fun incomingReplacementAppliesOutgoingFileAckBeforeFailedHandshake() = runBlocking {
        val directory = createTestTempDir("msngr-pre-answer-ack")
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val remoteEvents = CopyOnWriteArrayList<org.aralozkaya.msngr.data.FileTransfer>()
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint = "11111111-1111-1111-1111-111111111111"
        val heldAcks = CopyOnWriteArrayList<ByteArray>()
        val ackHeld = CompletableDeferred<Unit>()
        val deliveryConfirmed = CompletableDeferred<Unit>()
        lateinit var remote: MsnpP2pSession
        val first = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = {
            if (ackHeld.isCompleted) deliveryConfirmed.complete(Unit)
            else remote.handle(it)
        })
        val a = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key"), first,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
        )
        remote = MsnpP2pSession(
            contactEmail, signedInEmail,
            sendPacket = { packet ->
                if (remoteEvents.any { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete }) {
                    heldAcks += packet
                    ackHeld.complete(Unit)
                } else {
                    first.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                        Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")))
                }
            },
            localPicture = { null }, onDisplayPicture = {},
            localEndpointId = endpoint, remoteEndpointId = machineGuid,
            fileDirectory = { java.io.File(directory, "remote") }, onFileTransfer = { remoteEvents.add(it) },
        )
        val second = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val failing = object : MsnpTransport by second {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    second.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint}", "NLN", "0:0")),
                    )
                    heldAcks.forEach { packet ->
                        second.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")))
                    }
                    second.deliver(MsnpCommand("BYE", parameters = listOf(contactEmail)))
                } else {
                    second.send(command)
                }
            }
        }
        val replacement = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), failing,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
            handshakeTimeoutMillis = 1_000,
        )
        try {
            a.connect()
            val bytes = ByteArray(100) { (it * 13).toByte() }
            val file = java.io.File(directory, "outgoing.bin").apply { writeBytes(bytes) }
            val id = a.offerFile(file, "outgoing.bin")
            withTimeout(2_000) { while (remoteEvents.none { it.id == id }) kotlinx.coroutines.delay(5) }
            remote.acceptFile(id)
            withTimeout(2_000) { ackHeld.await() }
            // Acquiring V2 sendMutex via a follow-up request proves sendFileData's delivered.await() finished.
            a.pictureSession.requestDisplayPicture(MsnDisplayPicture.create(contactEmail, mockDisplayPictureBytes()))
            withTimeout(2_000) { deliveryConfirmed.await() }
            a.close()
            val preReplacement = events.filterIsInstance<SwitchboardEvent.FileChanged>()
            assertTrue(preReplacement.none { it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete })
            assertTrue(preReplacement.none { it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Failed })

            assertTrue(runCatching { replacement.connect() }.isFailure)
            assertTrue(replacement.isClosed)
            assertTrue(events.filterIsInstance<SwitchboardEvent.FileChanged>()
                .any { it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete })
        } finally {
            a.closeFileTransfers(); replacement.closeFileTransfers(); a.close(); replacement.close()
            remote.closeFileTransfers(); directory.deleteRecursively()
        }
    }

    @Test fun ownSessionPreIroChunkedInkEchoIsDeliveredOnceContactResolves() = runBlocking {
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val ownEchoSender = "$signedInEmail;{11111111-1111-1111-1111-111111111111}"
        val drawing = org.aralozkaya.msngr.protocol.InkDrawing(
            strokes = List(20) { s ->
                org.aralozkaya.msngr.protocol.InkStroke(
                    points = List(15) { p ->
                        org.aralozkaya.msngr.protocol.InkPoint((p * 10 + s).toFloat(), (s * 12 + p).toFloat())
                    },
                )
            },
        )
        val payloads = Msnp18Protocol.inkPayloads(drawing, useGif = true)
        assertTrue("Expected multi-chunk Ink payload, got ${payloads.size}", payloads.size > 1)
        val ordered = object : MsnpTransport by transport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    payloads.forEach { chunk ->
                        transport.deliver(
                            MsnpCommand("MSG", parameters = listOf(ownEchoSender, "Me", chunk.size.toString()), payload = chunk),
                        )
                    }
                    transport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", contactEmail, "NLN", "0:0")),
                    )
                    transport.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                } else {
                    transport.send(command)
                }
            }
        }
        val session = MsnpSwitchboardSession(
            signedInEmail = signedInEmail,
            machineGuid = machineGuid,
            contactEmail = "",
            invitation = SwitchboardInvitation("mock.example", 1864, "own-key", "4242", signedInEmail),
            transport = ordered,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            eventSink = events::add,
            handshakeTimeoutMillis = 1_000,
        )
        try {
            session.connect()
            assertEquals(contactEmail, session.contactEmail)
            assertTrue(events.any { it is SwitchboardEvent.Ink && it.senderEmail == signedInEmail })
        } finally {
            session.close()
        }
    }

    @Test fun incomingReplacementStreamsAcceptedFileWhenOldBoardClosedBeforeAnswer() = runBlocking {
        val directory = createTestTempDir("msngr-pre-answer-accept")
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val remoteEvents = CopyOnWriteArrayList<org.aralozkaya.msngr.data.FileTransfer>()
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint = "11111111-1111-1111-1111-111111111111"
        val heldAcceptPackets = CopyOnWriteArrayList<ByteArray>()
        val acceptHeld = CompletableDeferred<Unit>()
        var holdRemote = false
        var activeTransport: ScriptedSwitchboardTransport? = null
        lateinit var remote: MsnpP2pSession
        val first = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
        activeTransport = first
        val a = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key"), first,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
        )
        remote = MsnpP2pSession(
            contactEmail, signedInEmail,
            sendPacket = { packet ->
                if (holdRemote) {
                    heldAcceptPackets += packet
                    acceptHeld.complete(Unit)
                } else {
                    activeTransport!!.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                        Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")))
                }
            },
            localPicture = { null }, onDisplayPicture = {},
            localEndpointId = endpoint, remoteEndpointId = machineGuid,
            fileDirectory = { java.io.File(directory, "remote") }, onFileTransfer = { remoteEvents.add(it) },
        )
        val second = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
        val delayed = object : MsnpTransport by second {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    second.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint}", "NLN", "0:0")),
                    )
                    heldAcceptPackets.forEach { packet ->
                        second.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")))
                    }
                    kotlinx.coroutines.delay(50)
                    second.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                } else {
                    second.send(command)
                }
            }
        }
        val replacement = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), delayed,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
            handshakeTimeoutMillis = 2_000,
        )
        try {
            a.connect()
            val bytes = ByteArray(1_500) { (it * 19).toByte() }
            val file = java.io.File(directory, "send-after-close.bin").apply { writeBytes(bytes) }
            val id = a.offerFile(file, "send-after-close.bin")
            withTimeout(2_000) { while (remoteEvents.none { it.id == id }) kotlinx.coroutines.delay(5) }
            holdRemote = true
            remote.acceptFile(id)
            withTimeout(2_000) { acceptHeld.await() }
            a.close()

            holdRemote = false
            activeTransport = second
            replacement.connect()
            withTimeout(5_000) {
                while (remoteEvents.none { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete } ||
                    events.filterIsInstance<SwitchboardEvent.FileChanged>().none {
                        it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete
                    }) {
                    kotlinx.coroutines.delay(10)
                }
            }
            val received = remoteEvents.last { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete }
            assertArrayEquals(bytes, java.io.File(received.localPath!!).readBytes())
        } finally {
            a.closeFileTransfers(); replacement.closeFileTransfers(); a.close(); replacement.close()
            remote.closeFileTransfers(); directory.deleteRecursively()
        }
    }

    @Test fun incomingReplacementDoesNotOverwriteNewerEndpointBindingOnAnswer() = runBlocking {
        val directory = createTestTempDir("msngr-endpoint-version")
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint1 = "11111111-1111-1111-1111-111111111111"
        val endpoint2 = "22222222-2222-2222-2222-222222222222"
        val establishedTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val establishedEvents = CopyOnWriteArrayList<SwitchboardEvent>()
        val established = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key"), establishedTransport,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), establishedEvents::add,
            remoteEndpointId = endpoint1, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
        )
        val answering = CompletableDeferred<Unit>()
        val releaseAns = CompletableDeferred<Unit>()
        val replacementTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        lateinit var routePacket1: ByteArray
        val waiting = object : MsnpTransport by replacementTransport {
            private var receiveCount = 0
            private var ansTransactionId: Int? = null

            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    ansTransactionId = command.transactionId
                    replacementTransport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint1}", "NLN", "0:0")),
                    )
                    replacementTransport.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint1}"), payload =
                            Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", routePacket1, "$contactEmail;{$endpoint1}")),
                    )
                } else {
                    replacementTransport.send(command)
                }
            }

            override suspend fun receive(): MsnpCommand {
                val index = ++receiveCount
                if (index == 3) {
                    answering.complete(Unit)
                    releaseAns.await()
                    return MsnpCommand("ANS", ansTransactionId, listOf("OK"))
                }
                return replacementTransport.receive()
            }
        }
        val replacement = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), waiting,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
            remoteEndpointId = endpoint1, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
            handshakeTimeoutMillis = 2_000,
        )
        try {
            established.connect()
            val file = java.io.File(directory, "route.bin").apply { writeBytes(ByteArray(32) { it.toByte() }) }
            established.offerFile(file, "route.bin")
            val sessionId = withTimeout(2_000) {
                while (true) {
                    val inviteBody = establishedTransport.sent
                        .filter { it.verb == "MSG" }
                        .mapNotNull { cmd -> (parseSwitchboardMime(cmd.payload!!) as? SwitchboardMimeMessage.P2p)?.bytes }
                        .mapNotNull { org.aralozkaya.msngr.data.P2pV2Packet.parse(it)?.body }
                        .fold(byteArrayOf()) { acc, b -> acc + b }
                        .toString(Charsets.UTF_8)
                    val match = Regex("SessionID:\\s*(\\d+)").find(inviteBody)
                    if (match != null) return@withTimeout match.groupValues[1].toLong()
                    kotlinx.coroutines.delay(5)
                }
                error("Unreachable")
            }
            routePacket1 = org.aralozkaya.msngr.data.P2pV2Packet(
                operationCode = 0, identifier = 10, sessionId = sessionId, tfCombination = 0, body = byteArrayOf(0),
            ).encode()
            val routePacket2 = org.aralozkaya.msngr.data.P2pV2Packet(
                operationCode = 0, identifier = 11, sessionId = sessionId, tfCombination = 0, body = byteArrayOf(0),
            ).encode()

            val connecting = async { replacement.connect() }
            withTimeout(2_000) { answering.await() }

            establishedTransport.deliver(
                MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint2}"), payload =
                    Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", routePacket2, "$contactEmail;{$endpoint2}")),
            )
            establishedTransport.deliver(message(Msnp18Protocol.textPayload("checkpoint")))
            withTimeout(2_000) {
                while (!establishedEvents.contains(SwitchboardEvent.Text(contactEmail, "checkpoint"))) {
                    kotlinx.coroutines.delay(5)
                }
            }
            val beforeEstablishedMsgs = establishedTransport.sent.count { it.verb == "MSG" }
            val beforeReplacementMsgs = replacementTransport.sent.count { it.verb == "MSG" }
            releaseAns.complete(Unit)
            connecting.await()

            val picture = MsnDisplayPicture.create(contactEmail, mockDisplayPictureBytes())
            established.pictureSession.requestDisplayPicture(picture)
            withTimeout(2_000) {
                while (establishedTransport.sent.count { it.verb == "MSG" } == beforeEstablishedMsgs) {
                    kotlinx.coroutines.delay(5)
                }
            }
            val latest = establishedTransport.sent.last { it.verb == "MSG" }
            val parsed = parseSwitchboardMime(latest.payload!!) as SwitchboardMimeMessage.P2p
            assertTrue("Expected destination $endpoint2, got ${parsed.destination}",
                parsed.destination?.contains(endpoint2, ignoreCase = true) == true)
            assertEquals(beforeReplacementMsgs, replacementTransport.sent.count { it.verb == "MSG" })
        } finally {
            releaseAns.complete(Unit)
            established.closeFileTransfers(); replacement.closeFileTransfers()
            established.close(); replacement.close(); directory.deleteRecursively()
        }
    }

    @Test fun failedHandshakePreAnswerVoiceClipOfferDoesNotBlockRetryOnNextBoard() = runBlocking {
        val wavBytes = javaClass.getResourceAsStream("/voice-clips/native-siren.wav")!!.use { it.readBytes() }
        val clip = MsnDisplayPicture.create(contactEmail, wavBytes, org.aralozkaya.msngr.protocol.MsnVoiceClip.OBJECT_TYPE)
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val peer = MsnpP2pSession(signedInEmail, contactEmail, {}, { null }, {})
        val failedTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val failing = object : MsnpTransport by failedTransport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    failedTransport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", contactEmail, "NLN", "0:0")),
                    )
                    failedTransport.deliver(message(Msnp18Protocol.voiceClipPayload(clip)))
                    failedTransport.deliver(MsnpCommand("BYE", parameters = listOf(contactEmail)))
                } else {
                    failedTransport.send(command)
                }
            }
        }
        val failedBoard = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key", "1", contactEmail), failing,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            sharedPictureSession = peer, handshakeTimeoutMillis = 1_000,
        )
        val healthyTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val healthyBoard = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key", "2", contactEmail), healthyTransport,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            sharedPictureSession = peer, handshakeTimeoutMillis = 1_000,
        )
        try {
            assertTrue(runCatching { failedBoard.connect() }.isFailure)
            assertTrue(events.any { it is SwitchboardEvent.VoiceClipOffered })
            healthyBoard.connect()
            healthyTransport.deliver(message(Msnp18Protocol.voiceClipPayload(clip)))
            withTimeout(2_000) {
                while (healthyTransport.sent.none { it.verb == "MSG" }) kotlinx.coroutines.delay(5)
            }
            assertTrue(healthyTransport.sent.any { it.verb == "MSG" })
        } finally {
            failedBoard.close(); healthyBoard.close()
        }
    }

    @Test fun replacementFallbackSurvivesCurrentOwnerRefreshAndClosing() = runBlocking {
        val boardAOwner = Any()
        val boardBOwner = Any()
        var boardAActive = true
        var boardBActive = true
        val sentOnA = CopyOnWriteArrayList<ByteArray>()
        val sentOnB = CopyOnWriteArrayList<ByteArray>()
        val peer = MsnpP2pSession(
            localEmail = signedInEmail,
            remoteEmail = contactEmail,
            sendPacket = { sentOnA += it },
            localPicture = { null },
            onDisplayPicture = {},
            sendPacketActive = { boardAActive },
        )
        peer.bindPacketSender(boardAOwner, contactEmail, { sentOnA += it }, { boardAActive })
        val bSeq = peer.registerFallbackPacketSender(boardBOwner, contactEmail, { sentOnB += it }, { boardBActive })
        // Board A refreshes its own binding before B completes ANS.
        peer.bindPacketSender(boardAOwner, contactEmail, { sentOnA += it }, { boardAActive })
        peer.promotePacketSender(boardBOwner, contactEmail, bSeq, { sentOnB += it }, { boardBActive })

        // Board A closes without any new inbound packet on B.
        boardAActive = false
        val picture = MsnDisplayPicture.create(contactEmail, mockDisplayPictureBytes())
        peer.requestDisplayPicture(picture)
        assertTrue("Expected outbound send to fall back to ready board B after A closed", sentOnB.isNotEmpty())
        assertTrue("Expected no send on closed board A", sentOnA.isEmpty())
    }

    @Test fun deferredVoiceClipFetchDoesNotBlockFileAckOrOverwriteNewerEndpoint() = runBlocking {
        val directory = createTestTempDir("msngr-deferred-fetch")
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint1 = "11111111-1111-1111-1111-111111111111"
        val endpoint2 = "22222222-2222-2222-2222-222222222222"
        val wavBytes = javaClass.getResourceAsStream("/voice-clips/native-siren.wav")!!.use { it.readBytes() }
        val clip = MsnDisplayPicture.create(contactEmail, wavBytes, org.aralozkaya.msngr.protocol.MsnVoiceClip.OBJECT_TYPE)
        val establishedEvents = CopyOnWriteArrayList<SwitchboardEvent>()
        val establishedTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val established = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key"), establishedTransport,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), establishedEvents::add,
            remoteEndpointId = endpoint1, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
        )
        val answering = CompletableDeferred<Unit>()
        val releaseAns = CompletableDeferred<Unit>()
        val replacementTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        lateinit var routePacket1: ByteArray
        val waiting = object : MsnpTransport by replacementTransport {
            private var receiveCount = 0
            private var ansTransactionId: Int? = null
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    ansTransactionId = command.transactionId
                    replacementTransport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint1}", "NLN", "0:0")),
                    )
                    replacementTransport.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint1}"), payload =
                            Msnp18Protocol.voiceClipPayload(clip)),
                    )
                    replacementTransport.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint1}"), payload =
                            Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", routePacket1, "$contactEmail;{$endpoint1}")),
                    )
                } else {
                    replacementTransport.send(command)
                }
            }
            override suspend fun receive(): MsnpCommand {
                val index = ++receiveCount
                if (index == 4) {
                    answering.complete(Unit)
                    releaseAns.await()
                    return MsnpCommand("ANS", ansTransactionId, listOf("OK"))
                }
                return replacementTransport.receive()
            }
        }
        val replacement = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), waiting,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            remoteEndpointId = endpoint1, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
            handshakeTimeoutMillis = 2_000,
        )
        try {
            established.connect()
            val file = java.io.File(directory, "xfer.bin").apply { writeBytes(ByteArray(32) { it.toByte() }) }
            established.offerFile(file, "xfer.bin")
            val sessionId = withTimeout(2_000) {
                while (true) {
                    val inviteBody = establishedTransport.sent
                        .filter { it.verb == "MSG" }
                        .mapNotNull { cmd -> (parseSwitchboardMime(cmd.payload!!) as? SwitchboardMimeMessage.P2p)?.bytes }
                        .mapNotNull { org.aralozkaya.msngr.data.P2pV2Packet.parse(it)?.body }
                        .fold(byteArrayOf()) { acc, b -> acc + b }
                        .toString(Charsets.UTF_8)
                    val match = Regex("SessionID:\\s*(\\d+)").find(inviteBody)
                    if (match != null) return@withTimeout match.groupValues[1].toLong()
                    kotlinx.coroutines.delay(5)
                }
                error("Unreachable")
            }
            routePacket1 = org.aralozkaya.msngr.data.P2pV2Packet(
                operationCode = 0, identifier = 20, sessionId = sessionId, tfCombination = 0, body = byteArrayOf(0),
            ).encode()
            val routePacket2 = org.aralozkaya.msngr.data.P2pV2Packet(
                operationCode = 0, identifier = 21, sessionId = sessionId, tfCombination = 0, body = byteArrayOf(0),
            ).encode()

            val connecting = async { replacement.connect() }
            withTimeout(2_000) { answering.await() }
            establishedTransport.deliver(
                MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint2}"), payload =
                    Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", routePacket2, "$contactEmail;{$endpoint2}")),
            )
            establishedTransport.deliver(message(Msnp18Protocol.textPayload("bound-endpoint2")))
            withTimeout(2_000) {
                while (!establishedEvents.contains(SwitchboardEvent.Text(contactEmail, "bound-endpoint2"))) {
                    kotlinx.coroutines.delay(5)
                }
            }
            releaseAns.complete(Unit)
            connecting.await()
            withTimeout(2_000) {
                while (replacementTransport.sent.none { it.verb == "MSG" }) kotlinx.coroutines.delay(5)
            }
            // Verify deferred fetch did not overwrite endpoint2 binding on established board.
            val beforeCount = establishedTransport.sent.count { it.verb == "MSG" }
            val picture = MsnDisplayPicture.create(contactEmail, mockDisplayPictureBytes())
            established.pictureSession.requestDisplayPicture(picture)
            withTimeout(2_000) {
                while (establishedTransport.sent.count { it.verb == "MSG" } == beforeCount) kotlinx.coroutines.delay(5)
            }
            val latest = establishedTransport.sent.last { it.verb == "MSG" }
            val parsed = parseSwitchboardMime(latest.payload!!) as SwitchboardMimeMessage.P2p
            assertTrue("Expected newer endpoint $endpoint2, got ${parsed.destination}",
                parsed.destination?.contains(endpoint2, ignoreCase = true) == true)
            assertTrue(events.any { it is SwitchboardEvent.VoiceClipOffered })
        } finally {
            releaseAns.complete(Unit)
            established.closeFileTransfers(); replacement.closeFileTransfers()
            established.close(); replacement.close(); directory.deleteRecursively()
        }
    }

    @Test fun deferredVoiceClipFetchDoesNotDeadlockAcceptedFileTransferOnV2() = runBlocking {
        val directory = createTestTempDir("msngr-deferred-fetch-ack")
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val remoteEvents = CopyOnWriteArrayList<org.aralozkaya.msngr.data.FileTransfer>()
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint = "11111111-1111-1111-1111-111111111111"
        val wavBytes = javaClass.getResourceAsStream("/voice-clips/native-siren.wav")!!.use { it.readBytes() }
        val clip = MsnDisplayPicture.create(contactEmail, wavBytes, org.aralozkaya.msngr.protocol.MsnVoiceClip.OBJECT_TYPE)
        val heldAcceptPackets = CopyOnWriteArrayList<ByteArray>()
        val acceptHeld = CompletableDeferred<Unit>()
        var holdRemote = false
        var activeTransport: ScriptedSwitchboardTransport? = null
        lateinit var remote: MsnpP2pSession
        val first = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
        activeTransport = first
        val a = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key"), first,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
        )
        remote = MsnpP2pSession(
            contactEmail, signedInEmail,
            sendPacket = { packet ->
                if (holdRemote) {
                    heldAcceptPackets += packet
                    acceptHeld.complete(Unit)
                } else {
                    activeTransport!!.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                        Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")))
                }
            },
            localPicture = { null }, onDisplayPicture = {},
            localEndpointId = endpoint, remoteEndpointId = machineGuid,
            fileDirectory = { java.io.File(directory, "remote") }, onFileTransfer = { remoteEvents.add(it) },
        )
        val second = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
        val delayed = object : MsnpTransport by second {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    second.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint}", "NLN", "0:0")),
                    )
                    second.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.voiceClipPayload(clip)),
                    )
                    heldAcceptPackets.forEach { packet ->
                        second.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")))
                    }
                    kotlinx.coroutines.delay(50)
                    second.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                } else {
                    second.send(command)
                }
            }
        }
        val replacement = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), delayed,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
            handshakeTimeoutMillis = 2_000,
        )
        try {
            a.connect()
            val bytes = ByteArray(1_500) { (it * 29).toByte() }
            val file = java.io.File(directory, "ack-deadlock.bin").apply { writeBytes(bytes) }
            val id = a.offerFile(file, "ack-deadlock.bin")
            withTimeout(2_000) { while (remoteEvents.none { it.id == id }) kotlinx.coroutines.delay(5) }
            holdRemote = true
            remote.acceptFile(id)
            withTimeout(2_000) { acceptHeld.await() }
            a.close()

            holdRemote = false
            activeTransport = second
            replacement.connect()
            withTimeout(5_000) {
                while (remoteEvents.none { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete } ||
                    events.filterIsInstance<SwitchboardEvent.FileChanged>().none {
                        it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete
                    }) {
                    kotlinx.coroutines.delay(10)
                }
            }
            val received = remoteEvents.last { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete }
            assertArrayEquals(bytes, java.io.File(received.localPath!!).readBytes())
            withTimeout(2_000) {
                while (second.sent.none { cmd ->
                    if (cmd.verb != "MSG") return@none false
                    val p2p = (parseSwitchboardMime(cmd.payload ?: return@none false) as? SwitchboardMimeMessage.P2p) ?: return@none false
                    val text = org.aralozkaya.msngr.data.P2pV2Packet.parse(p2p.bytes)?.body?.toString(Charsets.UTF_8) ?: return@none false
                    val context = Regex("Context:\\s*([A-Za-z0-9+/=]+)").find(text)?.groupValues?.get(1) ?: return@none false
                    runCatching { String(java.util.Base64.getDecoder().decode(context), Charsets.UTF_8).contains(clip.sha1d) }.getOrDefault(false)
                }) kotlinx.coroutines.delay(5)
            }
        } finally {
            a.closeFileTransfers(); replacement.closeFileTransfers(); a.close(); replacement.close()
            remote.closeFileTransfers(); directory.deleteRecursively()
        }
    }

    @Test fun silentReplacementWithoutObservedRouteDoesNotOverrideNewerEndpoint() = runBlocking {
        val directory = createTestTempDir("msngr-silent-replacement")
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint1 = "11111111-1111-1111-1111-111111111111"
        val endpoint2 = "22222222-2222-2222-2222-222222222222"
        val establishedEvents = CopyOnWriteArrayList<SwitchboardEvent>()
        val establishedTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val established = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key"), establishedTransport,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), establishedEvents::add,
            remoteEndpointId = endpoint1, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
        )
        val answering = CompletableDeferred<Unit>()
        val releaseAns = CompletableDeferred<Unit>()
        val replacementTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val waiting = object : MsnpTransport by replacementTransport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    answering.complete(Unit)
                    releaseAns.await()
                }
                replacementTransport.send(command)
            }
        }
        try {
            established.connect()
            val file = java.io.File(directory, "silent.bin").apply { writeBytes(ByteArray(32) { it.toByte() }) }
            established.offerFile(file, "silent.bin")
            val sessionId = withTimeout(2_000) {
                while (true) {
                    val inviteBody = establishedTransport.sent
                        .filter { it.verb == "MSG" }
                        .mapNotNull { cmd -> (parseSwitchboardMime(cmd.payload!!) as? SwitchboardMimeMessage.P2p)?.bytes }
                        .mapNotNull { org.aralozkaya.msngr.data.P2pV2Packet.parse(it)?.body }
                        .fold(byteArrayOf()) { acc, b -> acc + b }
                        .toString(Charsets.UTF_8)
                    val match = Regex("SessionID:\\s*(\\d+)").find(inviteBody)
                    if (match != null) return@withTimeout match.groupValues[1].toLong()
                    kotlinx.coroutines.delay(5)
                }
                error("Unreachable")
            }
            val replacement = MsnpSwitchboardSession(
                signedInEmail, machineGuid, contactEmail,
                SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), waiting,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
                remoteEndpointId = endpoint1, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                handshakeTimeoutMillis = 2_000,
            )
            try {
                val connecting = async { replacement.connect() }
                withTimeout(2_000) { answering.await() }
                val routePacket2 = org.aralozkaya.msngr.data.P2pV2Packet(
                    operationCode = 0, identifier = 30, sessionId = sessionId, tfCombination = 0, body = byteArrayOf(0),
                ).encode()
                establishedTransport.deliver(
                    MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint2}"), payload =
                        Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", routePacket2, "$contactEmail;{$endpoint2}")),
                )
                establishedTransport.deliver(message(Msnp18Protocol.textPayload("silent-checkpoint")))
                withTimeout(2_000) {
                    while (!establishedEvents.contains(SwitchboardEvent.Text(contactEmail, "silent-checkpoint"))) {
                        kotlinx.coroutines.delay(5)
                    }
                }
                val beforeEstablished = establishedTransport.sent.count { it.verb == "MSG" }
                val beforeReplacement = replacementTransport.sent.count { it.verb == "MSG" }
                releaseAns.complete(Unit)
                connecting.await()

                established.pictureSession.requestDisplayPicture(MsnDisplayPicture.create(contactEmail, mockDisplayPictureBytes()))
                withTimeout(2_000) {
                    while (establishedTransport.sent.count { it.verb == "MSG" } == beforeEstablished) kotlinx.coroutines.delay(5)
                }
                val latest = establishedTransport.sent.last { it.verb == "MSG" }
                val parsed = parseSwitchboardMime(latest.payload!!) as SwitchboardMimeMessage.P2p
                assertTrue("Expected newer endpoint $endpoint2, got ${parsed.destination}",
                    parsed.destination?.contains(endpoint2, ignoreCase = true) == true)
                assertEquals(beforeReplacement, replacementTransport.sent.count { it.verb == "MSG" })
            } finally {
                releaseAns.complete(Unit)
                replacement.closeFileTransfers(); replacement.close()
            }
        } finally {
            established.closeFileTransfers(); established.close(); directory.deleteRecursively()
        }
    }

    @Test fun deferredWinkFetchDoesNotOverwriteNewerWinkRetryPeer() = runBlocking {
        val endpoint1 = "11111111-1111-1111-1111-111111111111"
        val endpoint2 = "22222222-2222-2222-2222-222222222222"
        val wink1 = MsnDisplayPicture.create(contactEmail, ByteArray(64) { 1 }, 8)
        val wink2 = MsnDisplayPicture.create(contactEmail, ByteArray(64) { 2 }, 8)
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val waiting = object : MsnpTransport by transport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    transport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint1}", "NLN", "0:0")),
                    )
                    org.aralozkaya.msngr.protocol.MsnWink.payloads(wink1).forEach { payload ->
                        transport.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint1}"), payload = payload))
                    }
                    transport.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                } else {
                    transport.send(command)
                }
            }
        }
        val session = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "wink-key", "4242", contactEmail), waiting,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
            remoteEndpointId = endpoint1, acceptWink = { true }, handshakeTimeoutMillis = 2_000,
        )
        try {
            session.connect()
            org.aralozkaya.msngr.protocol.MsnWink.payloads(wink2).forEach { payload ->
                transport.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint2}"), payload = payload))
            }
            withTimeout(2_000) {
                while (transport.sent.none { cmd ->
                    if (cmd.verb != "MSG") return@none false
                    val p2p = (parseSwitchboardMime(cmd.payload ?: return@none false) as? SwitchboardMimeMessage.P2p) ?: return@none false
                    val text = org.aralozkaya.msngr.data.P2pV2Packet.parse(p2p.bytes)?.body?.toString(Charsets.UTF_8) ?: return@none false
                    val context = Regex("Context:\\s*([A-Za-z0-9+/=]+)").find(text)?.groupValues?.get(1) ?: return@none false
                    runCatching { String(java.util.Base64.getDecoder().decode(context), Charsets.UTF_8).contains(wink2.sha1d) }.getOrDefault(false)
                }) kotlinx.coroutines.delay(5)
            }
            val beforeRetry = transport.sent.size
            session.retryWink(wink2)
            val retryMsg = withTimeout(2_000) {
                while (true) {
                    val found = transport.sent.drop(beforeRetry).firstOrNull { it.isP2pRequestFor(wink2.sha1d) }
                    if (found != null) return@withTimeout found
                    kotlinx.coroutines.delay(5)
                }
                error("Unreachable")
            }
            val parsed = parseSwitchboardMime(retryMsg.payload!!) as SwitchboardMimeMessage.P2p
            assertTrue("Expected retry destination $endpoint2, got ${parsed.destination}",
                parsed.destination?.contains(endpoint2, ignoreCase = true) == true)
        } finally {
            session.close()
        }
    }

    @Test fun concurrentObjectRequestsForSameHashSendSingleInvite() = runBlocking {
        val picture = MsnDisplayPicture.create(contactEmail, mockDisplayPictureBytes())
        for (remoteEndpoint in listOf(null, "11111111-1111-1111-1111-111111111111")) {
            val inviteCount = java.util.concurrent.atomic.AtomicInteger(0)
            val start = CompletableDeferred<Unit>()
            val peer = MsnpP2pSession(
                localEmail = signedInEmail,
                remoteEmail = contactEmail,
                sendPacket = { packet ->
                    val body = org.aralozkaya.msngr.data.P2pV2Packet.parse(packet)?.body
                        ?: if (packet.size >= 52) {
                            val len = java.nio.ByteBuffer.wrap(packet, 24, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                            if (len >= 0 && 48 + len + 4 == packet.size) packet.copyOfRange(48, 48 + len) else byteArrayOf()
                        } else byteArrayOf()
                    if (body.toString(Charsets.UTF_8).startsWith("INVITE ")) inviteCount.incrementAndGet()
                    kotlinx.coroutines.delay(15)
                },
                localPicture = { null },
                onDisplayPicture = {},
                localEndpointId = machineGuid,
                remoteEndpointId = remoteEndpoint,
            )
            val jobs = (1..12).map {
                async(Dispatchers.Default) {
                    start.await()
                    peer.requestDisplayPicture(picture)
                }
            }
            start.complete(Unit)
            jobs.forEach { it.await() }
            assertEquals("Expected exactly 1 INVITE for remoteEndpoint=$remoteEndpoint", 1, inviteCount.get())
        }
    }

    @Test fun unsentQueuedFileChunkHandsOffToFallbackReplacementWhenOldBoardCloses() = runBlocking {
        val directory = createTestTempDir("msngr-unsent-handoff")
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val remoteEvents = CopyOnWriteArrayList<org.aralozkaya.msngr.data.FileTransfer>()
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint = "11111111-1111-1111-1111-111111111111"
        val holdMutexStarted = CompletableDeferred<Unit>()
        val releaseMutex = CompletableDeferred<Unit>()
        val firstChunkQueuedOnOld = CompletableDeferred<Unit>()
        val replacementAnswering = CompletableDeferred<Unit>()
        val releaseReplacementAns = CompletableDeferred<Unit>()
        lateinit var remote: MsnpP2pSession
        var activeTransport: ScriptedSwitchboardTransport? = null
        val oldFileDataSent = java.util.concurrent.atomic.AtomicInteger(0)

        val first = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
        val holdingFirst = object : MsnpTransport by first {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "MSG") {
                    val mime = parseSwitchboardMime(command.payload ?: return)
                    if (mime is SwitchboardMimeMessage.Text && mime.value == "hold-send-mutex") {
                        holdMutexStarted.complete(Unit)
                        releaseMutex.await()
                    } else if (mime is SwitchboardMimeMessage.P2p && org.aralozkaya.msngr.data.isFileDataP2pPacket(mime.bytes)) {
                        oldFileDataSent.incrementAndGet()
                    }
                }
                first.send(command)
            }
        }
        val second = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
        val waitingSecond = object : MsnpTransport by second {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    replacementAnswering.complete(Unit)
                    releaseReplacementAns.await()
                }
                second.send(command)
            }
        }
        val oldBoard = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "old-key"), holdingFirst,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
            handshakeTimeoutMillis = 2_000,
            onP2pPacketQueued = { bytes ->
                if (org.aralozkaya.msngr.data.isFileDataP2pPacket(bytes)) firstChunkQueuedOnOld.complete(Unit)
            },
        )
        var replacement: MsnpSwitchboardSession? = null
        activeTransport = first
        remote = MsnpP2pSession(
            contactEmail, signedInEmail,
            sendPacket = { packet ->
                activeTransport?.deliver(
                    MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                        Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")),
                )
            },
            localPicture = { null }, onDisplayPicture = {},
            localEndpointId = endpoint, remoteEndpointId = machineGuid,
            fileDirectory = { java.io.File(directory, "remote") }, onFileTransfer = { remoteEvents.add(it) },
        )
        try {
            oldBoard.connect()
            val bytes = ByteArray(4_500) { (it * 31).toByte() }
            val file = java.io.File(directory, "handoff.bin").apply { writeBytes(bytes) }
            val id = oldBoard.offerFile(file, "handoff.bin")
            withTimeout(2_000) { while (remoteEvents.none { it.id == id }) kotlinx.coroutines.delay(5) }

            val holdJob = async { oldBoard.sendText("hold-send-mutex") }
            withTimeout(2_000) { holdMutexStarted.await() }

            remote.acceptFile(id)
            withTimeout(2_000) { firstChunkQueuedOnOld.await() }
            assertEquals(0, oldFileDataSent.get())

            // Construct replacement after oldBoard.connect() initialized the shared peer so it registers as fallback.
            val created = MsnpSwitchboardSession(
                signedInEmail, machineGuid, contactEmail,
                SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), waitingSecond,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                handshakeTimeoutMillis = 2_000,
            )
            replacement = created
            val connecting = async { created.connect() }
            withTimeout(2_000) { replacementAnswering.await() }

            activeTransport = second
            oldBoard.close()
            releaseMutex.complete(Unit)
            runCatching { holdJob.await() }
            releaseReplacementAns.complete(Unit)
            connecting.await()

            withTimeout(5_000) {
                while (remoteEvents.none { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete } ||
                    events.filterIsInstance<SwitchboardEvent.FileChanged>().none {
                        it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete
                    }) {
                    kotlinx.coroutines.delay(10)
                }
            }
            assertEquals(0, oldFileDataSent.get())
            val received = remoteEvents.last { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete }
            assertArrayEquals(bytes, java.io.File(received.localPath!!).readBytes())
        } finally {
            releaseMutex.complete(Unit)
            releaseReplacementAns.complete(Unit)
            oldBoard.closeFileTransfers(); replacement?.closeFileTransfers()
            oldBoard.close(); replacement?.close(); remote.closeFileTransfers()
            directory.deleteRecursively()
        }
    }

    @Test fun fileChunksStageOnConnectingReplacementSurvivingOldBoardCloseAndFallbackOnFailedHandshake() = runBlocking {
        // Subtest A: retiring old board closes while replacement is still answering ANS.
        run {
            val directory = createTestTempDir("msngr-stage-close-old")
            val events = CopyOnWriteArrayList<SwitchboardEvent>()
            val remoteEvents = CopyOnWriteArrayList<org.aralozkaya.msngr.data.FileTransfer>()
            val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
            val endpoint = "11111111-1111-1111-1111-111111111111"
            val oldFileDataSent = java.util.concurrent.atomic.AtomicInteger(0)
            val replacementAnswering = CompletableDeferred<Unit>()
            val releaseReplacementAns = CompletableDeferred<Unit>()
            val firstChunkQueuedOnReplacement = CompletableDeferred<Unit>()
            lateinit var remote: MsnpP2pSession
            var activeTransport: ScriptedSwitchboardTransport? = null

            val first = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
            val countingFirst = object : MsnpTransport by first {
                override suspend fun send(command: MsnpCommand) {
                    if (command.verb == "MSG") {
                        val mime = parseSwitchboardMime(command.payload ?: return)
                        if (mime is SwitchboardMimeMessage.P2p && org.aralozkaya.msngr.data.isFileDataP2pPacket(mime.bytes)) {
                            oldFileDataSent.incrementAndGet()
                        }
                    }
                    first.send(command)
                }
            }
            val second = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
            val waitingSecond = object : MsnpTransport by second {
                override suspend fun send(command: MsnpCommand) {
                    if (command.verb == "ANS") {
                        replacementAnswering.complete(Unit)
                        releaseReplacementAns.await()
                    }
                    second.send(command)
                }
            }
            activeTransport = first
            remote = MsnpP2pSession(
                contactEmail, signedInEmail,
                sendPacket = { packet ->
                    activeTransport?.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")),
                    )
                },
                localPicture = { null }, onDisplayPicture = {},
                localEndpointId = endpoint, remoteEndpointId = machineGuid,
                fileDirectory = { java.io.File(directory, "remote") }, onFileTransfer = { remoteEvents.add(it) },
            )
            val oldBoard = MsnpSwitchboardSession(
                signedInEmail, machineGuid, contactEmail,
                SwitchboardInvitation("mock.example", 1864, "old-key"), countingFirst,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                handshakeTimeoutMillis = 2_000,
            )
            var replacement: MsnpSwitchboardSession? = null
            try {
                oldBoard.connect()
                val bytes = ByteArray(4_500) { (it * 37).toByte() }
                val file = java.io.File(directory, "staged.bin").apply { writeBytes(bytes) }
                val id = oldBoard.offerFile(file, "staged.bin")
                withTimeout(2_000) { while (remoteEvents.none { it.id == id }) kotlinx.coroutines.delay(5) }

                val created = MsnpSwitchboardSession(
                    signedInEmail, machineGuid, contactEmail,
                    SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), waitingSecond,
                    CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                    remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                    handshakeTimeoutMillis = 2_000,
                    onP2pPacketQueued = { chunk ->
                        if (org.aralozkaya.msngr.data.isFileDataP2pPacket(chunk)) firstChunkQueuedOnReplacement.complete(Unit)
                    },
                )
                replacement = created
                val connecting = async { created.connect() }
                withTimeout(2_000) { replacementAnswering.await() }

                remote.acceptFile(id)
                withTimeout(2_000) { firstChunkQueuedOnReplacement.await() }
                assertEquals(0, oldFileDataSent.get())

                activeTransport = second
                oldBoard.close()
                releaseReplacementAns.complete(Unit)
                connecting.await()

                withTimeout(5_000) {
                    while (remoteEvents.none { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete } ||
                        events.filterIsInstance<SwitchboardEvent.FileChanged>().none {
                            it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete
                        }) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                assertEquals(0, oldFileDataSent.get())
                val received = remoteEvents.last { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete }
                assertArrayEquals(bytes, java.io.File(received.localPath!!).readBytes())
            } finally {
                releaseReplacementAns.complete(Unit)
                oldBoard.closeFileTransfers(); replacement?.closeFileTransfers()
                oldBoard.close(); replacement?.close(); remote.closeFileTransfers()
                directory.deleteRecursively()
            }
        }

        // Subtest B: connecting replacement fails ANS with BYE, so staged chunk falls back to live old board.
        run {
            val directory = createTestTempDir("msngr-stage-fail-replacement")
            val events = CopyOnWriteArrayList<SwitchboardEvent>()
            val remoteEvents = CopyOnWriteArrayList<org.aralozkaya.msngr.data.FileTransfer>()
            val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
            val endpoint = "11111111-1111-1111-1111-111111111111"
            val replacementAnswering = CompletableDeferred<Unit>()
            val releaseReplacementAns = CompletableDeferred<Unit>()
            val firstChunkQueuedOnReplacement = CompletableDeferred<Unit>()
            lateinit var remote: MsnpP2pSession
            val first = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
            val second = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
            val failingSecond = object : MsnpTransport by second {
                override suspend fun send(command: MsnpCommand) {
                    if (command.verb == "ANS") {
                        replacementAnswering.complete(Unit)
                        releaseReplacementAns.await()
                        second.deliver(MsnpCommand("BYE", parameters = listOf(contactEmail)))
                    } else {
                        second.send(command)
                    }
                }
            }
            remote = MsnpP2pSession(
                contactEmail, signedInEmail,
                sendPacket = { packet ->
                    first.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")),
                    )
                },
                localPicture = { null }, onDisplayPicture = {},
                localEndpointId = endpoint, remoteEndpointId = machineGuid,
                fileDirectory = { java.io.File(directory, "remote") }, onFileTransfer = { remoteEvents.add(it) },
            )
            val oldBoard = MsnpSwitchboardSession(
                signedInEmail, machineGuid, contactEmail,
                SwitchboardInvitation("mock.example", 1864, "old-key"), first,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                handshakeTimeoutMillis = 2_000,
            )
            var replacement: MsnpSwitchboardSession? = null
            try {
                oldBoard.connect()
                val bytes = ByteArray(4_500) { (it * 41).toByte() }
                val file = java.io.File(directory, "fallback.bin").apply { writeBytes(bytes) }
                val id = oldBoard.offerFile(file, "fallback.bin")
                withTimeout(2_000) { while (remoteEvents.none { it.id == id }) kotlinx.coroutines.delay(5) }

                val created = MsnpSwitchboardSession(
                    signedInEmail, machineGuid, contactEmail,
                    SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), failingSecond,
                    CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                    remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                    handshakeTimeoutMillis = 2_000,
                    onP2pPacketQueued = { chunk ->
                        if (org.aralozkaya.msngr.data.isFileDataP2pPacket(chunk)) firstChunkQueuedOnReplacement.complete(Unit)
                    },
                )
                replacement = created
                val connecting = async { runCatching { created.connect() } }
                withTimeout(2_000) { replacementAnswering.await() }

                remote.acceptFile(id)
                withTimeout(2_000) { firstChunkQueuedOnReplacement.await() }

                releaseReplacementAns.complete(Unit)
                assertTrue(connecting.await().isFailure)

                withTimeout(5_000) {
                    while (remoteEvents.none { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete } ||
                        events.filterIsInstance<SwitchboardEvent.FileChanged>().none {
                            it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete
                        }) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                val received = remoteEvents.last { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete }
                assertArrayEquals(bytes, java.io.File(received.localPath!!).readBytes())
            } finally {
                releaseReplacementAns.complete(Unit)
                oldBoard.closeFileTransfers(); replacement?.closeFileTransfers()
                oldBoard.close(); replacement?.close(); remote.closeFileTransfers()
                directory.deleteRecursively()
            }
        }
    }

    @Test fun writeAwareTransportRetriesBeforeWriteStartAndFailsAfterWriteStart() = runBlocking {
        for (failAfterWriteStart in listOf(false, true)) {
            val directory = createTestTempDir("msngr-write-aware-$failAfterWriteStart")
            val events = CopyOnWriteArrayList<SwitchboardEvent>()
            val remoteEvents = CopyOnWriteArrayList<org.aralozkaya.msngr.data.FileTransfer>()
            val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
            val endpoint = "11111111-1111-1111-1111-111111111111"
            val switchedToSecond = java.util.concurrent.atomic.AtomicBoolean(false)
            val secondFileDataCount = java.util.concurrent.atomic.AtomicInteger(0)
            lateinit var remote: MsnpP2pSession

            val firstBase = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
            val firstWriteAware = object : org.aralozkaya.msngr.protocol.WriteAwareMsnpTransport {
                override suspend fun connect(host: String, port: Int, timeoutMillis: Int) = firstBase.connect(host, port, timeoutMillis)
                override suspend fun send(command: MsnpCommand) = send(command) {}
                override suspend fun send(command: MsnpCommand, onWriteStart: () -> Unit) {
                    val mime = command.payload?.takeIf { command.verb == "MSG" }?.let(::parseSwitchboardMime)
                    if (mime is SwitchboardMimeMessage.P2p && org.aralozkaya.msngr.data.isFileDataP2pPacket(mime.bytes)) {
                        if (failAfterWriteStart) {
                            onWriteStart()
                            throw java.io.IOException("broken pipe")
                        } else {
                            switchedToSecond.set(true)
                            throw org.aralozkaya.msngr.protocol.MessageNotSubmittedException("socket not connected")
                        }
                    }
                    onWriteStart()
                    firstBase.send(command)
                }
                override suspend fun receive(): MsnpCommand = firstBase.receive()
                override fun setReadTimeout(timeoutMillis: Int) = firstBase.setReadTimeout(timeoutMillis)
                override fun close() = firstBase.close()
            }
            val secondBase = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
            val secondCounting = object : MsnpTransport by secondBase {
                override suspend fun send(command: MsnpCommand) {
                    val mime = command.payload?.takeIf { command.verb == "MSG" }?.let(::parseSwitchboardMime)
                    if (mime is SwitchboardMimeMessage.P2p && org.aralozkaya.msngr.data.isFileDataP2pPacket(mime.bytes)) {
                        secondFileDataCount.incrementAndGet()
                    }
                    secondBase.send(command)
                }
            }
            remote = MsnpP2pSession(
                contactEmail, signedInEmail,
                sendPacket = { packet ->
                    val target = if (switchedToSecond.get()) secondBase else firstBase
                    target.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")),
                    )
                },
                localPicture = { null }, onDisplayPicture = {},
                localEndpointId = endpoint, remoteEndpointId = machineGuid,
                fileDirectory = { java.io.File(directory, "remote") }, onFileTransfer = { remoteEvents.add(it) },
            )
            val oldBoard = MsnpSwitchboardSession(
                signedInEmail, machineGuid, contactEmail,
                SwitchboardInvitation("mock.example", 1864, "old-key"), firstWriteAware,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                handshakeTimeoutMillis = 2_000,
            )
            var replacement: MsnpSwitchboardSession? = null
            try {
                oldBoard.connect()
                val bytes = ByteArray(1_500) { (it * 43).toByte() }
                val file = java.io.File(directory, "write-aware.bin").apply { writeBytes(bytes) }
                val id = oldBoard.offerFile(file, "write-aware.bin")
                withTimeout(2_000) { while (remoteEvents.none { it.id == id }) kotlinx.coroutines.delay(5) }
                val sessionId = withTimeout(2_000) {
                    while (true) {
                        val inviteBody = firstBase.sent
                            .filter { it.verb == "MSG" }
                            .mapNotNull { cmd -> (parseSwitchboardMime(cmd.payload!!) as? SwitchboardMimeMessage.P2p)?.bytes }
                            .mapNotNull { org.aralozkaya.msngr.data.P2pV2Packet.parse(it)?.body }
                            .fold(byteArrayOf()) { acc, b -> acc + b }
                            .toString(Charsets.UTF_8)
                        val match = Regex("SessionID:\\s*(\\d+)").find(inviteBody)
                        if (match != null) return@withTimeout match.groupValues[1].toLong()
                        kotlinx.coroutines.delay(5)
                    }
                    error("Unreachable")
                }

                // Connect replacement as fallback, then refresh oldBoard with a newer observed route.
                replacement = MsnpSwitchboardSession(
                    signedInEmail, machineGuid, contactEmail,
                    SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), secondCounting,
                    CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                    remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                    handshakeTimeoutMillis = 2_000,
                )
                replacement.connect()
                val routePacket = org.aralozkaya.msngr.data.P2pV2Packet(
                    operationCode = 0, identifier = 55, sessionId = sessionId, tfCombination = 0, body = byteArrayOf(0),
                ).encode()
                firstBase.deliver(
                    MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                        Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", routePacket, "$contactEmail;{$endpoint}")),
                )
                firstBase.deliver(message(Msnp18Protocol.textPayload("route-refreshed")))
                withTimeout(2_000) {
                    while (!events.contains(SwitchboardEvent.Text(contactEmail, "route-refreshed"))) {
                        kotlinx.coroutines.delay(5)
                    }
                }

                remote.acceptFile(id)
                if (failAfterWriteStart) {
                    withTimeout(2_000) {
                        while (events.filterIsInstance<SwitchboardEvent.FileChanged>()
                                .none { it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Failed }) {
                            kotlinx.coroutines.delay(10)
                        }
                    }
                    assertEquals(0, secondFileDataCount.get())
                } else {
                    withTimeout(5_000) {
                        while (remoteEvents.none { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete } ||
                            events.filterIsInstance<SwitchboardEvent.FileChanged>().none {
                                it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete
                            }) {
                            kotlinx.coroutines.delay(10)
                        }
                    }
                    assertTrue(secondFileDataCount.get() > 0)
                    val received = remoteEvents.last { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete }
                    assertArrayEquals(bytes, java.io.File(received.localPath!!).readBytes())
                }
            } finally {
                oldBoard.closeFileTransfers(); replacement?.closeFileTransfers()
                oldBoard.close(); replacement?.close(); remote.closeFileTransfers()
                directory.deleteRecursively()
            }
        }
    }

    @Test fun preAnswerVoiceClipsPreserveDistinctEndpointsAndPerPeerQuotaAboveBoard64() = runBlocking {
        // Subtest A: same clip hash from two endpoints schedules requests to both endpoints.
        run {
            val endpoint1 = "11111111-1111-1111-1111-111111111111"
            val endpoint2 = "22222222-2222-2222-2222-222222222222"
            val clip = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 9 }, 11)
            val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
            val waiting = object : MsnpTransport by transport {
                override suspend fun send(command: MsnpCommand) {
                    if (command.verb == "ANS") {
                        transport.deliver(
                            MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint1}", "NLN", "0:0")),
                        )
                        transport.deliver(
                            MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint1}"), payload =
                                Msnp18Protocol.voiceClipPayload(clip)),
                        )
                        transport.deliver(
                            MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint2}"), payload =
                                Msnp18Protocol.voiceClipPayload(clip)),
                        )
                        transport.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                    } else {
                        transport.send(command)
                    }
                }
            }
            val session = MsnpSwitchboardSession(
                signedInEmail, machineGuid, contactEmail,
                SwitchboardInvitation("mock.example", 1864, "clip-ep-key", "4242", contactEmail), waiting,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
                remoteEndpointId = endpoint1, handshakeTimeoutMillis = 2_000,
            )
            try {
                session.connect()
                withTimeout(2_000) {
                    while (true) {
                        val destinations = transport.sent
                            .filter { it.isP2pRequestFor(clip.sha1d) }
                            .mapNotNull { (parseSwitchboardMime(it.payload!!) as? SwitchboardMimeMessage.P2p)?.destination }
                        if (destinations.any { it.contains(endpoint1, ignoreCase = true) } &&
                            destinations.any { it.contains(endpoint2, ignoreCase = true) }) {
                            break
                        }
                        kotlinx.coroutines.delay(5)
                    }
                }
            } finally {
                session.close()
            }
        }

        // Subtest B: 7 distinct clips across 10 endpoints (70 > 64) all get scheduled without board-wide eviction.
        run {
            val endpoints = (1..10).map { "%08x-1111-1111-1111-111111111111".format(it) }
            val clipsByEndpoint = endpoints.mapIndexed { epIdx, ep ->
                ep to (0 until 7).map { clipIdx ->
                    val unique = epIdx * 10 + clipIdx
                    MsnDisplayPicture.create(contactEmail, ByteArray(80) { (unique + it).toByte() }.also {
                        it[0] = unique.toByte()
                    }, 11)
                }
            }
            val allClips = clipsByEndpoint.flatMap { it.second }
            val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
            val waiting = object : MsnpTransport by transport {
                override suspend fun send(command: MsnpCommand) {
                    if (command.verb == "ANS") {
                        transport.deliver(
                            MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{${endpoints.first()}}", "NLN", "0:0")),
                        )
                        for ((ep, clips) in clipsByEndpoint) {
                            for (clip in clips) {
                                transport.deliver(
                                    MsnpCommand("MSG", parameters = listOf("$contactEmail;{$ep}"), payload =
                                        Msnp18Protocol.voiceClipPayload(clip)),
                                )
                            }
                        }
                        transport.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                    } else {
                        transport.send(command)
                    }
                }
            }
            val session = MsnpSwitchboardSession(
                signedInEmail, machineGuid, contactEmail,
                SwitchboardInvitation("mock.example", 1864, "clip-quota-key", "4242", contactEmail), waiting,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
                remoteEndpointId = endpoints.first(), handshakeTimeoutMillis = 2_000,
            )
            try {
                session.connect()
                val remaining = allClips.map { it.sha1d }.toMutableSet()
                withTimeout(5_000) {
                    while (remaining.isNotEmpty()) {
                        for (cmd in transport.sent) {
                            val iter = remaining.iterator()
                            while (iter.hasNext()) {
                                if (cmd.isP2pRequestFor(iter.next())) iter.remove()
                            }
                        }
                        if (remaining.isNotEmpty()) kotlinx.coroutines.delay(10)
                    }
                }
                assertTrue(remaining.isEmpty())
            } finally {
                session.close()
            }
        }
    }

    @Test fun circleWinkRetryWithoutOfferRouteUsesPeersExistingActiveRoute() = runBlocking {
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint1 = "11111111-1111-1111-1111-111111111111"
        val endpoint2 = "22222222-2222-2222-2222-222222222222"
        val circleWink = MsnDisplayPicture.create(contactEmail, ByteArray(64) { 12 }, 8)
        val eventsA = CopyOnWriteArrayList<SwitchboardEvent>()
        val transportA = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val transportB = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val boardA = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key-a"), transportA,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), eventsA::add,
            remoteEndpointId = endpoint1, sharedP2pPeers = peers, handshakeTimeoutMillis = 2_000,
        )
        val boardB = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key-b"), transportB,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
            remoteEndpointId = endpoint1, sharedP2pPeers = peers, handshakeTimeoutMillis = 2_000,
        )
        try {
            boardA.connect()
            boardA.pictureSession.requestDisplayPicture(MsnDisplayPicture.create(contactEmail, mockDisplayPictureBytes()))
            val sessionId = withTimeout(2_000) {
                while (true) {
                    val inviteBody = transportA.sent
                        .filter { it.verb == "MSG" }
                        .mapNotNull { cmd -> (parseSwitchboardMime(cmd.payload!!) as? SwitchboardMimeMessage.P2p)?.bytes }
                        .mapNotNull { org.aralozkaya.msngr.data.P2pV2Packet.parse(it)?.body }
                        .fold(byteArrayOf()) { acc, b -> acc + b }
                        .toString(Charsets.UTF_8)
                    val match = Regex("SessionID:\\s*(\\d+)").find(inviteBody)
                    if (match != null) return@withTimeout match.groupValues[1].toLong()
                    kotlinx.coroutines.delay(5)
                }
                error("Unreachable")
            }
            boardB.connect()
            // After boardB connects, boardA observes a newer route on endpoint2.
            val routePacket2 = org.aralozkaya.msngr.data.P2pV2Packet(
                operationCode = 0, identifier = 70, sessionId = sessionId, tfCombination = 0, body = byteArrayOf(0),
            ).encode()
            transportA.deliver(
                MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint2}"), payload =
                    Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", routePacket2, "$contactEmail;{$endpoint2}")),
            )
            transportA.deliver(message(Msnp18Protocol.textPayload("active-route-ep2")))
            withTimeout(2_000) {
                while (!eventsA.contains(SwitchboardEvent.Text(contactEmail, "active-route-ep2"))) {
                    kotlinx.coroutines.delay(5)
                }
            }
            val beforeA = transportA.sent.size
            val beforeB = transportB.sent.size
            // boardB has no WinkOffer entry for circleWink; retry should follow the peer's active route (boardA -> endpoint2).
            boardB.retryWink(circleWink)
            val retryMsg = withTimeout(2_000) {
                while (true) {
                    val found = transportA.sent.drop(beforeA).firstOrNull { it.isP2pRequestFor(circleWink.sha1d) }
                    if (found != null) return@withTimeout found
                    kotlinx.coroutines.delay(5)
                }
                error("Unreachable")
            }
            val parsed = parseSwitchboardMime(retryMsg.payload!!) as SwitchboardMimeMessage.P2p
            assertTrue("Expected retry destination $endpoint2 on boardA, got ${parsed.destination}",
                parsed.destination?.contains(endpoint2, ignoreCase = true) == true)
            assertEquals(beforeB, transportB.sent.size)
        } finally {
            boardA.close()
            boardB.close()
        }
    }

    @Test fun preAnswerVoiceClipSlotIsReservedBeforePostAnswerOffersCanCrowdPeer() = runBlocking {
        val endpoint = "11111111-1111-1111-1111-111111111111"
        val preClip = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 99 }, 11)
        val postClips = (1..8).map { i ->
            MsnDisplayPicture.create(contactEmail, ByteArray(80) { (i + 10 + it).toByte() }.also { it[0] = i.toByte() }, 11)
        }
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val waiting = object : MsnpTransport by transport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    transport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint}", "NLN", "0:0")),
                    )
                    transport.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.voiceClipPayload(preClip)),
                    )
                    transport.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                    for (clip in postClips) {
                        transport.deliver(
                            MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                                Msnp18Protocol.voiceClipPayload(clip)),
                        )
                    }
                } else {
                    transport.send(command)
                }
            }
        }
        val session = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "reserve-key", "4242", contactEmail), waiting,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
            remoteEndpointId = endpoint, handshakeTimeoutMillis = 2_000,
        )
        try {
            session.connect()
            withTimeout(2_000) {
                while (transport.sent.none { it.isP2pRequestFor(preClip.sha1d) }) {
                    kotlinx.coroutines.delay(5)
                }
            }
            assertEquals(1, transport.sent.count { it.isP2pRequestFor(preClip.sha1d) })
        } finally {
            session.close()
        }
    }

    @Test fun manualWinkRetryUsesPeersNewerActiveRouteInsteadOfStaleOfferRoute() = runBlocking {
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint1 = "11111111-1111-1111-1111-111111111111"
        val endpoint2 = "22222222-2222-2222-2222-222222222222"
        val wink = MsnDisplayPicture.create(contactEmail, ByteArray(64) { 21 }, 8)
        val eventsB = CopyOnWriteArrayList<SwitchboardEvent>()
        val transportA = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val transportB = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val boardA = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "wink-a"), transportA,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
            remoteEndpointId = endpoint1, sharedP2pPeers = peers, acceptWink = { true }, handshakeTimeoutMillis = 2_000,
        )
        val boardB = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "wink-b"), transportB,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), eventsB::add,
            remoteEndpointId = endpoint1, sharedP2pPeers = peers, acceptWink = { true }, handshakeTimeoutMillis = 2_000,
        )
        try {
            boardA.connect()
            org.aralozkaya.msngr.protocol.MsnWink.payloads(wink).forEach { payload ->
                transportA.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint1}"), payload = payload))
            }
            val sessionId = withTimeout(2_000) {
                while (true) {
                    val inviteBody = transportA.sent
                        .filter { it.verb == "MSG" }
                        .mapNotNull { cmd -> (parseSwitchboardMime(cmd.payload!!) as? SwitchboardMimeMessage.P2p)?.bytes }
                        .mapNotNull { org.aralozkaya.msngr.data.P2pV2Packet.parse(it)?.body }
                        .fold(byteArrayOf()) { acc, b -> acc + b }
                        .toString(Charsets.UTF_8)
                    val match = Regex("SessionID:\\s*(\\d+)").find(inviteBody)
                    if (match != null) return@withTimeout match.groupValues[1].toLong()
                    kotlinx.coroutines.delay(5)
                }
                error("Unreachable")
            }
            boardB.connect()
            val routePacket2 = org.aralozkaya.msngr.data.P2pV2Packet(
                operationCode = 0, identifier = 88, sessionId = sessionId, tfCombination = 0, body = byteArrayOf(0),
            ).encode()
            transportB.deliver(
                MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint2}"), payload =
                    Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", routePacket2, "$contactEmail;{$endpoint2}")),
            )
            transportB.deliver(message(Msnp18Protocol.textPayload("newer-route-ready")))
            withTimeout(2_000) {
                while (!eventsB.contains(SwitchboardEvent.Text(contactEmail, "newer-route-ready"))) {
                    kotlinx.coroutines.delay(5)
                }
            }
            val beforeA = transportA.sent.size
            val beforeB = transportB.sent.size
            boardA.retryWink(wink)
            val retryMsg = withTimeout(2_000) {
                while (true) {
                    val found = transportB.sent.drop(beforeB).firstOrNull { it.isP2pRequestFor(wink.sha1d) }
                    if (found != null) return@withTimeout found
                    kotlinx.coroutines.delay(5)
                }
                error("Unreachable")
            }
            val parsed = parseSwitchboardMime(retryMsg.payload!!) as SwitchboardMimeMessage.P2p
            assertTrue("Expected retry destination $endpoint2 on boardB, got ${parsed.destination}",
                parsed.destination?.contains(endpoint2, ignoreCase = true) == true)
            assertEquals(beforeA, transportA.sent.size)
        } finally {
            boardA.close()
            boardB.close()
        }
    }

    @Test fun stagedFileChunkOnConnectingReplacementDoesNotDeadlockPreAnswerV2Ack() = runBlocking {
        val directory = createTestTempDir("msngr-stage-op-rak")
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val remoteEvents = CopyOnWriteArrayList<org.aralozkaya.msngr.data.FileTransfer>()
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint = "11111111-1111-1111-1111-111111111111"
        val replacementAnswering = CompletableDeferred<Unit>()
        val releaseReplacementAns = CompletableDeferred<Unit>()
        val firstChunkQueuedOnReplacement = CompletableDeferred<Unit>()
        lateinit var remote: MsnpP2pSession
        var activeTransport: ScriptedSwitchboardTransport? = null

        val first = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
        val second = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
        val opRakId = 1234L
        val opRakPacket = org.aralozkaya.msngr.data.P2pV2Packet(
            operationCode = 2,
            identifier = opRakId,
            sessionId = 0,
            tfCombination = 0,
            body = byteArrayOf(),
        ).encode()
        val waitingSecond = object : MsnpTransport by second {
            private var receiveCount = 0
            private var ansTxId: Int? = null
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    ansTxId = command.transactionId
                    second.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint}", "NLN", "0:0")),
                    )
                } else {
                    second.send(command)
                }
            }
            override suspend fun receive(): MsnpCommand {
                val idx = ++receiveCount
                if (idx == 2) {
                    replacementAnswering.complete(Unit)
                    releaseReplacementAns.await()
                    second.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", opRakPacket, "$contactEmail;{$endpoint}")),
                    )
                    second.deliver(MsnpCommand("ANS", ansTxId, listOf("OK")))
                }
                return second.receive()
            }
        }
        activeTransport = first
        remote = MsnpP2pSession(
            contactEmail, signedInEmail,
            sendPacket = { packet ->
                activeTransport?.deliver(
                    MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                        Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")),
                )
            },
            localPicture = { null }, onDisplayPicture = {},
            localEndpointId = endpoint, remoteEndpointId = machineGuid,
            fileDirectory = { java.io.File(directory, "remote") }, onFileTransfer = { remoteEvents.add(it) },
        )
        val oldBoard = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "old-key"), first,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
            remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
            handshakeTimeoutMillis = 2_000,
        )
        var replacement: MsnpSwitchboardSession? = null
        try {
            oldBoard.connect()
            val bytes = ByteArray(4_500) { (it * 53).toByte() }
            val file = java.io.File(directory, "op-rak.bin").apply { writeBytes(bytes) }
            val id = oldBoard.offerFile(file, "op-rak.bin")
            withTimeout(2_000) { while (remoteEvents.none { it.id == id }) kotlinx.coroutines.delay(5) }

            val created = MsnpSwitchboardSession(
                signedInEmail, machineGuid, contactEmail,
                SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), waitingSecond,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                handshakeTimeoutMillis = 2_000,
                onP2pPacketQueued = { chunk ->
                    if (org.aralozkaya.msngr.data.isFileDataP2pPacket(chunk)) firstChunkQueuedOnReplacement.complete(Unit)
                },
            )
            replacement = created
            val connecting = async { created.connect() }
            withTimeout(2_000) { replacementAnswering.await() }

            remote.acceptFile(id)
            withTimeout(2_000) { firstChunkQueuedOnReplacement.await() }

            activeTransport = second
            releaseReplacementAns.complete(Unit)
            withTimeout(2_000) { connecting.await() }

            withTimeout(5_000) {
                while (remoteEvents.none { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete } ||
                    events.filterIsInstance<SwitchboardEvent.FileChanged>().none {
                        it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete
                    }) {
                    kotlinx.coroutines.delay(10)
                }
            }
            assertTrue(second.sent.any { cmd ->
                if (cmd.verb != "MSG") return@any false
                val p2p = (parseSwitchboardMime(cmd.payload ?: return@any false) as? SwitchboardMimeMessage.P2p) ?: return@any false
                org.aralozkaya.msngr.data.P2pV2Packet.parse(p2p.bytes)?.acknowledgementIdentifier == opRakId
            })
            val received = remoteEvents.last { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete }
            assertArrayEquals(bytes, java.io.File(received.localPath!!).readBytes())
        } finally {
            releaseReplacementAns.complete(Unit)
            oldBoard.closeFileTransfers(); replacement?.closeFileTransfers()
            oldBoard.close(); replacement?.close(); remote.closeFileTransfers()
            directory.deleteRecursively()
        }
    }

    @Test fun manualWinkRetryBeforeDeferredSendSuppressesObsoleteReservedRequest() = runBlocking {
        val wink = MsnDisplayPicture.create(contactEmail, ByteArray(64) { 33 }, 8)
        for (remoteEndpoint in listOf(null, "11111111-1111-1111-1111-111111111111")) {
            val inviteCallIds = CopyOnWriteArrayList<String>()
            val peer = MsnpP2pSession(
                localEmail = signedInEmail,
                remoteEmail = contactEmail,
                sendPacket = { packet ->
                    val body = org.aralozkaya.msngr.data.P2pV2Packet.parse(packet)?.body
                        ?: if (packet.size >= 52) {
                            val len = java.nio.ByteBuffer.wrap(packet, 24, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                            if (len >= 0 && 48 + len + 4 == packet.size) packet.copyOfRange(48, 48 + len) else byteArrayOf()
                        } else byteArrayOf()
                    val text = body.toString(Charsets.UTF_8)
                    if (text.startsWith("INVITE ")) {
                        Regex("Call-ID:\\s*(\\S+)", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.let {
                            inviteCallIds += it
                        }
                    }
                },
                localPicture = { null },
                onDisplayPicture = {},
                localEndpointId = machineGuid,
                remoteEndpointId = remoteEndpoint,
            )
            val reserved = requireNotNull(peer.reserveObjectRequest(wink))
            // Retry replaces the reserved slot before the deferred sender runs.
            peer.requestDisplayPicture(wink, retry = true)
            // Obsolete reserved request must NOT be sent.
            peer.sendReservedObjectRequest(reserved)
            assertEquals("Expected only 1 INVITE for remoteEndpoint=$remoteEndpoint", 1, inviteCallIds.size)
            assertFalse("Expected obsolete reserved Call-ID not to be sent",
                inviteCallIds.single().equals(reserved.callId, ignoreCase = true))
        }
    }

    @Test fun closingSwitchboardBeforeDeferredFetchStartsReleasesUnsentReservations() = runBlocking {
        val endpoint = "11111111-1111-1111-1111-111111111111"
        val clip = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 44 }, 11)
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val sharedPeer = MsnpP2pSession(
            localEmail = signedInEmail,
            remoteEmail = contactEmail,
            sendPacket = {},
            localPicture = { null },
            onDisplayPicture = {},
            localEndpointId = machineGuid,
            remoteEndpointId = endpoint,
        )
        peers["$contactEmail;{$endpoint}"] = sharedPeer

        val holdDispatch = java.util.concurrent.atomic.AtomicBoolean(false)
        val heldTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val pausingDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (holdDispatch.get()) heldTasks.add(block)
                else Dispatchers.Default.dispatch(context, block)
            }
        }
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val waiting = object : MsnpTransport by transport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    transport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint}", "NLN", "0:0")),
                    )
                    transport.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.voiceClipPayload(clip)),
                    )
                    holdDispatch.set(true)
                    transport.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                } else {
                    transport.send(command)
                }
            }
        }
        val session = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "pre-start-key", "4242", contactEmail), waiting,
            CoroutineScope(SupervisorJob() + pausingDispatcher), {},
            remoteEndpointId = endpoint, sharedP2pPeers = peers, handshakeTimeoutMillis = 2_000,
        )
        val healthyTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val healthy = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "healthy-key", "4243", contactEmail), healthyTransport,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
            remoteEndpointId = endpoint, sharedP2pPeers = peers, handshakeTimeoutMillis = 2_000,
        )
        try {
            session.connect()
            // Cancel objectFetchJob before any held coroutine body runs.
            session.close()
            // Unsent reservation must already be released immediately via invokeOnCompletion.
            val checkReservation = sharedPeer.reserveObjectRequest(clip)
            assertTrue("Expected unsent reservation to be released on pre-start cancellation", checkReservation != null)
            sharedPeer.releaseObjectRequest(checkNotNull(checkReservation))

            holdDispatch.set(false)
            while (true) { (heldTasks.poll() ?: break).run() }

            healthy.connect()
            healthyTransport.deliver(
                MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                    Msnp18Protocol.voiceClipPayload(clip)),
            )
            withTimeout(2_000) {
                while (healthyTransport.sent.none { it.isP2pRequestFor(clip.sha1d) }) {
                    kotlinx.coroutines.delay(5)
                }
            }
            assertEquals(1, healthyTransport.sent.count { it.isP2pRequestFor(clip.sha1d) })
        } finally {
            holdDispatch.set(false)
            while (true) { (heldTasks.poll() ?: break).run() }
            session.close()
            healthy.close()
        }
    }

    @Test fun preAnswerVoiceClipReservationUsesOfferTimestampForDeduplicationTimeout() = runBlocking {
        val clip = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 61 }, 11)
        for (remoteEndpoint in listOf(null, "11111111-1111-1111-1111-111111111111")) {
            val inviteCount = java.util.concurrent.atomic.AtomicInteger(0)
            val peer = MsnpP2pSession(
                localEmail = signedInEmail,
                remoteEmail = contactEmail,
                sendPacket = { packet ->
                    val body = org.aralozkaya.msngr.data.P2pV2Packet.parse(packet)?.body
                        ?: if (packet.size >= 52) {
                            val len = java.nio.ByteBuffer.wrap(packet, 24, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                            if (len >= 0 && 48 + len + 4 == packet.size) packet.copyOfRange(48, 48 + len) else byteArrayOf()
                        } else byteArrayOf()
                    if (body.toString(Charsets.UTF_8).startsWith("INVITE ")) inviteCount.incrementAndGet()
                },
                localPicture = { null },
                onDisplayPicture = {},
                localEndpointId = machineGuid,
                remoteEndpointId = remoteEndpoint,
            )
            // Simulate a pre-ANS offer that arrived 31 seconds before reservation at ANS time.
            val reserved = requireNotNull(
                peer.reserveObjectRequest(clip, createdAtNanos = System.nanoTime() - 31_000_000_000L),
            )
            peer.sendReservedObjectRequest(reserved)
            assertEquals("Expected initial INVITE for remoteEndpoint=$remoteEndpoint", 1, inviteCount.get())

            // Re-offer after UI timeout must expire the offer-anchored reservation and send a fresh INVITE.
            peer.requestDisplayPicture(clip)
            assertEquals("Expected re-offer INVITE after offer-anchored timeout for remoteEndpoint=$remoteEndpoint",
                2, inviteCount.get())
        }
    }

    @Test fun winkRetryAfterPerObjectEvictionFallsBackToSendersSecondaryEndpoint() = runBlocking {
        val endpoint1 = "11111111-1111-1111-1111-111111111111"
        val endpoint2 = "22222222-2222-2222-2222-222222222222"
        val wink0 = MsnDisplayPicture.create(contactEmail, ByteArray(64) { 10 }, 8)
        val laterWinks = (1..65).map { i ->
            MsnDisplayPicture.create(contactEmail, ByteArray(64) { (i + it).toByte() }.also { it[0] = i.toByte() }, 8)
        }
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val session = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "evict-key"), transport,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
            remoteEndpointId = endpoint1, acceptWink = { true }, handshakeTimeoutMillis = 2_000,
        )
        try {
            session.connect()
            org.aralozkaya.msngr.protocol.MsnWink.payloads(wink0).forEach { payload ->
                transport.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint2}"), payload = payload))
            }
            for (wink in laterWinks) {
                org.aralozkaya.msngr.protocol.MsnWink.payloads(wink).forEach { payload ->
                    transport.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint2}"), payload = payload))
                }
            }
            withTimeout(2_000) {
                while (transport.sent.none { it.isP2pRequestFor(wink0.sha1d) }) kotlinx.coroutines.delay(5)
            }
            // Wait until later winks have evicted wink0 from the 64-entry winkPeers map.
            val lastWink = laterWinks.last()
            withTimeout(2_000) {
                while (transport.received.none { cmd ->
                    cmd.verb == "MSG" && (parseSwitchboardMime(cmd.payload ?: return@none false) as? SwitchboardMimeMessage.WinkOffer)
                        ?.metadata?.sha1d == lastWink.sha1d
                }) kotlinx.coroutines.delay(5)
            }
            val beforeRetry = transport.sent.size
            session.retryWink(wink0)
            val retryMsg = withTimeout(2_000) {
                while (true) {
                    val found = transport.sent.drop(beforeRetry).firstOrNull { it.isP2pRequestFor(wink0.sha1d) }
                    if (found != null) return@withTimeout found
                    kotlinx.coroutines.delay(5)
                }
                error("Unreachable")
            }
            val parsed = parseSwitchboardMime(retryMsg.payload!!) as SwitchboardMimeMessage.P2p
            assertTrue("Expected retry destination $endpoint2 after eviction, got ${parsed.destination}",
                parsed.destination?.contains(endpoint2, ignoreCase = true) == true)
        } finally {
            session.close()
        }
    }

    @Test fun twoPreAnswerVoiceClipsOlderThan30SecondsBothSendInitialInvites() = runBlocking {
        val clip1 = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 71 }, 11)
        val clip2 = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 72 }, 11)
        for (remoteEndpoint in listOf(null, "11111111-1111-1111-1111-111111111111")) {
            val inviteCount = java.util.concurrent.atomic.AtomicInteger(0)
            val peer = MsnpP2pSession(
                localEmail = signedInEmail,
                remoteEmail = contactEmail,
                sendPacket = { packet ->
                    val body = org.aralozkaya.msngr.data.P2pV2Packet.parse(packet)?.body
                        ?: if (packet.size >= 52) {
                            val len = java.nio.ByteBuffer.wrap(packet, 24, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                            if (len >= 0 && 48 + len + 4 == packet.size) packet.copyOfRange(48, 48 + len) else byteArrayOf()
                        } else byteArrayOf()
                    if (body.toString(Charsets.UTF_8).startsWith("INVITE ")) inviteCount.incrementAndGet()
                },
                localPicture = { null },
                onDisplayPicture = {},
                localEndpointId = machineGuid,
                remoteEndpointId = remoteEndpoint,
            )
            val expiredOfferTime = System.nanoTime() - 31_000_000_000L
            val reserved1 = requireNotNull(peer.reserveObjectRequest(clip1, createdAtNanos = expiredOfferTime))
            val reserved2 = requireNotNull(peer.reserveObjectRequest(clip2, createdAtNanos = expiredOfferTime))
            peer.sendReservedObjectRequest(reserved1)
            peer.sendReservedObjectRequest(reserved2)
            assertEquals("Expected both initial INVITEs for remoteEndpoint=$remoteEndpoint", 2, inviteCount.get())

            // Once sent, clip1's expired offer timestamp must allow a fresh re-offer.
            peer.requestDisplayPicture(clip1)
            assertEquals("Expected 3rd INVITE on re-offer after send for remoteEndpoint=$remoteEndpoint",
                3, inviteCount.get())
        }
    }

    @Test fun sentObjectRequestOlderThan30SecondOfferSurvivesSiblingReservationAndRoutesResponse() = runBlocking {
        val clipBytes1 = ByteArray(80) { 91 }
        val clip1 = MsnDisplayPicture.create(contactEmail, clipBytes1, 11)
        val clip2 = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 92 }, 11)
        for (remoteEndpoint in listOf(null, "11111111-1111-1111-1111-111111111111")) {
            val voiceClipsReceived = CopyOnWriteArrayList<ByteArray>()
            val displayPicturesReceived = CopyOnWriteArrayList<ByteArray>()
            val peer = MsnpP2pSession(
                localEmail = signedInEmail,
                remoteEmail = contactEmail,
                sendPacket = {},
                localPicture = { null },
                onDisplayPicture = { displayPicturesReceived += it },
                onVoiceClip = { _, bytes -> voiceClipsReceived += bytes },
                localEndpointId = machineGuid,
                remoteEndpointId = remoteEndpoint,
            )
            val expiredOfferTime = System.nanoTime() - 31_000_000_000L
            val reserved1 = requireNotNull(peer.reserveObjectRequest(clip1, createdAtNanos = expiredOfferTime))
            peer.sendReservedObjectRequest(reserved1)
            // Sibling reservation on the same session must NOT evict the newly sent clip1 call.
            peer.requestDisplayPicture(clip2)
            assertTrue("Expected clip1 session to stay active for remoteEndpoint=$remoteEndpoint",
                peer.hasActiveSessionId(reserved1.sessionId))

            val responsePacket = if (remoteEndpoint != null) {
                org.aralozkaya.msngr.data.P2pV2Packet(
                    operationCode = 0,
                    identifier = 100,
                    sessionId = reserved1.sessionId,
                    tfCombination = 5,
                    body = clipBytes1,
                ).encode()
            } else {
                java.nio.ByteBuffer.allocate(48 + clipBytes1.size + 4)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putInt(reserved1.sessionId.toInt())
                    .putInt(100)
                    .putLong(0L)
                    .putLong(clipBytes1.size.toLong())
                    .putInt(clipBytes1.size)
                    .putInt(0x20)
                    .putInt(0)
                    .putInt(0)
                    .putLong(0L)
                    .put(clipBytes1)
                    .order(java.nio.ByteOrder.BIG_ENDIAN)
                    .putInt(12)
                    .array()
            }
            peer.handle(responsePacket)
            assertEquals("Expected clip1 routed to onVoiceClip for remoteEndpoint=$remoteEndpoint", 1, voiceClipsReceived.size)
            assertArrayEquals(clipBytes1, voiceClipsReceived.single())
            assertTrue("Expected no misrouting to onDisplayPicture for remoteEndpoint=$remoteEndpoint",
                displayPicturesReceived.isEmpty())
        }
    }

    @Test fun failedInviteSendReleasesObjectReservationForImmediateNonRetryRequest() = runBlocking {
        val clip = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 95 }, 11)
        for (remoteEndpoint in listOf(null, "11111111-1111-1111-1111-111111111111")) {
            val failFirst = java.util.concurrent.atomic.AtomicBoolean(true)
            val inviteCount = java.util.concurrent.atomic.AtomicInteger(0)
            val peer = MsnpP2pSession(
                localEmail = signedInEmail,
                remoteEmail = contactEmail,
                sendPacket = { packet ->
                    if (failFirst.compareAndSet(true, false)) throw java.io.IOException("send failed")
                    val body = org.aralozkaya.msngr.data.P2pV2Packet.parse(packet)?.body
                        ?: if (packet.size >= 52) {
                            val len = java.nio.ByteBuffer.wrap(packet, 24, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                            if (len >= 0 && 48 + len + 4 == packet.size) packet.copyOfRange(48, 48 + len) else byteArrayOf()
                        } else byteArrayOf()
                    if (body.toString(Charsets.UTF_8).startsWith("INVITE ")) inviteCount.incrementAndGet()
                },
                localPicture = { null },
                onDisplayPicture = {},
                localEndpointId = machineGuid,
                remoteEndpointId = remoteEndpoint,
            )
            assertTrue(runCatching { peer.requestDisplayPicture(clip) }.isFailure)
            assertEquals(0, inviteCount.get())
            peer.requestDisplayPicture(clip)
            assertEquals("Expected immediate non-retry INVITE after failed send for remoteEndpoint=$remoteEndpoint",
                1, inviteCount.get())
        }
    }

    @Test fun offerExpiredSentCallsDoNotCrowdOutNewUnrelatedObjectRequest() = runBlocking {
        val clips = (1..9).map { i ->
            MsnDisplayPicture.create(contactEmail, ByteArray(80) { (100 + i + it).toByte() }.also { it[0] = i.toByte() }, 11)
        }
        for (remoteEndpoint in listOf(null, "11111111-1111-1111-1111-111111111111")) {
            val inviteCount = java.util.concurrent.atomic.AtomicInteger(0)
            val peer = MsnpP2pSession(
                localEmail = signedInEmail,
                remoteEmail = contactEmail,
                sendPacket = { packet ->
                    val body = org.aralozkaya.msngr.data.P2pV2Packet.parse(packet)?.body
                        ?: if (packet.size >= 52) {
                            val len = java.nio.ByteBuffer.wrap(packet, 24, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                            if (len >= 0 && 48 + len + 4 == packet.size) packet.copyOfRange(48, 48 + len) else byteArrayOf()
                        } else byteArrayOf()
                    if (body.toString(Charsets.UTF_8).startsWith("INVITE ")) inviteCount.incrementAndGet()
                },
                localPicture = { null },
                onDisplayPicture = {},
                localEndpointId = machineGuid,
                remoteEndpointId = remoteEndpoint,
            )
            val expiredOfferTime = System.nanoTime() - 31_000_000_000L
            val reserved = clips.take(8).map { clip ->
                requireNotNull(peer.reserveObjectRequest(clip, createdAtNanos = expiredOfferTime))
            }
            reserved.forEach { peer.sendReservedObjectRequest(it) }
            peer.requestDisplayPicture(clips[8])
            assertEquals("Expected 9 INVITEs without crowding out clip9 for remoteEndpoint=$remoteEndpoint",
                9, inviteCount.get())
            assertTrue("Expected first delayed call to stay routable for remoteEndpoint=$remoteEndpoint",
                peer.hasActiveSessionId(reserved.first().sessionId))
        }
    }

    @Test fun liveBoardFillingSharedQuotaDuringReplacementHandshakeCannotStealPreAnswerVoiceClipSlot() = runBlocking {
        val endpoint = "11111111-1111-1111-1111-111111111111"
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val preClip = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 121 }, 11)
        val siblingClips = (1..8).map { i ->
            MsnDisplayPicture.create(contactEmail, ByteArray(80) { (130 + i + it).toByte() }.also { it[0] = i.toByte() }, 11)
        }
        val liveEvents = CopyOnWriteArrayList<SwitchboardEvent>()
        val liveTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val liveBoard = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "live-key"), liveTransport,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), liveEvents::add,
            remoteEndpointId = endpoint, sharedP2pPeers = peers, handshakeTimeoutMillis = 2_000,
        )
        val preClipHandled = CompletableDeferred<Unit>()
        val releaseAns = CompletableDeferred<Unit>()
        val replacementTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val waitingReplacement = object : MsnpTransport by replacementTransport {
            private var receiveCount = 0
            private var ansTxId: Int? = null
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    ansTxId = command.transactionId
                    replacementTransport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint}", "NLN", "0:0")),
                    )
                    replacementTransport.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.voiceClipPayload(preClip)),
                    )
                } else {
                    replacementTransport.send(command)
                }
            }
            override suspend fun receive(): MsnpCommand {
                val idx = ++receiveCount
                if (idx == 3) {
                    preClipHandled.complete(Unit)
                    releaseAns.await()
                    return MsnpCommand("ANS", ansTxId, listOf("OK"))
                }
                return replacementTransport.receive()
            }
        }
        try {
            liveBoard.connect()
            val replacement = MsnpSwitchboardSession(
                signedInEmail, machineGuid, contactEmail,
                SwitchboardInvitation("mock.example", 1864, "repl-key", "4242", contactEmail), waitingReplacement,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
                remoteEndpointId = endpoint, sharedP2pPeers = peers, handshakeTimeoutMillis = 2_000,
            )
            try {
                val connecting = async { replacement.connect() }
                withTimeout(2_000) { preClipHandled.await() }

                // Live sibling board receives 8 distinct voice clips while replacement is still answering.
                for (clip in siblingClips) {
                    liveTransport.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.voiceClipPayload(clip)),
                    )
                }
                liveTransport.deliver(message(Msnp18Protocol.textPayload("sibling-done")))
                withTimeout(2_000) {
                    while (!liveEvents.contains(SwitchboardEvent.Text(contactEmail, "sibling-done"))) {
                        kotlinx.coroutines.delay(5)
                    }
                }

                releaseAns.complete(Unit)
                connecting.await()
                withTimeout(2_000) {
                    while (replacementTransport.sent.none { it.isP2pRequestFor(preClip.sha1d) }) {
                        kotlinx.coroutines.delay(5)
                    }
                }
                assertEquals(1, replacementTransport.sent.count { it.isP2pRequestFor(preClip.sha1d) })
            } finally {
                releaseAns.complete(Unit)
                replacement.close()
            }
        } finally {
            liveBoard.close()
        }
    }

    @Test fun hardRetentionLimitRejectsNewReservationWithoutEvictingLiveCorrelation() = runBlocking {
        val clips = (1..17).map { i ->
            MsnDisplayPicture.create(contactEmail, ByteArray(80) { (150 + i + it).toByte() }.also { it[0] = i.toByte() }, 11)
        }
        for (remoteEndpoint in listOf(null, "11111111-1111-1111-1111-111111111111")) {
            val peer = MsnpP2pSession(
                localEmail = signedInEmail,
                remoteEmail = contactEmail,
                sendPacket = {},
                localPicture = { null },
                onDisplayPicture = {},
                localEndpointId = machineGuid,
                remoteEndpointId = remoteEndpoint,
            )
            val expiredOfferTime = System.nanoTime() - 31_000_000_000L
            val reserved = clips.take(16).map { clip ->
                val r = requireNotNull(peer.reserveObjectRequest(clip, createdAtNanos = expiredOfferTime))
                peer.sendReservedObjectRequest(r)
                r
            }
            // Hard retention limit contains 16 live calls; clip 17 must be rejected without evicting call 0.
            assertTrue("Expected clip 17 rejected at hard limit for remoteEndpoint=$remoteEndpoint",
                peer.reserveObjectRequest(clips[16]) == null)
            assertTrue("Expected live call 0 to stay routable for remoteEndpoint=$remoteEndpoint",
                peer.hasActiveSessionId(reserved[0].sessionId))
        }
    }

    @Test fun closingSwitchboardWithQueuedDeferredObjectRequestBeforeWriteReleasesReservation() = runBlocking {
        val endpoint = "11111111-1111-1111-1111-111111111111"
        val clip = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 83 }, 11)
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val sharedPeer = MsnpP2pSession(
            localEmail = signedInEmail,
            remoteEmail = contactEmail,
            sendPacket = {},
            localPicture = { null },
            onDisplayPicture = {},
            localEndpointId = machineGuid,
            remoteEndpointId = endpoint,
        )
        peers["$contactEmail;{$endpoint}"] = sharedPeer

        val holdNextDispatch = java.util.concurrent.atomic.AtomicBoolean(false)
        val heldTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val senderGateDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (holdNextDispatch.compareAndSet(true, false)) {
                    // Hold only the first launch after ANS OK (p2pSenderJob), letting receiverJob & objectFetchJob run.
                    heldTasks.add(block)
                } else {
                    Dispatchers.Default.dispatch(context, block)
                }
            }
        }
        val queued = CompletableDeferred<Unit>()
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val waiting = object : MsnpTransport by transport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    transport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint}", "NLN", "0:0")),
                    )
                    transport.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.voiceClipPayload(clip)),
                    )
                    holdNextDispatch.set(true)
                    transport.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                } else {
                    transport.send(command)
                }
            }
        }
        val session = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "discard-key", "4242", contactEmail), waiting,
            CoroutineScope(SupervisorJob() + senderGateDispatcher), {},
            remoteEndpointId = endpoint, sharedP2pPeers = peers, handshakeTimeoutMillis = 2_000,
            onP2pPacketQueued = { bytes ->
                val body = org.aralozkaya.msngr.data.P2pV2Packet.parse(bytes)?.body
                if (body != null && body.toString(Charsets.UTF_8).startsWith("INVITE ")) queued.complete(Unit)
            },
        )
        val replacementTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val replacement = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "repl-key", "4243", contactEmail), replacementTransport,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
            remoteEndpointId = endpoint, sharedP2pPeers = peers, handshakeTimeoutMillis = 2_000,
        )
        try {
            session.connect()
            withTimeout(2_000) { queued.await() }
            assertEquals(0, transport.sent.count { it.verb == "MSG" })
            // Closing discards the queued INVITE packet before transport.send writes it.
            session.close()
            while (true) { (heldTasks.poll() ?: break).run() }

            replacement.connect()
            replacementTransport.deliver(
                MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                    Msnp18Protocol.voiceClipPayload(clip)),
            )
            withTimeout(2_000) {
                while (replacementTransport.sent.none { it.isP2pRequestFor(clip.sha1d) }) {
                    kotlinx.coroutines.delay(5)
                }
            }
            assertEquals(1, replacementTransport.sent.count { it.isP2pRequestFor(clip.sha1d) })
        } finally {
            while (true) { (heldTasks.poll() ?: break).run() }
            session.close()
            replacement.close()
        }
    }

    @Test fun preAnswerWinkRetryUsesReceivingBoardEvenWhenSharedPeerOwnedByClosedBoard() = runBlocking {
        val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
        val endpoint1 = "11111111-1111-1111-1111-111111111111"
        val endpoint2 = "22222222-2222-2222-2222-222222222222"
        val wink = MsnDisplayPicture.create(contactEmail, ByteArray(64) { 7 }, 8)
        val oldTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val oldBoard = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "old-key"), oldTransport,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
            remoteEndpointId = endpoint1, sharedP2pPeers = peers, handshakeTimeoutMillis = 2_000,
        )
        val newTransport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val waitingNew = object : MsnpTransport by newTransport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    newTransport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint1}", "NLN", "0:0")),
                    )
                    org.aralozkaya.msngr.protocol.MsnWink.payloads(wink).forEach { payload ->
                        newTransport.deliver(MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint1}"), payload = payload))
                    }
                    newTransport.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                } else {
                    newTransport.send(command)
                }
            }
        }
        val newBoard = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), waitingNew,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
            remoteEndpointId = endpoint2, sharedP2pPeers = peers, acceptWink = { true }, handshakeTimeoutMillis = 2_000,
        )
        try {
            oldBoard.connect()
            // Force initialization of the shared peer owned by oldBoard before closing oldBoard.
            oldBoard.pictureSession
            oldBoard.close()
            val oldSentBefore = oldTransport.sent.size

            newBoard.connect()
            withTimeout(2_000) {
                while (newTransport.sent.none { it.isP2pRequestFor(wink.sha1d) }) kotlinx.coroutines.delay(5)
            }
            val newSentBeforeRetry = newTransport.sent.size
            newBoard.retryWink(wink)
            val retryMsg = withTimeout(2_000) {
                while (true) {
                    val found = newTransport.sent.drop(newSentBeforeRetry).firstOrNull { it.isP2pRequestFor(wink.sha1d) }
                    if (found != null) return@withTimeout found
                    kotlinx.coroutines.delay(5)
                }
                error("Unreachable")
            }
            val parsed = parseSwitchboardMime(retryMsg.payload!!) as SwitchboardMimeMessage.P2p
            assertTrue("Expected retry destination $endpoint1, got ${parsed.destination}",
                parsed.destination?.contains(endpoint1, ignoreCase = true) == true)
            assertEquals(oldSentBefore, oldTransport.sent.size)
        } finally {
            oldBoard.close()
            newBoard.close()
        }
    }

    @Test fun repeatedPreAnswerVoiceClipOffersDeduplicateWithoutCrowdingDistinctClip() = runBlocking {
        val endpoint = "11111111-1111-1111-1111-111111111111"
        val clip1 = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 1 }, 11)
        val clip2 = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 2 }, 11)
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val waiting = object : MsnpTransport by transport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    transport.deliver(
                        MsnpCommand("IRO", command.transactionId, listOf("1", "1", "$contactEmail;{$endpoint}", "NLN", "0:0")),
                    )
                    repeat(70) {
                        transport.deliver(
                            MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                                Msnp18Protocol.voiceClipPayload(clip1)),
                        )
                    }
                    transport.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.voiceClipPayload(clip2)),
                    )
                    transport.deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
                } else {
                    transport.send(command)
                }
            }
        }
        val session = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "clip-key", "4242", contactEmail), waiting,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
            remoteEndpointId = endpoint, handshakeTimeoutMillis = 2_000,
        )
        try {
            session.connect()
            withTimeout(2_000) {
                while (transport.sent.none { it.isP2pRequestFor(clip2.sha1d) }) kotlinx.coroutines.delay(5)
            }
            assertEquals(1, transport.sent.count { it.isP2pRequestFor(clip1.sha1d) })
            assertEquals(1, transport.sent.count { it.isP2pRequestFor(clip2.sha1d) })
        } finally {
            session.close()
        }
    }

    @Test fun handshakeDeadlineInterruptsBlockedTransportRead() = runBlocking {
        val blocked = java.util.concurrent.CountDownLatch(1)
        val closed = CompletableDeferred<Unit>()
        val transport = object : MsnpTransport {
            override suspend fun connect(host: String, port: Int, timeoutMillis: Int) = Unit
            override suspend fun send(command: MsnpCommand) = Unit
            override suspend fun receive(): MsnpCommand {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    blocked.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
                throw java.io.IOException("Socket closed")
            }
            override fun setReadTimeout(timeoutMillis: Int) = Unit
            override fun close() {
                closed.complete(Unit)
                blocked.countDown()
            }
        }
        val session = MsnpSwitchboardSession(
            signedInEmail = signedInEmail,
            machineGuid = machineGuid,
            contactEmail = contactEmail,
            invitation = SwitchboardInvitation("mock.example", 1864, "key", "4242", contactEmail),
            transport = transport,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            eventSink = {},
            handshakeTimeoutMillis = 150,
        )
        try {
            val result = withTimeout(2_000) { runCatching { session.connect() } }
            assertTrue(result.exceptionOrNull() is org.aralozkaya.msngr.data.SwitchboardException)
            assertTrue(closed.isCompleted)
        } finally {
            blocked.countDown()
            session.close()
        }
    }

    @Test fun sharedPrimarySessionFallsBackToConnectingReplacementWhenOldBoardCloses() = runBlocking {
        val oldBoardActive = java.util.concurrent.atomic.AtomicBoolean(true)
        val sentOnOld = CopyOnWriteArrayList<ByteArray>()
        val peer = MsnpP2pSession(
            localEmail = signedInEmail,
            remoteEmail = contactEmail,
            sendPacket = { sentOnOld += it },
            localPicture = { null },
            onDisplayPicture = {},
            sendPacketActive = { oldBoardActive.get() },
        )
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val releaseAns = CompletableDeferred<Unit>()
        val answering = CompletableDeferred<Unit>()
        val waiting = object : MsnpTransport by transport {
            override suspend fun send(command: MsnpCommand) {
                if (command.verb == "ANS") {
                    answering.complete(Unit)
                    releaseAns.await()
                }
                transport.send(command)
            }
        }
        val replacement = MsnpSwitchboardSession(
            signedInEmail, machineGuid, contactEmail,
            SwitchboardInvitation("mock.example", 1864, "key", "99", contactEmail), waiting,
            CoroutineScope(SupervisorJob() + Dispatchers.Default), {},
            sharedPictureSession = peer, handshakeTimeoutMillis = 2_000,
        )
        val connecting = async { replacement.connect() }
        try {
            withTimeout(2_000) { answering.await() }
            // Old board closes before replacement sees any inbound packet or ANS OK.
            oldBoardActive.set(false)
            val picture = MsnDisplayPicture.create(contactEmail, mockDisplayPictureBytes())
            peer.requestDisplayPicture(picture)
            assertTrue("Expected no send on closed old board", sentOnOld.isEmpty())
            releaseAns.complete(Unit)
            connecting.await()
            withTimeout(2_000) {
                while (transport.sent.none { it.verb == "MSG" }) kotlinx.coroutines.delay(5)
            }
            assertTrue(transport.sent.any { it.verb == "MSG" })
        } finally {
            releaseAns.complete(Unit)
            replacement.close()
        }
    }

    @Test fun newerPreAnswerEndpointObservationWinsWhenOlderReplacementAnswersFirst() = runBlocking {
        val boardA = Any()
        val olderB = Any()
        val newerC = Any()
        val sentA = CopyOnWriteArrayList<String>()
        val sentB = CopyOnWriteArrayList<String>()
        val sentC = CopyOnWriteArrayList<String>()
        val peer = MsnpP2pSession(
            localEmail = signedInEmail,
            remoteEmail = contactEmail,
            sendPacket = { sentA += "initial" },
            localPicture = { null },
            onDisplayPicture = {},
        )
        peer.bindPacketSender(boardA, "a", { sentA += "a" }, { true })
        val seqB = peer.registerFallbackPacketSender(olderB, "b", { sentB += "b" }, { true }, observedRoute = true)
        val seqC = peer.registerFallbackPacketSender(newerC, "c", { sentC += "c" }, { true }, observedRoute = true)
        // Older observation B completes ANS first, then newer observation C completes ANS.
        peer.promotePacketSender(olderB, "b", seqB, { sentB += "b" }, { true })
        assertTrue(peer.promotePacketSender(newerC, "c", seqC, { sentC += "c" }, { true }))
        peer.requestDisplayPicture(MsnDisplayPicture.create(contactEmail, mockDisplayPictureBytes()))
        assertTrue("Expected newer observation C to win", sentC.isNotEmpty())
        assertTrue(sentB.isEmpty())
    }

    @Test
    fun outgoingSessionAuthenticatesInvitesAndSendsAllChatPayloads() = runBlocking {
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val session = outgoingSession(transport)

        session.connect()
        session.sendText("hello from mock transport")
        session.sendTyping()
        session.sendNudge()

        assertEquals("mock-switchboard.example", transport.connectedHost)
        assertEquals(1864, transport.connectedPort)
        assertEquals(listOf(1_000, 0), transport.readTimeouts)
        assertEquals(listOf("USR", "CAL", "CAL"), transport.sent.take(3).map { it.verb })
        assertEquals(
            "$signedInEmail;{$machineGuid}",
            transport.sent.first().parameters.first(),
        )
        assertEquals(
            listOf(signedInEmail, contactEmail),
            transport.sent.filter { it.verb == "CAL" }.map { it.parameters.first() },
        )

        val messages = transport.sent.filter { it.verb == "MSG" }
        assertEquals(3, messages.size)
        assertEquals(
            SwitchboardMimeMessage.Text("hello from mock transport"),
            parseSwitchboardMime(requireNotNull(messages[0].payload)),
        )
        assertEquals(
            SwitchboardMimeMessage.Typing,
            parseSwitchboardMime(requireNotNull(messages[1].payload)),
        )
        assertEquals(
            SwitchboardMimeMessage.Nudge,
            parseSwitchboardMime(requireNotNull(messages[2].payload)),
        )
        assertEquals("A", messages[0].parameters.first())
        assertEquals("U", messages[1].parameters.first())
        assertEquals("N", messages[2].parameters.first())
        session.close()
    }

    @Test
    fun incomingSessionAnswersAndDeliversTextTypingAndNudgeEvents() = runBlocking {
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val events = CopyOnWriteArrayList<SwitchboardEvent>()
        val receivedAll = CompletableDeferred<Unit>()
        val session = MsnpSwitchboardSession(
            signedInEmail = signedInEmail,
            machineGuid = machineGuid,
            contactEmail = contactEmail,
            invitation = SwitchboardInvitation(
                host = "mock-switchboard.example",
                port = 1864,
                authKey = "mock-incoming-key",
                sessionId = "4242",
                inviterEmail = contactEmail,
            ),
            transport = transport,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            eventSink = { event ->
                events += event
                if (events.count { it !is SwitchboardEvent.Closed } == 3) receivedAll.complete(Unit)
            },
            handshakeTimeoutMillis = 1_000,
        )

        session.connect()
        transport.deliver(message(Msnp18Protocol.textPayload("mock incoming message")))
        transport.deliver(message(Msnp18Protocol.typingPayload(contactEmail)))
        transport.deliver(message(Msnp18Protocol.nudgePayload()))
        withTimeout(1_000) { receivedAll.await() }

        val answer = transport.sent.first()
        assertEquals("ANS", answer.verb)
        assertEquals("4242", answer.parameters.last())
        assertTrue(events.contains(SwitchboardEvent.Text(contactEmail, "mock incoming message")))
        assertTrue(events.contains(SwitchboardEvent.Typing(contactEmail)))
        assertTrue(events.contains(SwitchboardEvent.Nudge(contactEmail)))
        session.close()
    }

    @Test
    fun parsesMockMimeFixturesCaseInsensitivelyAndRejectsUnknownData() {
        val text = "mime-version: 1.0\r\ncontent-type: text/plain; charset=UTF-8\r\n\r\nmock body"
        val unsupported = "MIME-Version: 1.0\r\nContent-Type: application/mock\r\n\r\ndata"

        assertEquals(
            SwitchboardMimeMessage.Text("mock body"),
            parseSwitchboardMime(text.toByteArray()),
        )
        assertEquals(
            SwitchboardMimeMessage.Unsupported,
            parseSwitchboardMime(unsupported.toByteArray()),
        )
    }

    @Test
    fun plusFormattingIsNormalizedOutboundAndPreservedInboundByteForByte() = runBlocking {
        val transport = ScriptedSwitchboardTransport(signedInEmail, contactEmail)
        val session = outgoingSession(transport)
        session.connect()

        session.sendText(" [b][c=4]Hello[/c][/b] ")

        val sentText = transport.sent
            .last { it.verb == "MSG" }
            .payload
            ?.let(::parseSwitchboardMime)
        assertEquals(
            SwitchboardMimeMessage.Text("[b][c=4]Hello[/c][/b]"),
            sentText,
        )

        val incoming = "\u0002\u0005\u001F\u0006\u000304,01Styled\u0003\u0006\u001F\u0005\u0002"
        assertEquals(
            SwitchboardMimeMessage.Text(incoming),
            parseSwitchboardMime(Msnp18Protocol.textPayload(incoming)),
        )
        session.close()
    }

    @Test
    fun preservesBinaryP2pPacketsInSwitchboardMimePayloads() {
        val packet = byteArrayOf(0, 1, 2, 0, 0x7f)
        val message = parseSwitchboardMime(
            Msnp18Protocol.p2pPayload(signedInEmail, packet),
        ) as SwitchboardMimeMessage.P2p

        assertEquals(signedInEmail, message.destination)
        assertArrayEquals(packet, message.bytes)
    }

    @Test
    fun servesTheSignedInUsersDisplayPictureThroughTheSwitchboard() = runBlocking {
        val bytes = mockDisplayPictureBytes()
        val picture = MsnDisplayPicture.create(signedInEmail, bytes)
        val received = CompletableDeferred<ByteArray>()
        lateinit var remotePeer: MsnpP2pSession
        val transport = ScriptedSwitchboardTransport(
            signedInEmail = signedInEmail,
            contactEmail = contactEmail,
            p2pSink = { packet -> remotePeer.handle(packet) },
        )
        val session = MsnpSwitchboardSession(
            signedInEmail = signedInEmail,
            machineGuid = machineGuid,
            contactEmail = contactEmail,
            invitation = SwitchboardInvitation(
                host = "mock-switchboard.example",
                port = 1864,
                authKey = "mock-incoming-key",
                sessionId = "4242",
                inviterEmail = contactEmail,
            ),
            transport = transport,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            eventSink = {},
            localPicture = { LocalDisplayPicture(picture, bytes) },
            handshakeTimeoutMillis = 1_000,
        )
        session.connect()
        remotePeer = MsnpP2pSession(
            localEmail = contactEmail,
            remoteEmail = signedInEmail,
            sendPacket = { packet ->
                transport.deliver(
                    message(Msnp18Protocol.p2pPayload(signedInEmail, packet)),
                )
            },
            localPicture = { null },
            onDisplayPicture = { received.complete(it) },
        )

        remotePeer.requestDisplayPicture(picture)

        assertArrayEquals(bytes, withTimeout(1_000) { received.await() })
        session.close()
    }

    @Test
    fun v2FileFallbackAwaitsFallbackAcknowledgementAndPropagatesFallbackFailure() = runBlocking {
        // Subtest A: fallback closes before ACK -> transfer fails and chunk 2 is never sent.
        run {
            val directory = createTestTempDir("msngr-fallback-ack-fail")
            val events = CopyOnWriteArrayList<SwitchboardEvent>()
            val remoteEvents = CopyOnWriteArrayList<org.aralozkaya.msngr.data.FileTransfer>()
            val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
            val endpoint = "11111111-1111-1111-1111-111111111111"
            val replacementAnswering = CompletableDeferred<Unit>()
            val releaseReplacementAns = CompletableDeferred<Unit>()
            val firstChunkQueuedOnReplacement = CompletableDeferred<Unit>()
            val fallbackChunkReceived = CompletableDeferred<Unit>()
            val oldFileDataQueued = java.util.concurrent.atomic.AtomicInteger(0)
            val oldFileDataCount = java.util.concurrent.atomic.AtomicInteger(0)
            lateinit var remote: MsnpP2pSession

            val first = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
            val holdAckFirst = object : MsnpTransport by first {
                override suspend fun send(command: MsnpCommand) {
                    if (command.verb == "MSG") {
                        val mime = parseSwitchboardMime(command.payload ?: return)
                        if (mime is SwitchboardMimeMessage.P2p && org.aralozkaya.msngr.data.isFileDataP2pPacket(mime.bytes)) {
                            oldFileDataCount.incrementAndGet()
                            first.sent += command
                            fallbackChunkReceived.complete(Unit)
                            return // Hold ACK until we close the fallback board.
                        }
                    }
                    first.send(command)
                }
            }
            val second = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
            val failingSecond = object : MsnpTransport by second {
                override suspend fun send(command: MsnpCommand) {
                    if (command.verb == "ANS") {
                        replacementAnswering.complete(Unit)
                        releaseReplacementAns.await()
                        second.deliver(MsnpCommand("BYE", parameters = listOf(contactEmail)))
                    } else {
                        second.send(command)
                    }
                }
            }
            remote = MsnpP2pSession(
                contactEmail, signedInEmail,
                sendPacket = { packet ->
                    first.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")),
                    )
                },
                localPicture = { null }, onDisplayPicture = {},
                localEndpointId = endpoint, remoteEndpointId = machineGuid,
                fileDirectory = { java.io.File(directory, "remote") }, onFileTransfer = { remoteEvents.add(it) },
            )
            val oldBoard = MsnpSwitchboardSession(
                signedInEmail, machineGuid, contactEmail,
                SwitchboardInvitation("mock.example", 1864, "old-key"), holdAckFirst,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                handshakeTimeoutMillis = 2_000,
                onP2pPacketQueued = { chunk ->
                    if (org.aralozkaya.msngr.data.isFileDataP2pPacket(chunk)) oldFileDataQueued.incrementAndGet()
                },
            )
            var replacement: MsnpSwitchboardSession? = null
            try {
                oldBoard.connect()
                val bytes = ByteArray(4_500) { (it * 29).toByte() }
                val file = java.io.File(directory, "fallback-fail.bin").apply { writeBytes(bytes) }
                val id = oldBoard.offerFile(file, "fallback-fail.bin")
                withTimeout(2_000) { while (remoteEvents.none { it.id == id }) kotlinx.coroutines.delay(5) }

                val created = MsnpSwitchboardSession(
                    signedInEmail, machineGuid, contactEmail,
                    SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), failingSecond,
                    CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                    remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                    handshakeTimeoutMillis = 2_000,
                    onP2pPacketQueued = { chunk ->
                        if (org.aralozkaya.msngr.data.isFileDataP2pPacket(chunk)) firstChunkQueuedOnReplacement.complete(Unit)
                    },
                )
                replacement = created
                val connecting = async { runCatching { created.connect() } }
                withTimeout(2_000) { replacementAnswering.await() }

                remote.acceptFile(id)
                withTimeout(2_000) { firstChunkQueuedOnReplacement.await() }

                releaseReplacementAns.complete(Unit)
                connecting.await()
                withTimeout(2_000) { fallbackChunkReceived.await() }

                // Give the producer time to wrongly advance if it did not await fallback ACK.
                kotlinx.coroutines.delay(150)
                assertEquals("Chunk 2 must not be queued before fallback ACKs chunk 1", 1, oldFileDataQueued.get())
                assertEquals("Chunk 2 must not be sent before fallback ACKs chunk 1", 1, oldFileDataCount.get())

                // Close the fallback board before ACK; producer must fail rather than continue.
                oldBoard.close()
                withTimeout(2_000) {
                    while (events.filterIsInstance<SwitchboardEvent.FileChanged>().none {
                            it.transfer.id == id && it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Failed
                        }) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                assertEquals("Chunk 2 must never be queued after fallback closes before ACK", 1, oldFileDataQueued.get())
                assertEquals("Chunk 2 must never be sent after fallback closes before ACK", 1, oldFileDataCount.get())
            } finally {
                releaseReplacementAns.complete(Unit)
                oldBoard.closeFileTransfers(); replacement?.closeFileTransfers()
                oldBoard.close(); replacement?.close(); remote.closeFileTransfers()
                directory.deleteRecursively()
            }
        }

        // Subtest B: fallback holds ACK for chunk 1, then ACKs -> chunk 2 waits and transfer completes.
        run {
            val directory = createTestTempDir("msngr-fallback-ack-ok")
            val events = CopyOnWriteArrayList<SwitchboardEvent>()
            val remoteEvents = CopyOnWriteArrayList<org.aralozkaya.msngr.data.FileTransfer>()
            val peers = java.util.concurrent.ConcurrentHashMap<String, MsnpP2pSession>()
            val endpoint = "11111111-1111-1111-1111-111111111111"
            val replacementAnswering = CompletableDeferred<Unit>()
            val releaseReplacementAns = CompletableDeferred<Unit>()
            val firstChunkQueuedOnReplacement = CompletableDeferred<Unit>()
            val fallbackChunkTxId = CompletableDeferred<Int>()
            val oldFileDataQueued = java.util.concurrent.atomic.AtomicInteger(0)
            val oldFileDataCount = java.util.concurrent.atomic.AtomicInteger(0)
            lateinit var remote: MsnpP2pSession

            val first = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
            val holdAckFirst = object : MsnpTransport by first {
                override suspend fun send(command: MsnpCommand) {
                    if (command.verb == "MSG") {
                        val mime = parseSwitchboardMime(command.payload ?: return)
                        if (mime is SwitchboardMimeMessage.P2p && org.aralozkaya.msngr.data.isFileDataP2pPacket(mime.bytes)) {
                            val count = oldFileDataCount.incrementAndGet()
                            if (count == 1) {
                                first.sent += command
                                remote.handle(mime.bytes)
                                fallbackChunkTxId.complete(requireNotNull(command.transactionId))
                                return // Hold ACK until test verifies producer did not enqueue chunk 2.
                            }
                        }
                    }
                    first.send(command)
                }
            }
            val second = ScriptedSwitchboardTransport(signedInEmail, contactEmail, p2pSink = { remote.handle(it) })
            val failingSecond = object : MsnpTransport by second {
                override suspend fun send(command: MsnpCommand) {
                    if (command.verb == "ANS") {
                        replacementAnswering.complete(Unit)
                        releaseReplacementAns.await()
                        second.deliver(MsnpCommand("BYE", parameters = listOf(contactEmail)))
                    } else {
                        second.send(command)
                    }
                }
            }
            remote = MsnpP2pSession(
                contactEmail, signedInEmail,
                sendPacket = { packet ->
                    first.deliver(
                        MsnpCommand("MSG", parameters = listOf("$contactEmail;{$endpoint}"), payload =
                            Msnp18Protocol.p2pPayload("$signedInEmail;{$machineGuid}", packet, "$contactEmail;{$endpoint}")),
                    )
                },
                localPicture = { null }, onDisplayPicture = {},
                localEndpointId = endpoint, remoteEndpointId = machineGuid,
                fileDirectory = { java.io.File(directory, "remote") }, onFileTransfer = { remoteEvents.add(it) },
            )
            val oldBoard = MsnpSwitchboardSession(
                signedInEmail, machineGuid, contactEmail,
                SwitchboardInvitation("mock.example", 1864, "old-key"), holdAckFirst,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                handshakeTimeoutMillis = 2_000,
                onP2pPacketQueued = { chunk ->
                    if (org.aralozkaya.msngr.data.isFileDataP2pPacket(chunk)) oldFileDataQueued.incrementAndGet()
                },
            )
            var replacement: MsnpSwitchboardSession? = null
            try {
                oldBoard.connect()
                val bytes = ByteArray(4_500) { (it * 31).toByte() }
                val file = java.io.File(directory, "fallback-ok.bin").apply { writeBytes(bytes) }
                val id = oldBoard.offerFile(file, "fallback-ok.bin")
                withTimeout(2_000) { while (remoteEvents.none { it.id == id }) kotlinx.coroutines.delay(5) }

                val created = MsnpSwitchboardSession(
                    signedInEmail, machineGuid, contactEmail,
                    SwitchboardInvitation("mock.example", 1864, "new-key", "4242", contactEmail), failingSecond,
                    CoroutineScope(SupervisorJob() + Dispatchers.Default), events::add,
                    remoteEndpointId = endpoint, fileDirectory = { java.io.File(directory, "local") }, sharedP2pPeers = peers,
                    handshakeTimeoutMillis = 2_000,
                    onP2pPacketQueued = { chunk ->
                        if (org.aralozkaya.msngr.data.isFileDataP2pPacket(chunk)) firstChunkQueuedOnReplacement.complete(Unit)
                    },
                )
                replacement = created
                val connecting = async { runCatching { created.connect() } }
                withTimeout(2_000) { replacementAnswering.await() }

                remote.acceptFile(id)
                withTimeout(2_000) { firstChunkQueuedOnReplacement.await() }

                releaseReplacementAns.complete(Unit)
                connecting.await()
                val txId = withTimeout(2_000) { fallbackChunkTxId.await() }

                kotlinx.coroutines.delay(150)
                assertEquals("Chunk 2 must not be queued before fallback ACK of chunk 1", 1, oldFileDataQueued.get())
                assertEquals("Chunk 2 must wait for fallback ACK of chunk 1", 1, oldFileDataCount.get())

                first.deliver(MsnpCommand("ACK", txId))
                withTimeout(5_000) {
                    while (remoteEvents.none { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete } ||
                        events.filterIsInstance<SwitchboardEvent.FileChanged>().none {
                            it.transfer.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete
                        }) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                assertTrue("Expected subsequent chunk(s) after fallback ACK", oldFileDataCount.get() > 1)
                val received = remoteEvents.last { it.status == org.aralozkaya.msngr.data.FileTransferStatus.Complete }
                assertArrayEquals(bytes, java.io.File(received.localPath!!).readBytes())
            } finally {
                releaseReplacementAns.complete(Unit)
                oldBoard.closeFileTransfers(); replacement?.closeFileTransfers()
                oldBoard.close(); replacement?.close(); remote.closeFileTransfers()
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun pinnedPreReadyObjectReservationSurvivesSiblingReservationAfter30Seconds() = runBlocking {
        val clip1 = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 41 }, 11)
        val clip2 = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 42 }, 11)
        val clip3 = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 43 }, 11)
        for (remoteEndpoint in listOf(null, "11111111-1111-1111-1111-111111111111")) {
            val inviteCount = java.util.concurrent.atomic.AtomicInteger(0)
            val peer = MsnpP2pSession(
                localEmail = signedInEmail,
                remoteEmail = contactEmail,
                sendPacket = { packet ->
                    val body = org.aralozkaya.msngr.data.P2pV2Packet.parse(packet)?.body
                        ?: if (packet.size >= 52) {
                            val len = java.nio.ByteBuffer.wrap(packet, 24, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                            if (len >= 0 && 48 + len + 4 == packet.size) packet.copyOfRange(48, 48 + len) else byteArrayOf()
                        } else byteArrayOf()
                    if (body.toString(Charsets.UTF_8).startsWith("INVITE ")) inviteCount.incrementAndGet()
                },
                localPicture = { null },
                onDisplayPicture = {},
                localEndpointId = machineGuid,
                remoteEndpointId = remoteEndpoint,
            )
            val oldTime = System.nanoTime() - 31_000_000_000L
            val reserved1 = requireNotNull(
                peer.reserveObjectRequest(clip1, createdAtNanos = oldTime, reservedAtNanos = oldTime, pinUntilReady = true),
            )
            val reserved2 = requireNotNull(
                peer.reserveObjectRequest(clip2, pinUntilReady = true),
            )
            assertTrue("Pinned clip1 must survive distinct sibling reservation for remoteEndpoint=$remoteEndpoint",
                peer.hasActiveSessionId(reserved1.sessionId))

            peer.unpinObjectRequest(reserved1)
            peer.unpinObjectRequest(reserved2)
            peer.sendReservedObjectRequest(reserved1)
            peer.sendReservedObjectRequest(reserved2)
            assertEquals("Expected both INVITEs after unpinning for remoteEndpoint=$remoteEndpoint", 2, inviteCount.get())

            // Unpinned 31s-old unsent reservation IS evicted by a distinct clip reservation.
            val unpinnedOld = requireNotNull(
                peer.reserveObjectRequest(clip3, createdAtNanos = oldTime, reservedAtNanos = oldTime, pinUntilReady = false),
            )
            val clip4 = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 44 }, 11)
            requireNotNull(peer.reserveObjectRequest(clip4))
            assertTrue("Unpinned expired reservation must be evicted for remoteEndpoint=$remoteEndpoint",
                !peer.hasActiveSessionId(unpinnedOld.sessionId))

            // Explicit retry=true still replaces a pinned reservation for the same hash.
            val clip5 = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 45 }, 11)
            val pinnedClip5 = requireNotNull(
                peer.reserveObjectRequest(clip5, createdAtNanos = oldTime, reservedAtNanos = oldTime, pinUntilReady = true),
            )
            val retriedClip5 = requireNotNull(peer.reserveObjectRequest(clip5, retry = true))
            assertTrue("Expected retry=true to replace pinned reservation for remoteEndpoint=$remoteEndpoint",
                retriedClip5.callId != pinnedClip5.callId && !peer.hasActiveSessionId(pinnedClip5.sessionId))
        }
    }

    @Test
    fun cancellingV2SendReservedObjectRequestWhileWaitingForSendLockReleasesReservation() = runBlocking {
        val clip1 = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 61 }, 11)
        val clip2 = MsnDisplayPicture.create(contactEmail, ByteArray(80) { 62 }, 11)
        val firstSendEntered = CompletableDeferred<Unit>()
        val releaseFirstSend = CompletableDeferred<Unit>()
        val sentClip2 = java.util.concurrent.atomic.AtomicInteger(0)
        val peer = MsnpP2pSession(
            localEmail = signedInEmail,
            remoteEmail = contactEmail,
            sendPacket = { packet ->
                val body = org.aralozkaya.msngr.data.P2pV2Packet.parse(packet)?.body?.toString(Charsets.UTF_8).orEmpty()
                if (body.startsWith("INVITE ") && firstSendEntered.complete(Unit)) {
                    releaseFirstSend.await()
                }
                val context = Regex("Context:\\s*([A-Za-z0-9+/=]+)").find(body)?.groupValues?.get(1)
                if (context != null) {
                    val xml = String(java.util.Base64.getDecoder().decode(context), Charsets.UTF_8)
                    if (xml.contains(clip2.sha1d)) sentClip2.incrementAndGet()
                }
            },
            localPicture = { null },
            onDisplayPicture = {},
            localEndpointId = machineGuid,
            remoteEndpointId = "11111111-1111-1111-1111-111111111111",
        )

        val firstJob = async(Dispatchers.Default) { peer.requestDisplayPicture(clip1) }
        withTimeout(2_000) { firstSendEntered.await() }

        val reserved2 = requireNotNull(peer.reserveObjectRequest(clip2))
        val waitingJob = async(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            peer.sendReservedObjectRequest(reserved2)
        }
        assertTrue("Expected second request to stay blocked waiting for sendMutex", waitingJob.isActive)
        waitingJob.cancel()
        waitingJob.join()

        releaseFirstSend.complete(Unit)
        firstJob.await()

        peer.requestDisplayPicture(clip2)
        assertEquals("Expected non-retry request for clip2 to succeed after cancelled lock wait", 1, sentClip2.get())
    }

    private fun outgoingSession(transport: MsnpTransport) = MsnpSwitchboardSession(
        signedInEmail = signedInEmail,
        machineGuid = machineGuid,
        contactEmail = contactEmail,
        invitation = SwitchboardInvitation(
            host = "mock-switchboard.example",
            port = 1864,
            authKey = "mock-outgoing-key",
        ),
        transport = transport,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        eventSink = {},
        handshakeTimeoutMillis = 1_000,
    )

    private fun message(payload: ByteArray) = MsnpCommand(
        verb = "MSG",
        parameters = listOf(contactEmail, "NLN", payload.size.toString()),
        payload = payload,
    )

    private fun MsnpCommand.isP2pRequestFor(sha1d: String): Boolean {
        if (verb != "MSG") return false
        val p2p = (parseSwitchboardMime(payload ?: return false) as? SwitchboardMimeMessage.P2p) ?: return false
        val body = org.aralozkaya.msngr.data.P2pV2Packet.parse(p2p.bytes)?.body
            ?: if (p2p.bytes.size >= 52) {
                val len = java.nio.ByteBuffer.wrap(p2p.bytes, 24, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                if (len >= 0 && 48 + len + 4 == p2p.bytes.size) p2p.bytes.copyOfRange(48, 48 + len) else return false
            } else return false
        val text = body.toString(Charsets.UTF_8)
        val context = Regex("Context:\\s*([A-Za-z0-9+/=]+)").find(text)?.groupValues?.get(1) ?: return false
        return runCatching {
            String(java.util.Base64.getDecoder().decode(context), Charsets.UTF_8).contains(sha1d)
        }.getOrDefault(false)
    }
}

private class ScriptedSwitchboardTransport(
    private val signedInEmail: String,
    private val contactEmail: String,
    private val p2pSink: suspend (ByteArray) -> Unit = {},
) : MsnpTransport {
    val sent = CopyOnWriteArrayList<MsnpCommand>()
    val received = CopyOnWriteArrayList<MsnpCommand>()
    private val incoming = Channel<MsnpCommand>(Channel.UNLIMITED)
    var connectedHost: String? = null
        private set
    var connectedPort: Int? = null
        private set
    val readTimeouts = mutableListOf<Int>()

    override suspend fun connect(host: String, port: Int, timeoutMillis: Int) {
        connectedHost = host
        connectedPort = port
    }

    override suspend fun send(command: MsnpCommand) {
        sent += command
        when (command.verb) {
            "USR" -> deliver(
                MsnpCommand("USR", command.transactionId, listOf("OK", signedInEmail, "Mock User")),
            )
            "ANS" -> {
                deliver(
                    MsnpCommand(
                        "IRO",
                        command.transactionId,
                        listOf("1", "1", contactEmail, "NLN", "0:0"),
                    ),
                )
                deliver(MsnpCommand("ANS", command.transactionId, listOf("OK")))
            }
            "CAL" -> {
                val invitee = command.parameters.first()
                deliver(MsnpCommand("CAL", command.transactionId, listOf("RINGING", "4242")))
                deliver(MsnpCommand("JOI", parameters = listOf(invitee, "NLN", "0:0")))
            }
            "MSG" -> {
                val message = parseSwitchboardMime(requireNotNull(command.payload))
                if (message is SwitchboardMimeMessage.P2p) p2pSink(message.bytes)
                if (command.parameters.firstOrNull() == "D") {
                    deliver(MsnpCommand("ACK", command.transactionId))
                }
            }
        }
    }

    override suspend fun receive(): MsnpCommand = incoming.receive().also { received += it }

    override fun setReadTimeout(timeoutMillis: Int) {
        readTimeouts += timeoutMillis
    }

    fun deliver(command: MsnpCommand) {
        check(incoming.trySend(command).isSuccess)
    }

    override fun close() {
        incoming.close()
    }
}
