package com.ditchoom.http.h3.webtransport

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals

/** A drain is in the session's state before anyone waiting for it is woken. */
class WebTransportDrainOrderTests {
    private fun openCore(): WebTransportSessionCore {
        val core = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
        core.opened()
        return core
    }

    @Test
    fun aWaiterWokenByAPeerDrainSeesDrainingInTheState() =
        recordedTest {
            val core = openCore()
            val seen = CompletableDeferred<SessionState>()
            // Unconfined: the waiter runs at the instant it is woken, inside drained(), before drained() returns.
            launch(Dispatchers.Unconfined) {
                core.awaitDrain()
                seen.complete(core.state())
            }
            core.drained(DrainBy.PeerSession)
            assertEquals(SessionState.Draining(DrainBy.PeerSession), seen.await())
        }

    @Test
    fun theFirstAskerIsTheOneTheStateNames() =
        recordedTest {
            val core = openCore()
            core.drained(DrainBy.PeerSession)
            core.drained(DrainBy.Local)
            assertEquals(SessionState.Draining(DrainBy.PeerSession), core.state())
            assertEquals(WebTransportDrain.Asked(DrainBy.PeerSession), core.awaitDrain())
        }

    @Test
    fun aDrainSeenWhilePendingShowsOnceTheSessionOpens() =
        recordedTest {
            val core = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            core.drained(DrainBy.PeerConnection)
            core.opened()
            assertEquals(SessionState.Draining(DrainBy.PeerConnection), core.state())
        }
}
