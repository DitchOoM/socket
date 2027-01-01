package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scheme
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerLimits
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Flow-control credit is conserved (RFC 9113 sections 5.2 and 6.9): after every step of any sequence of DATA (padded or not, whole or cut
 * anywhere), resets of either side (ours also from inside the call that hands a piece up), releases, and GOAWAY with DATA after it, what the peer may still send plus what is owed back to it plus
 * what the application holds is the window, on every stream that still runs and on a server's connection. A client's connection counts
 * nothing the application holds. And the peer, counting only what it
 * sent and the WINDOW_UPDATEs it read, has the same number.
 *
 * Each sequence is drawn from its seed, which a failure names.
 */
class CreditConservationTest {
    private companion object {
        const val WINDOW = 65_535
        const val STREAM_WINDOW = 20_000L
        const val STEPS = 120

        /** A DATA frame's header and its pad length. */
        const val BEGUN = 10
        const val SEEDS = 150
    }

    private val settings =
        H2Settings.Default
            .withStreamWindow(STREAM_WINDOW.toInt().bytes)
            .withConnectionWindow(WINDOW.bytes)
            .withMaxConcurrentStreams(8)

    /** One stream as the peer that sends its DATA knows it. */
    private class Sending(
        val id: Int,
    ) {
        var window = STREAM_WINDOW
        var over = false
    }

    /** The peer of a machine that receives DATA, and the machine's books. */
    private abstract inner class Receiving(
        val seed: Int,
    ) {
        val random = Random(seed)
        val held = ArrayList<ByteSegments>()
        val streams = ArrayList<Sending>()
        var window = WINDOW.toLong()
        var nextId = 1
        var said = "start"
        abstract val machine: Machine
        abstract val link: H2Link
        val h by lazy { MachineHarness(machine, VirtualClock(), 1 shl 20, 1 shl 20) }

        /** The octets released or still out that go back to the connection when they are released, and what is left of a frame half read. */
        abstract fun heldOfConnection(): Long

        /** For each stream still reading: what the peer may send, what is owed, what is held, together. */
        abstract fun streamTotals(): List<Pair<Int, Long>>

        abstract fun open()

        abstract fun weReset(stream: Sending)

        abstract fun goAway()

        fun begin(hello: ByteArray) {
            h.room(1 shl 20)
            feed(hello)
        }

        fun feed(b: ByteArray) {
            h.flush()
            h.feed(buffer(b))
            read()
        }

        fun read() {
            h.flush()
            for (f in parseFrames(h.writtenBytes())) {
                if (f.type == GOAWAY) assertEquals(0L, f.int(4), "seed $seed: after $said the connection failed")
                if (f.type == WINDOW_UPDATE && f.stream == 0) window += f.int(0)
                if (f.type == WINDOW_UPDATE) streams.firstOrNull { it.id == f.stream }?.let { it.window += f.int(0) }
            }
        }

        fun data() {
            val to = streams.filter { !it.over }.randomOrNull(random) ?: return
            val most = minOf(window, to.window, 4_000L).toInt()
            if (most < 1) return
            val length = random.nextInt(1, most + 1)
            val pad = if (random.nextBoolean()) minOf(random.nextInt(256), length - 1) else -1
            val content = if (pad < 0) length else length - 1 - pad
            val payload =
                (if (pad < 0) ByteArray(0) else byteArrayOf(pad.toByte())) + ByteArray(content) { 'x'.code.toByte() } +
                    ByteArray(maxOf(pad, 0))
            val last = random.nextInt(12) == 0
            window -= length
            to.window -= length
            if (last) to.over = true
            said = "DATA of $length (pad $pad, end $last) on ${to.id}"
            val frame = frame(DATA, (if (pad < 0) 0 else PADDED) or (if (last) END_STREAM else 0), to.id, payload)
            if (random.nextInt(3) != 0 || frame.size <= BEGUN) return feed(frame)
            // Cut somewhere past its head, which is what counts it, and something else happens before the rest comes.
            val cut = random.nextInt(BEGUN, frame.size)
            feed(frame.copyOfRange(0, cut))
            check()
            when (random.nextInt(3)) {
                0 -> weReset(to)
                1 -> release()
                else -> Unit
            }
            read()
            if (!runs) return
            check()
            feed(frame.copyOfRange(cut, frame.size))
        }

        fun release() {
            if (held.isEmpty()) return
            said = "a release after $said"
            held.removeAt(random.nextInt(held.size)).close()
        }

        fun peerResets() {
            val of = streams.filter { !it.over }.randomOrNull(random) ?: return
            of.over = true
            said = "the peer's reset of ${of.id}"
            feed(frame(RST_STREAM, 0, of.id, int32(H2Code.Cancel.wire)))
        }

        /** Not finished in order, which it is once a GOAWAY is out and no stream runs: from then on it counts nothing any more. */
        val runs: Boolean get() = link.conn == Conn.Open || link.conn == Conn.Draining || link.conn == Conn.Closing

        fun step() {
            when (random.nextInt(20)) {
                0, 1, 2 -> open()
                3 -> streams.randomOrNull(random)?.let { weReset(it) }
                4 -> peerResets()
                5, 6, 7, 8 -> release()
                9 -> if (random.nextInt(4) == 0) goAway()
                else -> data()
            }
            read()
            check()
        }

        fun check() {
            if (!runs) return
            assertEquals(window, link.connReceive, "seed $seed: after $said both ends count the same connection window")
            assertEquals(
                WINDOW.toLong(),
                link.connReceive + link.connConsumed + heldOfConnection(),
                "seed $seed: after $said the connection's window is whole",
            )
            for ((id, total) in streamTotals()) assertEquals(STREAM_WINDOW, total, "seed $seed: after $said stream $id's window is whole")
        }

        fun finish() {
            said = "releasing all"
            for (piece in held) piece.close()
            held.clear()
            read()
            check()
            if (runs) assertEquals(0L, heldOfConnection(), "seed $seed: nothing is held for the connection")
            assertEquals(0, h.keptOutstanding, "seed $seed: every piece went back")
        }
    }

