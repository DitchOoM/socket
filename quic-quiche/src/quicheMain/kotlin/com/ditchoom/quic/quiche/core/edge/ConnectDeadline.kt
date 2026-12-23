package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.QuicPreSendHold
import com.ditchoom.quic.quiche.HandshakeBudget
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A connect's one deadline, set at its entry from its timeout: name resolution, the wait for the setup lane, the socket's
 * open, the handshake and the server's check each read what is left of it, and none keeps a timer of its own.
 */
@OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)
internal class ConnectDeadline private constructor(
    private val timeout: Duration,
    private val started: Nanos,
    /** The moment it passes: what each wait of the connect takes. */
    val until: Until,
) {
    /** The clocks this connect, and everything it starts, reads time on. */
    val clocks: Clocks get() = until.clocks

    /** What is left of the deadline; zero once it passed. Not for a wait, which takes [until]. */
    fun remaining(): Duration = until.left()

    /** The server's check's share: what the handshake left of the same deadline. */
    fun budget(): HandshakeBudget = HandshakeBudget(timeout, until)

    /** The end of a connect whose deadline passed before its handshake sent anything, with [held] still holding it. */
    fun passedBeforeAnySend(held: QuicPreSendHold): ConnEnd.NeverSent =
        ConnEnd.NeverSent((clocks.monotonic.now().raw - started.raw).nanoseconds, held)

    companion object {
        /** The deadline [timeout] from now. */
        fun after(
            timeout: Duration,
            clocks: Clocks = Clocks.System,
        ): ConnectDeadline {
            // One reading for both: an end counted from a second one would be later than the timeout by what passed between.
            val now = clocks.monotonic.now()
            return ConnectDeadline(timeout, now, Until.after(timeout, clocks, now))
        }
    }
}
