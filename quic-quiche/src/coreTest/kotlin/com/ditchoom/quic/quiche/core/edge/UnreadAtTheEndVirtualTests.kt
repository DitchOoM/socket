@file:OptIn(InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.readKeeping
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.outcome.End as StreamEnd

/**
 * What a slow reader gets of a stream whose connection ended first: every byte that had arrived, in pieces as large as it asks for, then the stream's own
 * end if that had arrived too, else the connection's. However the connection ended, and wherever the bytes were when it did.
 */
class UnreadAtTheEndVirtualTests {
    /** How the connection ends under the reader. */
    private enum class Ending { SilentTooLong, PeerClosed }

    private enum class Fin { Arrived, NotSent }

    /** What the reader did before the end. */
    private enum class Before { ReadNothing, KeptSome }

    /** The next byte the reader is to see. */
    private class Seen(
        var at: Int,
    ) {
        fun takes(
            from: ReadBuffer,
            count: Int = from.remaining(),
        ) = repeat(count) {
            val byte = from.readByte()
            if (byte != at.toByte()) throw AssertionError("byte $at was $byte")
            at++
        }
    }

    @Test
    fun aReadIsShownAsManyBytesInOnePieceAsItNeedsWhereverTheEndLeftThem() =
        eachCase { fin, reads, seen, case ->
            // Every need crosses from what the reader kept into what the end read out, or from one piece of that into the next.
            while (seen.at < SIZE) {
                val need = minOf(NEED, SIZE - seen.at)
                val had =
                    reads.seam.readKeeping(atLeast = ReadAtLeast.of(need.bytes)) { shown ->
                        val count = shown.remaining()
                        seen.takes(shown, need)
                        count
                    }
                if (had.getOrElse { throw AssertionError("$need bytes from ${seen.at} on: $it ($case)") } < need) throw AssertionError(case)
            }
            assertEnd(fin, reads.seam.readKeeping { throw AssertionError("bytes after the last") }.fold({ it }, { it }), case)
        }

    @Test
    fun aReadThatNeedsMoreThanWillComeIsToldTheStreamsOwnEndAndLosesNothing() =
        eachCase { fin, reads, seen, case ->
            while (seen.at < SIZE - LEFT) {
                val need = minOf(NEED, SIZE - LEFT - seen.at)
                reads.seam
                    .readKeeping(atLeast = ReadAtLeast.of(need.bytes)) { seen.takes(it, need) }
                    .getOrElse { throw AssertionError("$it ($case)") }
            }
            val short = reads.seam.readKeeping(atLeast = ReadAtLeast.of((LEFT + 1).bytes)) { throw AssertionError("fewer than it needs") }
            assertEnd(fin, assertIs<ScopedRead.EndedShort>(short.fold({ it }, { it }), case).end, case)
            reads.seam.readKeeping { seen.takes(it) }
            assertEquals(SIZE, seen.at, case)
            assertEnd(fin, reads.seam.readKeeping { throw AssertionError("bytes after the last") }.fold({ it }, { it }), case)
        }

    /** A link asked for once the connection ended, on a stream nothing had read: it reads what a link that was there before would have. */
    @Test
    fun aLinkMadeAfterTheEndReadsWhatHadArrived() {
        for (ending in Ending.entries) {
            for (fin in Fin.entries) {
                afterTheEnd(ending, fin, Before.ReadNothing) { reads ->
                    val seen = Seen(0)
                    val into = BufferFactory.deterministic().allocate(NEED.bytes)
                    var end = ""
                    val told =
                        object : LinkReads {
                            override fun bytes(count: Int) = Unit

                            override fun finished() {
                                end = "finished"
                            }

                            override fun ended(end: StreamEnd) = connectionEnded()

                            private fun connectionEnded() {
                                end = "the connection's"
                            }
                        }
                    reads.link().run { link ->
                        while (end.isEmpty()) {
                            into.resetForWrite()
                            link.read(into, told)
                            into.resetForRead()
                            seen.takes(into)
                        }
                    }
                    into.freeNativeMemory()
                    assertEquals(SIZE, seen.at, "$ending, $fin")
                    assertEquals(if (fin == Fin.Arrived) "finished" else "the connection's", end, "$ending, $fin")
                }
            }
        }
    }

    private fun assertEnd(
        fin: Fin,
        told: Any,
        case: String,
    ) = when (fin) {
        Fin.Arrived -> assertEquals<Any>(ScopedRead.End.PeerFinished, told, case)
        Fin.NotSent -> assertIs<ScopedRead.End.ConnectionEnded>(told, case).let { }
    }

    private fun eachCase(body: suspend (Fin, CoreReceiveStream, Seen, String) -> Unit) {
        for (ending in Ending.entries) {
            for (fin in Fin.entries) {
                for (before in Before.entries) {
                    val read = if (before == Before.KeptSome) 1 else 0
                    afterTheEnd(ending, fin, before) { body(fin, it, Seen(read), "$ending, $fin, $before") }
                }
            }
        }
    }

    /** The client sends [SIZE] bytes and the FIN or not; the server read as [before] says when the connection ended as [ending] says; then [after] runs. */
    private fun afterTheEnd(
        ending: Ending,
        fin: Fin,
        before: Before,
        after: suspend (CoreReceiveStream) -> Unit,
    ) = VirtualPair.with(OPTIONS) { pair ->
        val server = pair.accept()
        val client = pair.client.connection
        val began = CompletableDeferred<CoreReceiveStream>()
        var sent = false
        launch {
            val stream = client.openStream()
            stream.writeFully(pattern(0, FIRST), 1.hours)
            // The rest comes once the reader kept what it leaves of the first, and stays in quiche.
            began.await()
            stream.writeFully(pattern(FIRST, SIZE), 1.hours)
            if (fin == Fin.Arrived) stream.finishWriting()
            sent = true
        }
        launch {
            val taken = receiveOf(server)
            when (before) {
                Before.ReadNothing -> Unit
                Before.KeptSome ->
                    taken.seam
                        .readKeeping(atLeast = ReadAtLeast.of(FIRST.bytes)) { assertEquals(0, it.readByte()) }
                        .getOrElse { throw AssertionError("$it") }
            }
            began.complete(taken)
        }
        pair.runUntil { sent }
        pair.runFor(pair.oneWay * 8)
        when (ending) {
            Ending.SilentTooLong -> {
                pair.link.impair(End.Client) { drop(probability = 1.0) }
                pair.link.impair(End.Server) { drop(probability = 1.0) }
            }
            Ending.PeerClosed -> launch { client.close(QuicError.NoError) }
        }
        pair.runUntil(within = IDLE * 4) { server.end() is EdgeEnd.Ended }
        var done = false
        launch {
            after(began.await())
            done = true
        }
        pair.runUntil { done }
        server.edge.giveUp()
    }

    private suspend fun receiveOf(server: CoreConnection): CoreReceiveStream =
        when (val it = PublicStreams(server, server.codes).incoming(server.halves.accept())) {
            is CoreReceiveStream -> it
            is CoreBidiStream -> it.receive
        }

    private fun pattern(
        from: Int,
        until: Int,
    ): PlatformBuffer =
        BufferFactory.deterministic().allocate((until - from).bytes).apply {
            for (at in from until until) writeByte(at.toByte())
            resetForRead()
        }

    private companion object {
        const val FIRST = 1_000

        /** More than the end reads out in one piece, twice. */
        const val SIZE = 150_001
        const val NEED = 15_000
        const val LEFT = 10
        val IDLE = 2.seconds
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(IDLE) as IdleTimeout.After.Made.Ok).timeout)
                .withPmtuDiscovery(PmtuDiscovery.Off)
                .withIncomingStreams(IncomingStreams.Accept())
    }
}
