@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat.tape

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.tcp.internal.seat.TcpSeat
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import kotlin.time.Duration

/** The end of the stream, as the app above the seat sees it. */
internal class EndedSignal : RuntimeException()

/** What the app above the seat does with the seat, and says of it to [trace]. */
internal class AppSide(
    val seat: TcpSeat,
    private val trace: (AppStep) -> Unit,
) {
    fun say(
        event: String,
        a: Long = 0,
        bytes: ByteArray = ByteArray(0),
    ) = trace(AppStep(event, a, bytes))

    /** One read of the seat, said as what it gave. */
    suspend fun read() {
        try {
            val got = seat.read(Duration.INFINITE) { EndedSignal() }
            val out = ByteArray(got.remaining()) { got[got.position() + it] }
            got.freeNativeMemory()
            say("read", out.size.toLong(), out)
        } catch (e: EndedSignal) {
            say("read-ended")
        } catch (e: TransportException) {
            say("read-failed", TapeFault.of(e).code)
        }
    }

    /** One write of [bytes], said as the count the seat took or the fault. */
    suspend fun write(bytes: ByteArray) {
        val buffer = BufferFactory.Default.allocate(bytes.size.bytes)
        for (b in bytes) buffer.writeByte(b)
        buffer.resetForRead()
        try {
            say("write-done", seat.writer.write(buffer).toLong())
        } catch (e: TransportException) {
            say("write-failed", TapeFault.of(e).code)
        }
    }

    /** The seat's close as a writer that gave up makes it: the seat closes, then its channel. */
    fun closeSeat() {
        seat.close()
        seat.closeChannelFromCaller()
    }

    /** The seat's graceful end (our FIN, then the drain); returns when the channel is closed. */
    suspend fun finish() {
        val ended = CompletableDeferred<Unit>()
        say("finish", if (seat.finish { ended.complete(Unit) }) 1 else 0)
        ended.await()
        say("finished")
    }
}

/** What a peer's turn did. */
internal enum class Peered {
    /** Nothing: the peer has nothing to do until the seat does something. */
    Nothing,

    /** Something the seat cannot see (the peer read what the seat sent): the peer goes on at once. */
    Silent,

    /** Something the seat will be told of by the kernel (bytes, an end, a reset, room to write): the kernel's turn comes next. */
    Visible,
}

/** What the peer of a live run does each time the seat is idle, one stage at a time. Never used by a replay. */
internal fun interface PeerScript {
    fun onIdle(): Peered
}

/** The peer's end of a live run: a real loopback socket, in no mode but non-blocking. */
internal class LivePeer(
    val socket: SocketChannel,
) {
    fun write(text: String) {
        val bytes = ByteBuffer.wrap(text.toByteArray())
        while (bytes.hasRemaining()) check(socket.write(bytes) > 0) { "the peer's write took nothing" }
    }

    /** Reads what is there now; the count, 0 when nothing is, -1 at the end. */
    fun drain(into: java.io.ByteArrayOutputStream): Int {
        val buffer = ByteBuffer.allocate(16 * 1024)
        val n = socket.read(buffer)
        if (n > 0) into.write(buffer.array(), 0, n)
        return n
    }

    fun halfClose() = socket.shutdownOutput()

    fun reset() {
        socket.setOption(StandardSocketOptions.SO_LINGER, 0)
        socket.close()
    }

    fun close() = socket.close()
}

/** One behaviour of the seat, as the app drives it and as a live peer provokes it. */
internal class SeatScenario(
    val name: String,
    /** What a recording must have seen for the tape to be the scenario it names (a platform that did otherwise says so, and no tape is made). */
    val needs: (SeatTape) -> String?,
    /** Socket options before the connection: the send and receive buffers a scenario shrinks. */
    val tune: (client: SocketChannel) -> Unit = {},
    val peerTune: (peerSide: java.nio.channels.ServerSocketChannel) -> Unit = {},
    val peer: (LivePeer) -> PeerScript,
    val app: suspend AppSide.(kotlinx.coroutines.CoroutineScope) -> Unit,
)

internal object SeatScenarios {
    /** The synthetic payload: byte `i` is a function of `i`, so no run holds anything but the pattern. */
    fun payload(size: Int): ByteArray = ByteArray(size) { ((it * 31 + 7) and 0xff).toByte() }

    private const val BIG = 64 * 1024

    private fun SeatTape.writes() = seat.filterIsInstance<SeatStep.Write>()

    val partialWrite =
        SeatScenario(
            "partial-write",
            needs = { tape ->
                val partial = tape.writes().count { it.accepted.isNotEmpty() && it.accepted.size < it.requested }
                if (partial == 0) "no write took part of what it was offered" else null
            },
            tune = { it.setOption(StandardSocketOptions.SO_SNDBUF, 4 * 1024) },
            peerTune = { it.setOption(StandardSocketOptions.SO_RCVBUF, 4 * 1024) },
            peer = { peer ->
                val got = java.io.ByteArrayOutputStream()
                PeerScript {
                    val n = peer.drain(got)
                    check(got.size() <= BIG)
                    if (n > 0) Peered.Visible else Peered.Nothing
                }
            },
            app = { write(payload(BIG)) },
        )

