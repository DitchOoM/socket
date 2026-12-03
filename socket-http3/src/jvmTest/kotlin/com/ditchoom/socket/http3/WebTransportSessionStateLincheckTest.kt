@file:OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.socket.http3

import com.ditchoom.socket.quic.QuicStreamId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A session's state is shared lock-free by its owner coroutine and callers on any thread. Two claims, model checked:
 *
 * - **a drain is never lost to the open.** A GOAWAY may arrive on the connection's control-stream reader while the
 *   CONNECT stream's handler marks the session open. Whatever the interleaving, once both are done an established
 *   session shows `Draining`, never `Open` ([aDrainSeenBeforeOrDuringTheOpenIsNeverLost]).
 * - **the end is set once.** Any number of ends race (a local close, the peer's FIN, the block's return); exactly one
 *   wins, and every answer is linearizable against the sequential session ([aDrainSeenBeforeOrDuringTheOpenIsNeverLost]
 *   runs `settle` among its operations).
 *
 * [DrainCheckedBeforeOpenLincheckTest] is the shape the open would take without the re-check after its CAS; it MUST fail,
 * or this suite has stopped seeing the race it was written for (the lesson of `LincheckHarnessProbe`).
 */
class WebTransportSessionStateLincheckTest {
    private val session =
        (WebTransportSessions(WebTransportSessionLimit.WithoutFlowControl).admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
    private val goawaySeen = AtomicInt(0)
    private val openedDone = AtomicInt(0)

    @Operation
    fun opened() {
        session.opened()
        openedDone.store(1)
    }

    @Operation
    fun goingAway() {
        goawaySeen.store(1)
        session.connectionGoingAway()
    }

    @Operation
    fun closeLocally(): String =
        when (session.settle(WebTransportSessionEnd.ByLocal(WebTransportClose.Clean))) {
            Settled.Won -> "won"
            is Settled.Lost -> "lost"
        }

    @Operation
    fun peerFinished(): String =
        when (session.settle(WebTransportSessionEnd.ByPeer(WebTransportClose.Clean))) {
            Settled.Won -> "won"
            is Settled.Lost -> "lost"
        }

    @Operation
    fun state(): String = session.state().toString()

    @Validate
    fun anOpenedSessionThatSawAGoawayIsDraining() {
        if (goawaySeen.load() == 1 && openedDone.load() == 1) {
            check(session.state() != SessionState.Open) { "a GOAWAY seen around the open was lost: the session shows Open" }
        }
    }

    @Test
    fun aDrainSeenBeforeOrDuringTheOpenIsNeverLost() {
        ModelCheckingOptions()
            // The race this exists for, scripted so it is explored every run; random scenarios add the rest.
            .addCustomScenario {
                parallel {
                    thread { actor(WebTransportSessionStateLincheckTest::opened) }
                    thread { actor(WebTransportSessionStateLincheckTest::goingAway) }
                }
            }.addCustomScenario {
                parallel {
                    thread {
                        actor(WebTransportSessionStateLincheckTest::opened)
                        actor(WebTransportSessionStateLincheckTest::closeLocally)
                    }
                    thread {
                        actor(WebTransportSessionStateLincheckTest::goingAway)
                        actor(WebTransportSessionStateLincheckTest::peerFinished)
                    }
                }
            }.threads(2)
            .actorsPerThread(2)
            .iterations(50)
            .invocationsPerIteration(500)
            .check(this::class)
    }
}

/**
 * The open as it would be written without the re-check: read whether a drain was seen, then CAS `Pending` to `Open` or
 * `Draining`. Sequentially correct; a drain completed between the read and the CAS, whose own CAS found `Pending`, is
 * lost. This arm MUST fail.
 */
class DrainCheckedBeforeOpenLincheckTest {
    private val state = AtomicReference<SessionState>(SessionState.Pending)
    private val drainSeen = CompletableDeferred<DrainBy>()
    private val goawaySeen = AtomicInt(0)
    private val openedDone = AtomicInt(0)

    @Operation
    fun opened() {
        val next = if (drainSeen.isCompleted) SessionState.Draining(drainSeen.getCompleted()) else SessionState.Open
        state.compareAndSet(SessionState.Pending, next)
        openedDone.store(1)
    }

    @Operation
    fun goingAway() {
        goawaySeen.store(1)
        drainSeen.complete(DrainBy.PeerConnection)
        state.compareAndSet(SessionState.Open, SessionState.Draining(DrainBy.PeerConnection))
    }

    @Operation
    fun state(): String = state.load().toString()

    @Validate
    fun anOpenedSessionThatSawAGoawayIsDraining() {
        if (goawaySeen.load() == 1 && openedDone.load() == 1) {
            check(state.load() != SessionState.Open) { "a GOAWAY seen around the open was lost: the session shows Open" }
        }
    }

    @Test
    fun theOpenWithoutTheRecheckLosesADrain() {
        assertFailsWith<LincheckAssertionError> {
            ModelCheckingOptions()
                // The interleaving that loses the drain, scripted: random scenarios did not reach it in 100 iterations.
                .addCustomScenario {
                    parallel {
                        thread { actor(DrainCheckedBeforeOpenLincheckTest::opened) }
                        thread { actor(DrainCheckedBeforeOpenLincheckTest::goingAway) }
                    }
                }.threads(2)
                .actorsPerThread(2)
                .iterations(100)
                .invocationsPerIteration(1000)
                .check(this::class)
        }
    }
}
