package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.ToldFacts
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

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
            assertSame(SessionState.Draining, seen.await())
        }

    @Test
    fun theObserverIsToldOfTheFirstWhoAskedAndOfNoOther() =
        recordedTest {
            val told = ToldFacts()
            val core = (testSessions(config = told.config).admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            core.opened()
            core.drained(DrainBy.PeerSession)
            core.drained(DrainBy.Local)
            assertSame(SessionState.Draining, core.state())
            assertEquals(Outcome.Ok, core.awaitDrain())
            // The end is told after both asks.
            core.settle(PeerClosedClean)
            told.next<SessionEnded>()
            assertEquals(listOf(DrainBy.PeerSession), told.all().filterIsInstance<SessionDraining>().map { it.by })
        }

    @Test
    fun aDrainSeenWhilePendingShowsOnceTheSessionOpens() =
        recordedTest {
            val core = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            core.drained(DrainBy.PeerConnection)
            core.opened()
            assertSame(SessionState.Draining, core.state())
        }
}
