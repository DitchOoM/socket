@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.trySend
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The bound of one sending call, on virtual time and a stream whose peer reads nothing: it is one for the wait for the turn and the wait for
 * room together, and one that passes with nothing of the message queued leaves the stream as it was.
 */
class SendBoundVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)

    private fun oneByte(): PlatformBuffer =
        BufferFactory.managed().allocate(1.bytes).also {
            it.writeByte(1)
            it.resetForRead()
        }

    private fun Outcome<Unit, Failure>.why(): Any = fold({ "written" }, { it })

    /** A stream with no room for one more byte, once the pair is quiet. */
    private suspend fun fullStream(pair: VirtualPair): CoreSendStream {
        pair.accept()
        val connection = pair.client.connection
        val stream = CoreSendStream(connection, connection.halves.openSendOnly(), connection.codes)
        var refusedAt = -1L
        while (refusedAt != pair.now()) {
            refusedAt = pair.now()
            while (stream.trySend(oneByte()).fold({ true }, { false })) refusedAt = -1L
            pair.runFor(QUIET)
            if (stream.trySend(oneByte()).fold({ true }, { false })) refusedAt = -1L else refusedAt = pair.now()
        }
        return stream
    }

    @Test
    fun theWaitForTheTurnAndTheWaitForRoomShareOneBound() =
        VirtualPair.with(options) { pair ->
            val stream = fullStream(pair)
            val began = pair.now()
            // Has the turn for the first 60 ms.
            val before = launch { stream.awaitRoom(Deadline.Within(TURN)) }
            pair.runFor(Duration.ZERO)
            var told: Any = "waiting"
            var toldAt = -1L
            launch {
                told = stream.write(oneByte(), Deadline.Within(BOUND)).why()
                toldAt = pair.now()
            }
            pair.runUntil { toldAt >= 0L }
            before.join()
            assertIs<DeadlinePassed>(told)
            assertEquals(BOUND.inWholeMilliseconds, (toldAt - began) / 1_000_000, "ms from the call to its end")
        }

    @Test
    fun aBoundThatPassesWithNothingOutLeavesTheStreamAsItWas() =
        VirtualPair.with(options) { pair ->
            val stream = fullStream(pair)
            var first: Any = "waiting"
            launch { first = stream.write(oneByte(), Deadline.Within(BOUND)).why() }
            pair.runUntil { first != "waiting" }
            assertIs<DeadlinePassed>(first)
            var second: Any = "waiting"
            launch { second = stream.write(oneByte(), Deadline.Within(BOUND)).why() }
            pair.runUntil { second != "waiting" }
            assertIs<DeadlinePassed>(assertIs<Failure>(second), "no reset ended the stream")
            // A reset would answer with the end of the direction.
            assertIs<Verdict.Writing>(stream.verdict())
        }

    private companion object {
        val QUIET = 500.milliseconds
        val TURN = 60.milliseconds
        val BOUND = 100.milliseconds
    }
}
