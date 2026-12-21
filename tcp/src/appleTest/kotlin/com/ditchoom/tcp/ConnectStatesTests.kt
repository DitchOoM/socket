package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class ConnectStatesTests {
    private fun states(release: NwConnectionRelease) = ConnectStates(release, NwStateTrace("test"))

    private suspend fun ConnectStates.awaitReady(start: () -> Unit) =
        awaitReady(
            { _, _, desc -> TransportException(IoFault.Unmapped(SocketOperation.Connect, PlatformCode.Nw(0, 0), PlatformDetail.of(desc))) },
            start,
        )

    private fun ConnectStates.deliver(state: Int) = onState(state, errorDomain = 0, errorCode = 0, errorDesc = null, nwEntryNs = 0)

    /**
     * `failed` arriving straight after `ready`, before the connect has so much as resumed, still reaches the release: the one
     * handler a connection has for its life tells it, so a close that drains afterwards is not left waiting for an answer.
     */
    @Test
    fun aFailureRightAfterReadyReachesTheReleaseSoALaterDrainEndsAtOnce() {
        val base = NwConnectionRelease.unreleased.value
        val release = NwConnectionRelease(null)
        val states = states(release)
        runBlocking {
            states.awaitReady {
                states.deliver(3)
                states.deliver(4)
            }
        }
        assertEquals(base + 1, NwConnectionRelease.unreleased.value, "cancelled with nothing draining")
        release.closeWhileOwing()
        assertEquals(base, NwConnectionRelease.unreleased.value, "a drain begun on a connection that failed after ready did not end")
    }

    /** A failure after the connect has settled is still the release's, and the connect keeps its first answer. */
    @Test
    fun aFailureAfterTheConnectSettledStillReachesTheRelease() {
        val base = NwConnectionRelease.unreleased.value
        val release = NwConnectionRelease(null)
        val states = states(release)
        runBlocking { states.awaitReady { states.deliver(3) } }
        states.deliver(4)
        release.closeWhileOwing()
        assertEquals(base, NwConnectionRelease.unreleased.value, "a failure after the connect settled did not reach the release")
    }

    /** A connection that fails before it is ready fails the connect with the refusal, once. */
    @Test
    fun aFailureBeforeReadyFailsTheConnect() {
        val release = NwConnectionRelease(null)
        val states = states(release)
        assertFailsWithFailure<TransportFailure.Io> {
            runBlocking {
                states.awaitReady {
                    states.deliver(4)
                    states.deliver(3)
                }
            }
        }
        release.abort()
    }

    /** A `waiting` connection whose path the user's settings deny ends the connect at once with the typed refusal, not at its deadline. */
    @Test
    fun aWaitingConnectionWhoseAccessIsWithheldFailsAtOnceAsAccessDenied() {
        val release = NwConnectionRelease(null)
        val states = states(release)
        val dialed = Dialed.Target(Dial("printer.local", 9100))
        val failure =
            assertFailsWithFailure<TransportFailure.Connect.AccessDenied> {
                runBlocking {
                    states.awaitReady(
                        refusal = { _, _, _ ->
                            (withheldAccess(NW_UNSATISFIED_LOCAL_NETWORK_DENIED) as WithheldAccess.Known).connectFailure(dialed)
                        },
                        start = { states.deliver(1) },
                    )
                }
            }
        assertEquals(NetworkAccess.LocalNetwork, failure.access)
        release.abort()
    }
}
