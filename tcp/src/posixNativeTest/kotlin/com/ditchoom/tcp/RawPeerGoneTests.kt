@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * [RawConnection.isGone] answers "this connection is gone" however the stack shows it: a reset that reached the peer
 * before it looked (its next send fails, EPIPE) and a reset its own send provokes (the send is taken, the reset
 * follows). It must still say no for a connection that is up. Each case is forced here, not waited for.
 */
class RawPeerGoneTests {
    private suspend fun CoroutineScope.pair(body: suspend (peer: RawConnection, other: RawConnection) -> Unit) {
        val listener = RawListener.open()
        try {
            val accepting = async { listener.accept() }
            val peer = connectRawPeer(listener.port)
            val other = withTimeout(RAW_HANG_GUARD) { accepting.await() }
            try {
                body(peer, other)
            } finally {
                peer.close()
                other.close()
            }
        } finally {
            listener.close()
        }
    }

    @Test
    fun aResetThatArrivedBeforeTheLookIsGone() =
        runTestNoTimeSkipping {
            pair { peer, other ->
                other.reset()
                // The reset is here: reading it takes the pending error, and the send side is shut, so the next send fails.
                assertEquals(RawSeen(0, RawEnd.Reset), withTimeout(RAW_HANG_GUARD) { peer.readUntilEnd() })
                assertTrue(peer.isGone(RAW_HANG_GUARD), "a reset that had arrived was not seen")
            }
        }

    @Test
    fun aResetTheSendProvokesIsGone() =
        runTestNoTimeSkipping {
            pair { peer, other ->
                other.close()
                // A FIN only: the peer's end is half-open and takes the byte, which a stack with no connection answers with a reset.
                assertEquals(RawSeen(0, RawEnd.Fin), withTimeout(RAW_HANG_GUARD) { peer.readUntilEnd() })
                assertTrue(peer.isGone(RAW_HANG_GUARD), "the reset a send provoked was not seen")
            }
        }

    @Test
    fun aConnectionThatIsUpIsNotGone() =
        runTestNoTimeSkipping {
            pair { peer, _ ->
                assertFalse(peer.isGone(50.milliseconds), "a live connection was called gone")
            }
        }
}
