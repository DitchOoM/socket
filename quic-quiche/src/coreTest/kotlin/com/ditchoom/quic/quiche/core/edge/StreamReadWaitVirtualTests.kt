@file:OptIn(InternalIoApi::class, InternalQuicApi::class, ExperimentalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.read
import com.ditchoom.io.testkit.wait.Documented
import com.ditchoom.io.testkit.wait.PeerScript
import com.ditchoom.io.testkit.wait.Reads
import com.ditchoom.io.testkit.wait.ReadsStop
import com.ditchoom.io.testkit.wait.Tie
import com.ditchoom.io.testkit.wait.WaitAnswer
import com.ditchoom.io.testkit.wait.WaitReader
import com.ditchoom.io.testkit.wait.WaitRule
import com.ditchoom.io.testkit.wait.WaitSubject
import com.ditchoom.io.testkit.wait.WaitSuite
import com.ditchoom.io.testkit.wait.WaitWire
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A read of a QUIC stream that waits for three bytes, through the real core and quiche. The pair has a clock of its own and runs to its end in
 * one call, so a scenario is one read of one connection: what it came to is told at the test's time of it.
 */
internal object QuicStreamReadWait : WaitSubject {
    override val name = "QUIC stream, read(atLeast)"
    override val rule = WaitRule.OneEndInAll
    override val documented = Documented.Stated("Deadline.Within (io)", "Each call waits at most [duration], in all")
    override val wire = WaitWire(answer = listOf(1, 2, 3), content = listOf(1, 2, 3), contentFrom = 0)
    override val tie = Tie.DeadlineFirst
    override val reads = Reads.OnePerConnection
    override val readsStop =
        ReadsStop.Cannot(
            "not asked yet: the rig drives the machine without a lane that can hold its receive chunks (open item of the starved-reads work); QUIC flow control is the peer's wait there",
        )

    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.minutes) as IdleTimeout.After.Made.Ok).timeout)
            .withIncomingStreams(IncomingStreams.Accept())

    override fun TestScope.open(script: PeerScript): WaitReader =
        WaitReader { deadline ->
            val (answer, at) = played(script, deadline)
            delay(at)
            answer
        }

    private fun played(
        script: PeerScript,
        deadline: Duration,
    ): Pair<WaitAnswer, Duration> {
        var answer: WaitAnswer = WaitAnswer.Ended("the read never ended")
        var at = Duration.ZERO
        VirtualPair.with(options) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            var stream: QuicStream? = null
            var done = false
            val holding =
                launch {
                    client.acceptEachStream {
                        // A stream is there once a byte of it is: one that is no part of the scenario.
                        (this as QuicStream).read { readByte() }.fold({ }, { error("$it") })
                        stream = this
                        awaitCancellation()
                    }
                }
            val sends = server.open().getOrElse { throw AssertionError("no stream: $it") }.send
            launch { sends.seam.write(bufferOf(listOf(0)), SendEnd.More) }
            pair.runUntil { stream != null }
            // The scenario begins one flight from now, so its first piece can be there as the read is asked.
            val origin = pair.now().nanoseconds + pair.oneWay

            suspend fun runTo(due: Duration) = (due - pair.now().nanoseconds).let { if (it.isPositive()) pair.runFor(it) }
            val writing =
                launch {
                    for (piece in script.pieces) {
                        val leaves = piece.at + origin - pair.oneWay - pair.now().nanoseconds
                        if (leaves.isPositive()) pair.feedTimer.until(Nanos(pair.clock.at.value + leaves.inWholeNanoseconds))
                        sends.seam.write(bufferOf(piece.bytes), SendEnd.More)
                    }
                }
            runTo(origin)
            launch {
                answer =
                    stream!!.read(Deadline.Within(deadline), atLeast = 3) { List(remaining) { readByte().toInt() } }.fold(
                        { WaitAnswer.Answered(it) },
                        { if (it is DeadlinePassed) WaitAnswer.Passed else WaitAnswer.Ended("$it") },
                    )
                // To the millisecond, as the suite's scenarios are.
                at = (pair.now().nanoseconds - origin).inWholeMilliseconds.milliseconds
                done = true
            }
            pair.runUntil(within = 30.minutes) { done }
            writing.cancel()
            holding.cancel()
        }
        return answer to at
    }

    private fun bufferOf(bytes: List<Int>): ReadBuffer =
        BufferFactory.deterministic().allocate(bytes.size.bytes).apply {
            for (byte in bytes) writeByte(byte.toByte())
            resetForRead()
        }
}

class StreamReadWaitVirtualTests : WaitSuite(QuicStreamReadWait)
