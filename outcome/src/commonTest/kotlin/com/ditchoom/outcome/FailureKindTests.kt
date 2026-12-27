package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.seconds

@OptIn(InternalOutcomeApi::class)
class FailureKindTests {
    /** The eleven, with no `else`: a twelfth stops this file compiling, and every app's. */
    private fun word(kind: FailureKind): String =
        when (kind) {
            is FailureKind.Offline -> "offline"
            is FailureKind.NoConnection -> "no connection"
            is FailureKind.TooSlow -> "too slow"
            is FailureKind.Busy -> "busy"
            is FailureKind.NotSecure -> "not secure"
            is FailureKind.NeedsUser -> "needs the user"
            is FailureKind.Declined -> "declined"
            is FailureKind.PeerBroken -> "peer broken"
            is FailureKind.WrongCall -> "wrong call"
            is FailureKind.Stopped -> "stopped"
            is FailureKind.Unexpected -> "unexpected"
        }

    @Test
    fun whatTryingAgainPromisesIsComputedFromTheKind() {
        val expected: List<Triple<FailureKind, Retry, Boolean>> =
            listOf(
                Triple(FailureKind.offline, Retry.WhenNetworkChanges, true),
                Triple(FailureKind.noConnection, Retry.Soon, true),
                Triple(FailureKind.tooSlow, Retry.Soon, true),
                Triple(FailureKind.busy, Retry.Soon, true),
                Triple(FailureKind.busy(Wait.AtLeast(3.seconds)), Retry.After(3.seconds), true),
                Triple(FailureKind.notSecure, Retry.WhenNetworkChanges, false),
                Triple(FailureKind.needsUser(UserAction.FreeSpace), Retry.AfterUser, false),
                Triple(FailureKind.declined, Retry.NotAsIs, false),
                Triple(FailureKind.loginNeeded, Retry.NotAsIs, false),
                Triple(FailureKind.peerBroken, Retry.NotAsIs, false),
                Triple(FailureKind.wrongCall, Retry.NotAsIs, false),
                Triple(FailureKind.stopped, Retry.NotAsIs, false),
                Triple(FailureKind.unexpected, Retry.NotAsIs, false),
            )
        for ((kind, retry, passes) in expected) {
            assertEquals(retry, kind.retry, "$kind")
            assertEquals(passes, kind.passes, "$kind")
        }
        assertEquals(11, expected.map { word(it.first) }.toSet().size)
    }

    @Test
    fun aKindIsAValue() {
        assertEquals(FailureKind.busy, FailureKind.busy(Wait.Unstated))
        assertEquals(FailureKind.busy(Wait.AtLeast(1.seconds)), FailureKind.busy(Wait.AtLeast(1.seconds)))
        assertNotEquals(FailureKind.busy(Wait.AtLeast(1.seconds)), FailureKind.busy)
        assertEquals(FailureKind.needsUser(UserAction.FreeSpace), FailureKind.needsUser(UserAction.recorded(UserAction.FreeSpace.id)))
        assertEquals<FailureKind>(FailureKind.busy(Wait.Unstated), FailureKind.busy)
        assertIs<FailureKind.Declined>(FailureKind.loginNeeded)
        assertNotEquals<FailureKind>(FailureKind.loginNeeded, FailureKind.declined)
    }

    @Test
    fun aKindPrintsWhatItIs() =
        assertEquals(
            listOf(
                "Busy(Unstated)",
                "Busy(AtLeast(3s))",
                "NeedsUser(AllowCellular)",
                "NeedsUser(UserAction(99))",
                "Declined",
                "Declined.LoginNeeded",
            ),
            listOf(
                FailureKind.busy,
                FailureKind.busy(Wait.AtLeast(3.seconds)),
                FailureKind.needsUser(UserAction.AllowCellular),
                FailureKind.needsUser(UserAction.recorded(99)),
                FailureKind.declined,
                FailureKind.loginNeeded,
            ).map { it.toString() },
        )
}
