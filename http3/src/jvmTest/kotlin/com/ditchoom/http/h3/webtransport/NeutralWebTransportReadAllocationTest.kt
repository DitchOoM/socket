@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.BufferFactory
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.lang.management.ManagementFactory
import java.util.IdentityHashMap
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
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
            val sentAll = CompletableDeferred<Unit>()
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
                            val payload = BufferFactory.managed().allocate((TOTAL_READS * UNIT).bytes)
                            repeat(TOTAL_READS * UNIT / 8) { payload.writeLong(it.toLong()) }
                            payload.resetForRead()
                            try {
                                stream.send.write(payload, SendEnd.Finish)
                                sentAll.complete(Unit)
                            } finally {
                                payload.freeIfNeeded()
                            }
                        }
                    }
                },
                onRequest = { },
            ) {
                val session = sessions.connect("https://localhost:${port.number}/wt", client)
                val stream = session.openBidiStream()
                val go = BufferFactory.managed().allocate(2.bytes).also { it.writeText("go"); it.resetForRead() }
                stream.write(go)
                go.freeIfNeeded()
                withTimeout(30.seconds) { sentAll.await() }
                // What the peer sent has arrived at the stream (the peer's write returned: it is in flight; give it the loopback).
                delay(500.milliseconds)
                val buffers = IdentityHashMap<ReadBuffer, Unit>()
                var units = 0L
                var expected = 0L
                val rounds = ArrayList<Long>()
                repeat(WARM_UP + ROUNDS) { round ->
                    val before = allocated()
                    repeat(READS) {
                        stream
                            .read(atLeast = UNIT) {
                                val own = unguarded()
                                if (!buffers.containsKey(own)) buffers[own] = Unit
                                val low = readLong()
                                val high = readLong()
                                if (low == expected / 8 && high == expected / 8 + 1) units++
                                expected += UNIT.toLong()
                            }.fold({ }, { fail("no bytes: $it") })
                    }
                    val after = allocated()
                    if (round >= WARM_UP) rounds += after - before
                }
                println(
                    "[neutral webtransport stream read allocation] $READS reads per round: ${rounds.joinToString()} B; " +
                        "${buffers.size} distinct buffers lent over ${(WARM_UP + ROUNDS) * READS} reads",
                )
                assertEquals((WARM_UP + ROUNDS).toLong() * READS, units, "every read was one unit of the payload, in order")
                assertEquals(0L, rounds.min(), "read rounds ${rounds.joinToString()} B")
                assertTrue(
                    buffers.size * 10 < (WARM_UP + ROUNDS) * READS,
                    "${buffers.size} buffers were lent for ${(WARM_UP + ROUNDS) * READS} reads: reads copy",
                )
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
        const val TOTAL_READS = (WARM_UP + ROUNDS) * READS
    }
}
