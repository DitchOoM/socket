package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.testing.ByteSink
import com.ditchoom.quic.quiche.core.testing.peerKeyOf
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A real core client and server on virtual time over the shared hostile link ([FakeDatagramLink]), on every target: the
 * handshake and a bulk echo finish with every byte intact however the network loses, reorders, duplicates and delays the
 * datagrams, and a NAT that rebinds the client's address mid-flow does not end the connection. Each run draws from a seed,
 * so a failure replays.
 */
class HostileLinkVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    @Test
    fun aBulkEchoArrivesIntactOverLossReorderingDuplicationAndJitter() {
        for (seed in SEEDS) {
            VirtualPair.with(
                options,
                oneWay = 20.milliseconds,
                linkSeed = seed,
                network = {
                    both {
                        delay(0.milliseconds, jitter = 15.milliseconds)
                        dropBurst(0.03, 2)
                        delay(probability = 0.1, by = 40.milliseconds)
                        duplicate(probability = 0.05, spacing = 3.milliseconds)
                    }
                },
            ) { pair ->
                val echoed = echoThrough(pair)
                assertEquals(BULK, echoed.size, "seed $seed: every byte came back")
                assertEquals(pattern(BULK).toList(), echoed.toList(), "seed $seed: in order and unchanged")
                val counts = pair.link.counts
                assertTrue(
                    counts.lost > 0 && counts.duplicated > 0 && counts.reordered > 0,
                    "seed $seed: the link was hostile: ${counts.sent} sent, ${counts.lost} lost",
                )
            }
        }
    }

    /**
     * The link corrupts a byte in one datagram of every seven, each way, from the tenth: quiche's packet protection rejects
     * each (a flipped ciphertext byte fails authentication), loss recovery sends the packet again, and no changed byte ever
     * reaches the application.
     */
    @Test
    fun aCorruptedDatagramIsRejectedByQuicheAndRetransmittedNeverDelivered() {
        for (seed in SEEDS) {
            VirtualPair.with(
                options,
                oneWay = 20.milliseconds,
                linkSeed = seed,
                network = { both { corruptEvery(n = 7, offset = CORRUPT_AT, flipMask = 0x01, from = 10) } },
            ) { pair ->
                val echoed = echoThrough(pair, size = SMALL * 8)
                assertEquals(pattern(SMALL * 8).toList(), echoed.toList(), "seed $seed: in order and unchanged")
                assertTrue(pair.link.counts.corrupted > 0, "seed $seed: the link corrupted datagrams")
                assertTrue(
                    pair.clientFirstPath().lost > 0,
                    "seed $seed: the client's quiche rejected corrupted datagrams and recovered them as lost packets",
                )
            }
        }
    }

    @Test
    fun theSameSeedDrawsTheSameNetworkAndSoTheSameRun() {
        fun run(seed: Long): List<Long> {
            val counts = ArrayList<Long>()
            VirtualPair.with(
                options,
                oneWay = 20.milliseconds,
                linkSeed = seed,
                network = {
                    both {
                        delay(0.milliseconds, jitter = 10.milliseconds)
                        drop(probability = 0.04)
                        duplicate(probability = 0.04)
                    }
                },
            ) { pair ->
                echoThrough(pair, size = SMALL)
                counts += listOf(pair.link.counts.sent, pair.link.counts.lost, pair.link.counts.duplicated)
            }
            return counts
        }
        val first = run(11L)
        assertTrue(first[1] > 0 || first[2] > 0, "the run saw losses or duplicates, so equal fates mean something: $first")
        assertEquals(first, run(11L), "a seed and a script replay to the same fates")
    }

    @Test
    fun aNatRebindingTheClientMidFlowKeepsTheConnectionAndTheBytes() =
        VirtualPair.with(options, oneWay = 20.milliseconds) { pair ->
            val server = acceptWhileTimeRuns(pair).public()
            val client = pair.client.connection.public()
            val handling = launch { server.acceptEachStream { echo(this as QuicStream) } }
            try {
                var echoed = 0
                var done = false
                launch {
                    val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                    assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(bytes(SMALL), SendEnd.More))
                    pair.link.rebind(End.Client, peerKeyOf("127.0.0.1", pair.clientPort() + REBOUND_BY))
                    assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(bytes(SMALL), SendEnd.Finish))
                    assertEquals(ScopedRead.End.PeerFinished, stream.receive.seam.readEach { echoed += it.remaining() })
                    done = true
                }
                pair.runUntil(within = 60.seconds) { done }
                assertEquals(2 * SMALL, echoed, "both writes, one before the rebinding and one after, came back")
            } finally {
                handling.cancel()
            }
        }

    /**
     * The server's accepted connection, with the pair's virtual time running while it is awaited: on a lossy link the
     * server may not have established when the client has, and its last flight is only retransmitted as time moves.
     */
    private suspend fun kotlinx.coroutines.CoroutineScope.acceptWhileTimeRuns(pair: VirtualPair): CoreConnection {
        val accepted = async { pair.accept() }
        pair.runUntil(within = 60.seconds) { accepted.isCompleted }
        return accepted.await()
    }

    /** Echoes [size] patterned bytes through a server that echoes, and returns what came back. */
    private suspend fun kotlinx.coroutines.CoroutineScope.echoThrough(
        pair: VirtualPair,
        size: Int = BULK,
    ): ByteArray {
        val server = acceptWhileTimeRuns(pair).public()
        val client = pair.client.connection.public()
        val handling = launch { server.acceptEachStream { echo(this as QuicStream) } }
        try {
            val back = ByteSink()
            var done = false
            launch {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                val sent = pattern(size)
                var at = 0
                while (at < size) {
                    val piece = minOf(CHUNK, size - at)
                    val buffer = BufferPool.io.allocate(piece.bytes)
                    for (i in 0 until piece) buffer.writeByte(sent[at + i])
                    buffer.resetForRead()
                    assertIs<StreamWrite.Written>(
                        stream.send.seam.writeAndFree(
                            buffer,
                            if (at + piece ==
                                size
                            ) {
                                SendEnd.Finish
                            } else {
                                SendEnd.More
                            },
                        ),
                    )
                    at += piece
                }
                assertEquals(
                    ScopedRead.End.PeerFinished,
                    stream.receive.seam.readEach { chunk -> repeat(chunk.remaining()) { back.write(chunk.readByte().toInt()) } },
                )
                done = true
            }
            pair.runUntil(within = 300.seconds) { done }
            return back.toByteArray()
        } finally {
            handling.cancel()
        }
    }

    private suspend fun echo(stream: QuicStream) {
        val got = ByteSink()
        stream.receive.seam.readEach { chunk -> repeat(chunk.remaining()) { got.write(chunk.readByte().toInt()) } }
        val all = got.toByteArray()
        val buffer = BufferPool.io.allocate(all.size.bytes)
        for (b in all) buffer.writeByte(b)
        buffer.resetForRead()
        stream.send.seam.writeAndFree(buffer, SendEnd.Finish)
    }

    private fun bytes(size: Int) =
        BufferPool.io.allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    /** A pattern that tells a lost, repeated or moved byte from the right one. */
    private fun pattern(size: Int): ByteArray = ByteArray(size) { ((it * 31) xor (it shr 8)).toByte() }

    private companion object {
        val SEEDS = listOf(1L, 2L, 3L)
        const val BULK = 256 * 1024
        const val SMALL = 4 * 1024
        const val CHUNK = 16 * 1024
        const val REBOUND_BY = 1000

        /** Past a short header (one byte, a connection id, a packet number), inside the protected payload. */
        const val CORRUPT_AT = 26
    }
}