    val wouldBlockThenWake =
        SeatScenario(
            "would-block-then-wake",
            needs = { tape ->
                val reads = tape.seat.filter { it is SeatStep.ReadNothing || it is SeatStep.Read }
                if (reads.firstOrNull() !is SeatStep.ReadNothing) "the first read did not find the socket empty" else null
            },
            peer = { peer ->
                var sent = false
                PeerScript {
                    if (sent) {
                        Peered.Nothing
                    } else {
                        peer.write("hello")
                        sent = true
                        Peered.Visible
                    }
                }
            },
            app = { read() },
        )

    val resetAfterData =
        SeatScenario(
            "reset-after-data",
            needs = { tape ->
                if (tape.seat.none { it is SeatStep.ReadFailed }) "no read failed" else null
            },
            peer = { peer ->
                var stage = 0
                PeerScript {
                    when (stage++) {
                        0 -> {
                            peer.write("data")
                            Peered.Visible
                        }
                        1 -> {
                            peer.reset()
                            Peered.Visible
                        }
                        else -> Peered.Nothing
                    }
                }
            },
            app = {
                read()
                read()
                write("late".toByteArray())
            },
        )

    val halfCloseByPeer =
        SeatScenario(
            "half-close-by-peer",
            needs = { tape ->
                if (tape.seat.none { it is SeatStep.ReadEnd }) "no read saw the peer's end" else null
            },
            peer = { peer ->
                var stage = 0
                val got = java.io.ByteArrayOutputStream()
                PeerScript {
                    when (stage) {
                        0 -> {
                            peer.write("bye")
                            peer.halfClose()
                            stage = 1
                            Peered.Visible
                        }
                        1 -> {
                            // The app's "ack" and then, once it finished, its end.
                            val n = peer.drain(got)
                            if (n == -1) stage = 2
                            if (n != 0) Peered.Silent else Peered.Nothing
                        }
                        else -> Peered.Nothing
                    }
                }
            },
            app = {
                read()
                read()
                write("ack".toByteArray())
                finish()
            },
        )

    val halfCloseByUs =
        SeatScenario(
            "half-close-by-us",
            needs = { tape ->
                if (tape.seat.none { it is SeatStep.Discard && it.n > 0 }) "the drain dropped nothing the peer sent after our end" else null
            },
            peer = { peer ->
                var stage = 0
                val got = java.io.ByteArrayOutputStream()
                PeerScript {
                    when (stage) {
                        0 -> {
                            val n = peer.drain(got)
                            if (n == -1) {
                                peer.write("late")
                                peer.close()
                                stage = 1
                                Peered.Visible
                            } else if (n > 0) {
                                Peered.Silent
                            } else {
                                Peered.Nothing
                            }
                        }
                        else -> Peered.Nothing
                    }
                }
            },
            app = {
                write("ask".toByteArray())
                finish()
            },
        )

    val resetThenClose =
        SeatScenario(
            "reset-then-close",
            needs = { tape ->
                if (tape.seat.none { it is SeatStep.ReadFailed }) "no read failed" else null
            },
            peer = { peer ->
                var done = false
                PeerScript {
                    if (done) {
                        Peered.Nothing
                    } else {
                        peer.reset()
                        done = true
                        Peered.Visible
                    }
                }
            },
            app = {
                read()
                say("close")
                closeSeat()
                read()
                write("x".toByteArray())
            },
        )

    val closeWhileReading =
        SeatScenario(
            "close-while-reading",
            needs = { tape ->
                if (tape.seat.none { it === SeatStep.CloseNow }) "the channel was never closed" else null
            },
            peer = { PeerScript { Peered.Nothing } },
            app = { scope ->
                val reading = scope.async(start = CoroutineStart.UNDISPATCHED) { read() }
                yield()
                say("close")
                closeSeat()
                reading.await()
                write("x".toByteArray())
            },
        )

    val abortWhileReading =
        SeatScenario(
            "abort-while-reading",
            needs = { tape ->
                if (tape.seat.none { it === SeatStep.AbortNow }) "the connection was never reset by us" else null
            },
            peer = { PeerScript { Peered.Nothing } },
            app = { scope ->
                val reading = scope.async(start = CoroutineStart.UNDISPATCHED) { read() }
                yield()
                say("abort")
                seat.abort()
                reading.await()
                write("x".toByteArray())
            },
        )

    val all =
        listOf(
            partialWrite,
            wouldBlockThenWake,
            resetAfterData,
            halfCloseByPeer,
            halfCloseByUs,
            resetThenClose,
            closeWhileReading,
            abortWhileReading,
        )
}
