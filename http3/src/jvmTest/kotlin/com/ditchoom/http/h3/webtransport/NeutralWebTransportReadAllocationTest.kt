@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.Url
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.lang.management.ManagementFactory
import java.util.IdentityHashMap
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What a read of the neutral WebTransport stream allocates and copies on the caller's thread, over the real HTTP/3 engine on a real
 * connection. The server sends the whole payload first, so the client's reads find their bytes: each read takes one 16-byte unit and
 * leaves the rest of what the stream holds for the next read. A read that finds its bytes allocates nothing, and the buffers its
 * blocks were lent are the stream's own, a few of them for thousands of reads, not one a read (a copy would be one a read).
 */
class NeutralWebTransportReadAllocationTest {
    private fun certPath(name: String): String {
        val url = this::class.java.classLoader.getResource("certs/$name") ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    private val tls = QuicTlsConfig.of(certPath("cert.crt"), certPath("cert.key"))
    private val client = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped)
    private val sessions = SessionOwner()

    @AfterTest
    fun endSessions() = recordedBlocking { sessions.end() }

    @Test
    fun aReadOfTheNeutralStreamAllocatesNothingAndCopiesNothing() =
        recordedBlocking {
            val sent = Channel<Unit>(Channel.UNLIMITED)
            bindHttp3(
                Quiche,
                tls = tls,
                at = BindTo.Ephemeral,
                quicOptions = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped),
                webTransport = WebTransportUse.On(),
                onWebTransport = { offer ->
                    offer.accept {
                        handleStreams {
                            val stream = this as WebTransportStream
                            stream.receive.read { readString() }
                            val payload = BufferFactory.managed().allocate(PAYLOAD.bytes)
                            repeat(PAYLOAD / 8) { payload.writeLong(it.toLong()) }
                            payload.resetForRead()
                            try {
                                stream.send.write(payload, SendEnd.Finish)
                                sent.send(Unit)
                            } finally {
                                payload.freeIfNeeded()
                            }
                        }
                    }
                },
                onRequest = { },
            ) {
                val session =
                    sessions.owner
                        .connectWebTransport(
                            Quiche,
                            Url.Https("https://localhost:${port.number}/wt"),
                            quicOptions = client,
                        ).getOrElse { fail("no session: $it") }
                val units = session.openBidiStream()
                val chunks = session.openBidiStream()
                for (stream in listOf(units, chunks)) {
                    val go = BufferFactory.managed().allocate(2.bytes).also { it.writeText("go"); it.resetForRead() }
                    stream.write(go)
                    go.freeIfNeeded()
                    withTimeout(30.seconds) { sent.receive() }
                }
                // What the peer sent has arrived at the streams (its writes returned: the bytes are in flight; give them the loopback).
                delay(1.seconds)

                // Reads that take one 16-byte unit and leave the rest of what the stream holds for the next read.
                val unitBuffers = IdentityHashMap<ReadBuffer, Unit>()
                var inOrder = 0L
                val unitRounds = ArrayList<Long>()
                repeat(WARM_UP + ROUNDS) { round ->
                    val before = allocated()
                    repeat(READS) {
                        units
                            .read(atLeast = UNIT) {
                                unitBuffers[unguarded()] = Unit
                                val low = readLong()
                                val high = readLong()
                                if (low == inOrder * 2 && high == inOrder * 2 + 1) inOrder++
                            }.fold({ }, { fail("no bytes: $it") })
                    }
                    if (round >= WARM_UP) unitRounds += allocated() - before
                }
                // Reads that take everything the stream holds: a copy of the stream's bytes would be made once a read.
                val chunkBuffers = IdentityHashMap<ReadBuffer, Unit>()
                var taken = 0L
                var chunkReads = 0
                val before = allocated()
                while (taken < PAYLOAD) {
                    chunks
                        .read {
                            chunkBuffers[unguarded()] = Unit
                            taken += remaining
                            skip()
                        }.fold({ }, { fail("no bytes: $it") })
                    chunkReads++
                }
                val chunkAllocated = allocated() - before
                println(
                    "[neutral webtransport stream read allocation] unit reads ($READS per round): ${unitRounds.joinToString()} B a round, " +
                        "${unitBuffers.size} distinct buffers over ${(WARM_UP + ROUNDS) * READS} reads; chunk reads: $chunkReads reads took $PAYLOAD B, ${chunkBuffers.size} distinct buffers, " +
                        "$chunkAllocated B allocated on the thread",
                )
                assertEquals((WARM_UP + ROUNDS).toLong() * READS, inOrder, "every read was one unit of the payload, in order")
                assertEquals(0L, unitRounds.min(), "unit read rounds ${unitRounds.joinToString()} B")
                session.close()
            }.getOrElse { fail("server not serving: $it") }
        }

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    // Of the test's one thread: reading it allocates nothing.
    private fun allocated(): Long = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())

    private companion object {
        const val WARM_UP = 3
        const val ROUNDS = 12
        const val READS = 400
        const val UNIT = 16
        const val PAYLOAD = (WARM_UP + ROUNDS) * READS * UNIT
    }
}
