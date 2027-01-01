@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.io.Deadline
import com.ditchoom.io.testkit.wait.Documented
import com.ditchoom.io.testkit.wait.PeerScript
import com.ditchoom.io.testkit.wait.Progress
import com.ditchoom.io.testkit.wait.Reads
import com.ditchoom.io.testkit.wait.ReadsStop
import com.ditchoom.io.testkit.wait.WaitAnswer
import com.ditchoom.io.testkit.wait.WaitReader
import com.ditchoom.io.testkit.wait.WaitRule
import com.ditchoom.io.testkit.wait.WaitSubject
import com.ditchoom.io.testkit.wait.WaitSuite
import com.ditchoom.io.testkit.wait.WaitWire
import com.ditchoom.outcome.End
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

private fun ascii(text: String): List<Int> = text.map { it.code }

private fun bufferOf(bytes: List<Int>): ReadBuffer {
    val b = BufferFactory.managed().allocate(bytes.size.coerceAtLeast(1).bytes)
    for (byte in bytes) b.writeByte(byte.toByte())
    b.resetForRead()
    return b
}

/** A server's wait is told for the connection and the machine answers by time, not by a call: one read is one connection, played to its end on the hand clock. */
internal abstract class H1ServerWait : WaitSubject {
    abstract fun waits(deadline: Duration): ServerWaits

    /** Whether what the wait is for has arrived. */
    abstract fun answered(rig: ServerRig): Boolean

    override val reads = Reads.OnePerConnection

    override val readsStop = ReadsStop.Played

    override fun TestScope.open(script: PeerScript): WaitReader =
        object : WaitReader {
            override suspend fun read(deadline: Duration): WaitAnswer {
                val rig = ServerRig(options = HttpServerOptions.Default.withWaits(waits(deadline)))
                val written = StringBuilder()
                val clock = rig.h.clock
                val began = clock.now().raw
                var elapsed = Duration.ZERO
                var next = 0
                // Our own side stops and goes on reading where the script says: the lane tells its machine, which flushes.
                val edges = script.stops.flatMap { listOf(it.from to true, it.until to false) }.sortedBy { it.first }
                var edge = 0
                while (true) {
                    written.append(rig.h.written())
                    if (answered(rig)) return WaitAnswer.Answered(wire.content)
                    if (written.contains("408 Request Timeout")) return WaitAnswer.Passed
                    if (rig.h.isEnded) return WaitAnswer.Ended("the connection ended")
                    val piece = script.pieces.getOrNull(next)
                    var wake: Duration? = null
                    rig.h.lastNext.fold({ }, { wake = (it.raw - began).nanoseconds }, { }, { })
                    val turn = edges.getOrNull(edge)
                    val target = listOfNotNull(piece?.at, turn?.first, wake).minOrNull() ?: return WaitAnswer.Ended("nothing is awaited")
                    if (target > HORIZON) return WaitAnswer.Ended("nothing ended within $HORIZON")
                    delay(target - elapsed)
                    val by = (target - elapsed).inWholeNanoseconds
                    elapsed = target
                    if (turn != null && turn.first == target) {
                        rig.h.advance(by)
                        rig.h.starveReads(turn.second)
                        edge++
                    } else if (piece != null && piece.at == target) {
                        // The bytes are fed at the instant: the machine decides which comes first, as a host would.
                        clock.advance(by)
                        rig.h.feed(bufferOf(piece.bytes))
                        next++
                    } else {
                        rig.h.advance(by)
                    }
                }
            }
        }

    private companion object {
        val HORIZON = 1_000.seconds
    }
}

private const val POST_HEAD = "POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 4\r\n\r\n"

/** A request head: the wait runs from its first byte to its empty line. */
internal object H1ServerHeadWait : H1ServerWait() {
    override val name = "HTTP/1.1 server, request head"
    override val rule = WaitRule.OneEndInAll
    override val documented =
        Documented.Stated(
            "ServerWaits.head",
            "How long a request's head may take, from its first byte until it is whole",
        )
    override val wire = WaitWire(answer = ascii("GET / HTTP/1.1\r\nHost: h\r\n\r\n"), content = listOf(1), lead = 1)

    override fun waits(deadline: Duration) =
        ServerWaits.Default
            .withHead(Deadline.Within(deadline))
            .withIdle(Deadline.UntilClosed)
            .withContent(Deadline.UntilClosed)

    override fun answered(rig: ServerRig) = rig.requests.exchanges.isNotEmpty()
}

class H1ServerHeadWaitTests : WaitSuite(H1ServerHeadWait)

/** Request content owed: the wait runs from the last byte that arrived. */
internal object H1ServerContentWait : H1ServerWait() {
    override val name = "HTTP/1.1 server, request content"
    override val rule = WaitRule.SinceProgress(setOf(Progress.AnyByte))
    override val documented =
        Documented.Stated(
            "ServerWaits.content",
            "How long a request's content may go without a byte arriving while it is owed",
        )
    override val wire =
        WaitWire(
            answer = ascii(POST_HEAD + "abcd"),
            content = ascii("abcd"),
            contentFrom = POST_HEAD.length,
            lead = POST_HEAD.length,
        )

    override fun waits(deadline: Duration) =
        ServerWaits.Default
            .withContent(Deadline.Within(deadline))
            .withIdle(Deadline.UntilClosed)
            .withHead(Deadline.UntilClosed)

    override fun answered(rig: ServerRig) = rig.log.transcript().contains("content 0 ${End.PeerFinished}")
}

class H1ServerContentWaitTests : WaitSuite(H1ServerContentWait)
