package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.io.loop.testkit.SpinPoller
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.demux.ServerRig
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * `PollerEdge.UnreadWhileFull` under a QUIC server: its loop is told of its socket by the loop kit's fake poller, which has the edge as every real
 * one has (`PollerContract` holds both to it), in virtual time.
 */
class ServerUnreadWhileFullTests {
    /** quiche that writes the versions it speaks. */
    private class NegotiatingApi(
        real: StubQuicheApi = StubQuicheApi(),
    ) : QuicheApi by real {
        override fun negotiateVersion(
            scidAddr: Long,
            scidLen: Int,
            dcidAddr: Long,
            dcidLen: Int,
            outAddr: Long,
            outLen: Int,
        ): Int = 40
    }

    private val spin = SpinPoller()
    private val source = spin.source()
    private val ready = ReadyTokens(4)

    private val rig =
        ServerRig(
            NegotiatingApi(),
            watchedBy = { counted ->
                // The rig's socket is one no poller can watch: the kit's source stands for it.
                object : Poller by counted {
                    override fun add(
                        socket: SocketRef,
                        token: Int,
                    ): PollerAnswer {
                        assertSame(PollerAnswer.Taken, counted.add(socket, token))
                        return spin.add(source.ref, token)
                    }

                    override fun remove(token: Int) {
                        counted.remove(token)
                        spin.remove(token)
                    }

                    override fun interest(
                        token: Int,
                        write: WriteInterest,
                    ): PollerAnswer {
                        assertSame(PollerAnswer.Taken, counted.interest(token, write))
                        return spin.interest(token, write)
                    }
                }
            },
        )

    private fun asked(times: Int) =
        repeat(times) { rig.io.arrive(ServerRig.initial(Random(it).nextBytes(8), version = 0x1a2a3a4a), ServerRig.peer(it)) }

    /** What the poller would see of the socket now. */
    private fun seen(): SpinPoller.Seen {
        if (rig.io.unread > 0) source.fill() else source.drain()
        if (rig.io.sendBufferFull) source.stuff() else source.makeRoom()
        return spin.look(ready)
    }

    /** Runs the loop until [end], as a real one runs, a pass taking [PASS]. How many passes that took. */
    private fun runUntil(end: Duration): Int {
        var passes = 0
        var at = rig.clock.at.value.nanoseconds
        while (at <= end) {
            rig.clock.at = Nanos(at.inWholeNanoseconds)
            val due = rig.pass(at.inWholeNanoseconds).fold({ Duration.INFINITE }, { it.nanoseconds })
            passes++
            at = maxOf(if (seen() == SpinPoller.Seen.Nothing) due else at, at + PASS)
        }
        return passes
    }

    @Test
    fun aServerWithAFullSocketAndDatagramsUnreadSleepsUntilThereIsRoomAndThenAnswersThemAll() {
        rig.io.sendBufferFull = true
        asked(times = 1)
        runUntil(10.milliseconds)
        asked(times = 3)
        val passes = runUntil(10.seconds)
        assertEquals(3, rig.io.unread, "a full socket stops the reading")
        assertTrue(passes <= 5, "$passes passes in ten seconds")
        rig.io.sendBufferFull = false
        runUntil(10.seconds + 10.milliseconds)
        assertEquals(0, rig.io.unread)
        assertEquals(4, rig.io.sent.size)
    }

    private companion object {
        val PASS = 10_000.nanoseconds
    }
}
