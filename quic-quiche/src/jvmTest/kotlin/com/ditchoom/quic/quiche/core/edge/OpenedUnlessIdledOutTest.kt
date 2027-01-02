package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The endings that give a connection a second of idle time take its ending by idle as an ending, and nothing else as one. */
class OpenedUnlessIdledOutTest {
    @Test
    fun aConnectionThatIdledOutBeforeTheStreamOpenedHasNoStream() =
        recordedBlocking(Dispatchers.Unconfined) {
            val idled: Outcome<String, StreamNotOpened> = Outcome.failed(StreamNotOpened.ConnectionEnded(End.Lost(LossKind.IdleTimeout)))
            assertNull(idled.openedUnlessIdledOut())
        }

    @Test
    fun aStreamThatOpenedIsTheStream() =
        recordedBlocking(Dispatchers.Unconfined) {
            val opened: Outcome<String, StreamNotOpened> = Outcome.ok("s")
            assertEquals("s", opened.openedUnlessIdledOut())
        }

    @Test
    fun anyOtherEndFailsTheEnding() =
        recordedBlocking(Dispatchers.Unconfined) {
            val reset: Outcome<String, StreamNotOpened> = Outcome.failed(StreamNotOpened.ConnectionEnded(End.PeerFinished))
            assertFailsWith<AssertionError> { reset.openedUnlessIdledOut() }
            Unit
        }
}
