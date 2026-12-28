package org.aralozkaya.msngr

import org.aralozkaya.msngr.data.InMemoryLocalEndpointStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class DeviceEndpointNameTest {
    @Test fun prefersConfiguredDeviceName() {
        assertEquals("Aral's téléphone & tablet", resolveDeviceEndpointName(
            { "  Aral's téléphone & tablet  " }, "Pixel 9",
        ))
    }

    @Test fun fallsBackToModelWhenNameIsMissingOrUnreadable() {
        for (name in listOf(null, "", "   ")) {
            assertEquals("Pixel 9", resolveDeviceEndpointName({ name }, " Pixel 9 "))
        }
        assertEquals("Pixel 9", resolveDeviceEndpointName(
            { throw SecurityException("Setting unavailable") }, "Pixel 9",
        ))
    }

    @Test fun fallsBackWhenModelIsAlsoUnavailable() {
        for (model in listOf(null, "", "   ", "unknown", "UNKNOWN")) {
            assertEquals("Android", resolveDeviceEndpointName({ null }, model))
        }
    }

    @Test fun fileLocalEndpointStorePersistsCapsAndPrunesEndpoints() {
        val dir = createTestTempDir("local-endpoints")
        try {
            val store = FileLocalEndpointStore(File(dir, "endpoints"))
            val account = "account-a"
            val ids = (1..(InMemoryLocalEndpointStore.MAX_RETAINED_LOCAL_ENDPOINTS + 2)).map {
                UUID(0L, it.toLong()).toString()
            }
            ids.forEach { store.record(account, "{${it.uppercase()}}") }

            val reloaded = FileLocalEndpointStore(File(dir, "endpoints")).load(account)
            assertEquals(InMemoryLocalEndpointStore.MAX_RETAINED_LOCAL_ENDPOINTS, reloaded.size)
            assertEquals(ids.drop(2).toSet(), reloaded)

            val kept = ids.last()
            store.retain(account, setOf(kept))
            assertEquals(setOf(kept), FileLocalEndpointStore(File(dir, "endpoints")).load(account))

            store.retain(account, emptySet())
            assertTrue(FileLocalEndpointStore(File(dir, "endpoints")).load(account).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
