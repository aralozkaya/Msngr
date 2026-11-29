package org.aralozkaya.msngr

import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayPictureSyncPolicyTest {
    private val old = byteArrayOf(1, 2, 3)
    private val new = byteArrayOf(4, 5, 6)

    @Test fun firstKnownSignInAlwaysUsesIncomingRegardlessOfPolicy() {
        for (behavior in DisplayPictureSyncBehavior.entries) for (bytes in listOf(null, new)) {
            assertEquals(DisplayPictureSyncDecision.Incoming,
                displayPictureSyncDecision(false, null, IncomingDisplayPicture(bytes, true), behavior))
        }
    }

    @Test fun identicalBytesAndIdenticalRemovalsNeverAskOrUploadLocal() {
        for (behavior in DisplayPictureSyncBehavior.entries) for (bytes in listOf(null, old)) {
            assertEquals(DisplayPictureSyncDecision.Incoming,
                displayPictureSyncDecision(true, bytes, IncomingDisplayPicture(bytes?.copyOf(), true), behavior))
        }
    }

    @Test fun differingBytesFollowAllThreePoliciesIncludingAdditionsAndRemovals() {
        for ((local, incoming) in listOf(old to new, old to null, null to new)) {
            for ((behavior, decision) in listOf(
                DisplayPictureSyncBehavior.AlwaysIncoming to DisplayPictureSyncDecision.Incoming,
                DisplayPictureSyncBehavior.AlwaysLocal to DisplayPictureSyncDecision.Local,
                DisplayPictureSyncBehavior.AskEveryTime to DisplayPictureSyncDecision.Ask,
            )) assertEquals(decision, displayPictureSyncDecision(true, local, IncomingDisplayPicture(incoming, true), behavior))
        }
    }

    @Test fun failedFetchIsNeverTreatedAsRemovalOrAFirstSignInSnapshot() {
        for (behavior in DisplayPictureSyncBehavior.entries) for (initialized in listOf(true, false)) {
            assertEquals(DisplayPictureSyncDecision.Unavailable,
                displayPictureSyncDecision(initialized, old, IncomingDisplayPicture(), behavior))
        }
    }

    @Test fun serverReencodedCopyOfOurUploadKeepsLocalUnderAllPolicies() {
        val reencoded = byteArrayOf(7, 8, 9, 10)
        val reencodedHash = reencoded.sha256Hex()
        for (behavior in DisplayPictureSyncBehavior.entries) {
            assertEquals(
                DisplayPictureSyncDecision.KeepLocal,
                displayPictureSyncDecision(true, old, IncomingDisplayPicture(reencoded, true), behavior, reencodedHash),
            )
        }
    }

    @Test fun genuineRemoteChangeOrRemovalStillFollowsPolicyWhenSyncedServerHashDiffers() {
        val reencodedHash = byteArrayOf(7, 8, 9, 10).sha256Hex()
        for ((incoming, expected) in listOf(
            new to mapOf(
                DisplayPictureSyncBehavior.AlwaysIncoming to DisplayPictureSyncDecision.Incoming,
                DisplayPictureSyncBehavior.AlwaysLocal to DisplayPictureSyncDecision.Local,
                DisplayPictureSyncBehavior.AskEveryTime to DisplayPictureSyncDecision.Ask,
            ),
            null to mapOf(
                DisplayPictureSyncBehavior.AlwaysIncoming to DisplayPictureSyncDecision.Incoming,
                DisplayPictureSyncBehavior.AlwaysLocal to DisplayPictureSyncDecision.Local,
                DisplayPictureSyncBehavior.AskEveryTime to DisplayPictureSyncDecision.Ask,
            ),
        )) {
            for ((behavior, decision) in expected) {
                assertEquals(
                    decision,
                    displayPictureSyncDecision(true, old, IncomingDisplayPicture(incoming, true), behavior, reencodedHash),
                )
            }
        }
    }
}
