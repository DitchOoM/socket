package com.ditchoom.http.h3.webtransport

import com.ditchoom.quic.QuicStreamId
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

/**
 * A drain is asked by either side on any thread while callers wait for it. The claim, model checked: **a caller that
 * [WebTransportSessionCore.awaitDrain] answered sees the drain in the session's state**, and the state names the first
 * asker that [WebTransportSessionCore.awaitDrain] answered with.
 */
class WebTransportDrainLincheckTest {
    private val core =
        (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session.also { it.opened() }

    @Operation
    fun peerDrain() = core.drained(DrainBy.PeerSession)

    @Operation
    fun localDrain() = core.drained(DrainBy.Local)

    @Operation
    suspend fun waiter(): String {
        val answer = core.awaitDrain()
        val now = core.state()
        check(answer is WebTransportDrain.Asked && now == SessionState.Draining(answer.by)) {
            "awaitDrain answered $answer while the state was $now"
        }
        return "drained"
    }

    @Test
    fun aWokenWaiterSeesTheDrainInTheState() {
        ModelCheckingOptions()
            .addCustomScenario {
                parallel {
                    thread { actor(WebTransportDrainLincheckTest::waiter) }
                    thread { actor(WebTransportDrainLincheckTest::peerDrain) }
                    thread { actor(WebTransportDrainLincheckTest::localDrain) }
                }
            }.threads(3)
            .actorsPerThread(1)
            .iterations(50)
            .invocationsPerIteration(500)
            .check(this::class)
    }
}