    private inner class ClientSide(
        seed: Int,
    ) : Receiving(seed) {
        private val client = H2Client(settings, Scheme.Http, BufferFactory.managed())
        override val machine: Machine get() = client
        override val link: H2Link get() = client.link
        private val request = request(Method.Get, "/", "host" to "h")

        private val events =
            object : ResponseEvents<ReceivedHead> {
                override fun head(response: ReceivedHead) = Unit

                override fun piece(content: ByteSegments) {
                    held.add(content)
                }

                override fun ended(
                    end: End,
                    trailers: Fields,
                ) = Unit
            }

        override fun heldOfConnection(): Long = 0

        private fun unread(): Long = if (link.inData != 0 && client.dataSlot !== NoSlot) link.dataLeft.toLong() else 0L

        override fun streamTotals(): List<Pair<Int, Long>> =
            client.slots.filter { it.id != 0 && it.receive == Receive.Body && it.reset == Owed.No }.map {
                it.id to it.receiveWindow + it.consumed + it.flow.held + if (client.dataSlot === it) unread() else 0L
            }

        override fun open() {
            client.send(request, MessageContent.None, events).fold({ stream ->
                said = "request ${stream.id}"
                streams.add(Sending(stream.id))
                feed(headers(stream.id, 0, status200))
            }, {}, {})
        }

        override fun weReset(stream: Sending) {
            said = "our reset of ${stream.id}"
            client.cancel(H2Stream(stream.id))
        }

        /** Streams above the last id are gone here; a server may still have had DATA of theirs on the way. */
        override fun goAway() {
            val last = streams.randomOrNull(random)?.id ?: 0
            said = "GOAWAY($last)"
            feed(frame(GOAWAY, 0, 0, int32(last.toLong()) + int32(0)))
        }
    }

    private inner class ServerSide(
        seed: Int,
    ) : Receiving(seed) {
        private val server: H2Server =
            H2Server(
                H2ServerSettings.Default
                    .withConnectionWindow(
                        settings.connectionWindow,
                    ).withAbuse(H2AbuseLimits.Default.withResets(H2Rate.Unlimited)),
                HttpServerOptions.Default.withLimits(ServerLimits.Default.withUnreadBody(settings.streamWindow)),
                BufferFactory.managed(),
            ) { _, stream -> Content(stream) }
        override val machine: Machine get() = server
        override val link: H2Link get() = server.link
        private var leaving = false

        private inner class Content(
            private val stream: H2Stream,
        ) : RequestEvents {
            // Now and then with the frame's content in hand, so while the machine is still in it.
            override fun piece(content: ByteSegments) {
                held.add(content)
                if (random.nextInt(20) != 0) return
                said = "our reset of $stream as its piece came, after $said"
                server.reset(stream, H2Code.Cancel)
            }

            override fun contentEnded(
                end: End,
                trailers: Fields,
            ) = Unit

            override fun ended(end: End) = server.handlerReturned(stream)
        }

        override fun heldOfConnection(): Long =
            (server.slots.map { it.flow } + server.heldFlows).filter { it.connection == ConnCredit.OnRelease }.sumOf { it.held } + unread()

        private fun unread(): Long = if (link.inData != 0 && server.dataSlot !== NoServerSlot) link.dataLeft.toLong() else 0L

        override fun streamTotals(): List<Pair<Int, Long>> =
            server.slots.filter { it.id != 0 && it.retired == Owed.No && it.receive == Receive.Body && it.reset == Owed.No }.map {
                it.id to it.receiveWindow + it.consumed + it.flow.held + if (server.dataSlot === it) unread() else 0L
            }

        // Past the table too: a refused stream's DATA is on the way as well.
        override fun open() {
            val id = nextId
            nextId += 2
            said = "request $id"
            streams.add(Sending(id))
            feed(post(id))
        }

        override fun weReset(stream: Sending) {
            said = "our reset of ${stream.id}"
            server.reset(H2Stream(stream.id), H2Code.Cancel)
        }

        /** Both GOAWAYs: requests opened after the last one are not taken, and their DATA is on the way all the same. */
        override fun goAway() {
            if (leaving) return
            leaving = true
            server.close()
            h.flush()
            val ping = parseFrames(h.writtenBytes()).also { seen(it) }.first { it.type == PING }
            said = "the last GOAWAY"
            feed(frame(PING, ACK, 0, ping.payload))
        }

        private fun seen(frames: List<Frame>) {
            for (f in frames) {
                if (f.type == WINDOW_UPDATE && f.stream == 0) window += f.int(0)
                if (f.type == WINDOW_UPDATE) streams.firstOrNull { it.id == f.stream }?.let { it.window += f.int(0) }
            }
        }
    }

    /** The steps [this] took before its connection finished. */
    private fun Receiving.run(hello: ByteArray): Int {
        begin(hello)
        var steps = 0
        while (steps < STEPS && runs) {
            step()
            steps++
        }
        finish()
        return steps
    }

    private fun sweep(run: (seed: Int) -> Int) {
        val steps = (0 until SEEDS).sumOf(run)
        assertTrue(steps > SEEDS * STEPS / 2, "most sequences ran their length: $steps steps")
    }

    @Test
    fun aClientsCreditIsConservedAfterEveryStep() {
        sweep { ClientSide(it).run(serverHello) }
    }

    @Test
    fun aServersCreditIsConservedAfterEveryStep() {
        sweep { ServerSide(it).run(clientHello) }
    }
}
