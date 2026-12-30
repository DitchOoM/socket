@file:OptIn(ExperimentalDatagramApi::class, com.ditchoom.udp.InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.ConcurrentReceiveException
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.DatagramMaxAge
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramOverflow
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionStats
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The core's datagram send and receive on a real client and server over a virtual link: every outcome is a result, a
 * send queued or refused allocates nothing, the incoming maximum age, one receiver at a time, and the accounting of
 * every datagram an overrun sender and a slow receiver could not carry.
 */
class CoreDatagramSendTests {
    private fun options(datagrams: DatagramOptions) =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withDatagrams(DatagramSupport.Enabled(datagrams))

    @Test
    fun everySendOutcomeIsAResultAndNoneIsAnException() =
        VirtualPair.with(
            options(DatagramOptions.Default.withSendQueueLen((DatagramQueueLength.of(DEPTH) as DatagramQueueLength.Made.Ok).length)),
        ) { pair ->
            pair.accept()
            val channel = pair.client.connection.coreDatagrams
            val payload = payloadOf(SMALL)
            // The loop does not run while the test sends, so the queue fills to its depth exactly.
            repeat(QUEUED) { assertSame(DatagramAnswer.Queued, channel.offer(payload), "send $it") }
            val full = assertIs<DatagramAnswer.QueueFull>(channel.offer(payload))
            assertSame(full, channel.offer(payload), "a channel's QueueFull is made once")
            val max = channel.maxPayload.toIntOrThrow()
            assertEquals(DatagramAnswer.TooLarge((max + 1).bytes, max.bytes), channel.offer(payloadOf(max + 1)))
            pair.runFor(100.milliseconds)
            assertSame(DatagramAnswer.Queued, channel.offer(payload), "the queue drained into quiche")
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runFor(1.milliseconds)
            assertIs<DatagramAnswer.ConnectionEnded>(
                channel.offer(payload),
                "a send after the close point is refused, not queued to never leave",
            )
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            val ended = assertIs<DatagramAnswer.ConnectionEnded>(channel.offer(payload))
            assertIs<QuicConnectionEnd.Closed.ByUs.App>(ended.end)
            assertFailsWith<QuicCloseException>("the exception form of send still raises the close") {
                channel.sendRaising(payload)
            }
            payload.freeIfNeeded()
        }

    @Test
    fun datagramsQueuedWhenAGracefulCloseBeginsAreDroppedAndCountedAndLaterSendsRefused() =
        VirtualPair.with(
            options(DatagramOptions.Default.withSendQueueLen((DatagramQueueLength.of(DEPTH) as DatagramQueueLength.Made.Ok).length)),
        ) { pair ->
            val serverSide = pair.accept()
            val channel = pair.client.connection.coreDatagrams
            val payload = payloadOf(SMALL)
            repeat(QUEUED) { assertSame(DatagramAnswer.Queued, channel.offer(payload)) }
            // The close joins the connection's work behind the sends, before any of them was fed to quiche.
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { pair.client.connection.end() is EdgeEnd.Ended }
            assertEquals(QUEUED.toLong(), pair.client.connection.counts.datagramsDroppedAtClose, "dropped at the close point, counted")
            assertEquals(0L, serverSide.counts.datagramsOverflowed + received(pair, serverSide), "none of them left")
            assertIs<DatagramAnswer.ConnectionEnded>(channel.offer(payload))
            payload.freeIfNeeded()
        }

    /** Datagrams [connection] received: none waiting for a receive once one finds nothing within a round trip. */
    private suspend fun kotlinx.coroutines.CoroutineScope.received(
        pair: VirtualPair,
        connection: CoreConnection,
    ): Long {
        val got = async(start = CoroutineStart.UNDISPATCHED) { connection.coreDatagrams.receiveDatagram() }
        pair.runFor(pair.oneWay * 2)
        return when (val received = if (got.isCompleted) got.await() else null.also { got.cancel() }) {
            is SingleDatagramReceive.Received -> 1L.also { received.buffer.freeIfNeeded() }
            else -> 0L
        }
    }

    @Test
    fun aConnectionWithoutDatagramsAnswersNotNegotiated() =
        VirtualPair.with(options(DatagramOptions.Default).withDatagrams(DatagramSupport.Disabled)) { pair ->
            pair.accept()
            val channel = pair.client.connection.coreDatagrams
            assertSame(DatagramAnswer.NotNegotiated, channel.offer(payloadOf(SMALL)))
            assertIs<SingleDatagramReceive.Closed>(channel.receiveDatagram())
        }

    /**
     * Each window is measured in [MEASURED_ROUNDS] rounds and judged by its least: a send's own allocation recurs every
     * round, HotSpot's once-per-class work on the sending thread does not. The thread that requests a method's first C2
     * compile resolves that class's string constants on its own count; `-XX:-TieredCompilation
     * -XX:CompileThreshold=28000` puts that request inside the refused window.
     */
    @Test
    fun aSendQueuedOrRefusedAllocatesNothing() = sendsAllocateNothing("native", payloadOf(SMALL))

    /** A heap payload is copied from its array, never through a moved position or a copied-out array. */
    @Test
    fun aHeapSendQueuedOrRefusedAllocatesNothing() = sendsAllocateNothing("heap", heapPayloadOf(SMALL))

    /** A payload with neither address nor array is copied byte by index. */
    @Test
    fun aSendOfABufferWithNeitherAddressNorArrayAllocatesNothing() = sendsAllocateNothing("indexed", Indexed(heapPayloadOf(SMALL)))

    private class Indexed(
        inner: PlatformBuffer,
    ) : ReadBuffer by inner

    private fun sendsAllocateNothing(
        kind: String,
        payload: ReadBuffer,
    ) = VirtualPair.with(
        options(DatagramOptions.Default.withSendQueueLen((DatagramQueueLength.of(DEPTH) as DatagramQueueLength.Made.Ok).length)),
    ) { pair ->
        pair.accept()
        val channel = pair.client.connection.coreDatagrams
        // Every cell is given its memory, and every path through a send is run once.
        repeat(WARM_ROUNDS) {
            while (channel.offer(payload) === DatagramAnswer.Queued) Unit
            repeat(REFUSED) { channel.offer(payload) }
            pair.runFor(100.milliseconds)
        }
        val self = Thread.currentThread().id
        var sent = 0
        var answeredOtherwise = 0
        // Two sets of rounds, each the smallest of its own: the sends that queue (from an empty queue), then the sends a full queue refuses.
        val queued =
            AllocationWindows.roundsOn(
                longArrayOf(self),
                MEASURED_ROUNDS,
                afterEach = { round ->
                    assertEquals(QUEUED, sent, "round $round: the queue was empty when the measured sends began")
                    pair.runFor(100.milliseconds)
                },
            ) {
                sent = 0
                while (channel.offer(payload) === DatagramAnswer.Queued) sent++
            }
        val refused =
            AllocationWindows.roundsOn(
                longArrayOf(self),
                MEASURED_ROUNDS,
                beforeEach = { while (channel.offer(payload) === DatagramAnswer.Queued) Unit },
                afterEach = { pair.runFor(100.milliseconds) },
            ) {
                repeat(REFUSED) { if (channel.offer(payload) !is DatagramAnswer.QueueFull) answeredOtherwise++ }
            }
        println(
            "[core datagram send allocation, $kind] $QUEUED sends queued: ${queued.all(0).joinToString()} B; " +
                "$REFUSED refused: ${refused.all(0).joinToString()} B",
        )
        assertEquals(0, answeredOtherwise, "every measured send at a full queue was refused as QueueFull")
        assertEquals(0L, queued.smallest(0), "$QUEUED sends queued, rounds ${queued.all(0).joinToString()} B")
        assertEquals(0L, refused.smallest(0), "$REFUSED sends refused at a full queue, rounds ${refused.all(0).joinToString()} B")
        assertEquals(SMALL, payload.remaining(), "the payload was never moved")
        payload.freeIfNeeded()
    }

    @Test
    fun aSecondReceiverWhileOneWaitsIsTypedMisuse() =
        VirtualPair.with(options(DatagramOptions.Default)) { pair ->
            val serverSide = pair.accept()
            val server = serverSide.coreDatagrams
            val first = async(start = CoroutineStart.UNDISPATCHED) { server.receiveDatagram() }
            assertSame(SingleDatagramReceive.Overlapped, server.receiveDatagram())
            assertFailsWith<ConcurrentReceiveException> { serverSide.datagramChannel().receiveCopied() }
            assertSame(
                DatagramAnswer.Queued,
                pair.client.connection.coreDatagrams
                    .offer(payloadOf(SMALL)),
            )
            pair.runUntil { first.isCompleted }
            assertIs<SingleDatagramReceive.Received>(first.await()).buffer.freeIfNeeded()
            val next = async(start = CoroutineStart.UNDISPATCHED) { server.receiveDatagram() }
            assertTrue(next.isActive, "once the first receive returned, another may wait")
            pair.client.connection.coreDatagrams
                .offer(payloadOf(SMALL))
            pair.runUntil { next.isCompleted }
            assertIs<SingleDatagramReceive.Received>(next.await()).buffer.freeIfNeeded()
        }

    @Test
    fun aReceivedDatagramPastTheIncomingAgeIsDroppedWhenItWouldBeDeliveredAndCounted() =
        VirtualPair.with(options(DatagramOptions.Default.withIncomingMaxAge(DatagramMaxAge.Within(AGE)))) { pair ->
            val serverSide = pair.accept()
            val client = pair.client.connection.coreDatagrams
            repeat(STALE) { client.offer(payloadOf(SMALL, seed = it)) }
            pair.runFor(AGE * 3)
            client.offer(payloadOf(SMALL, seed = FRESH))
            pair.runFor(pair.oneWay * 2)
            val got = async(start = CoroutineStart.UNDISPATCHED) { serverSide.coreDatagrams.receiveDatagram() }
            pair.runUntil { got.isCompleted }
            val buffer = assertIs<SingleDatagramReceive.Received>(got.await()).buffer
            assertEquals(FRESH.toByte(), buffer.readByte(), "the stale datagrams were passed over for the fresh one")
            buffer.freeIfNeeded()
            val stats = statsOf(pair, serverSide)
            assertEquals(STALE.toLong(), stats.datagramDrops.expiredIncoming)
            assertEquals(
                stats.datagramsReceived,
                1 + stats.datagramDrops.expiredIncoming + stats.datagramDrops.receiveQueue,
                "received = delivered + dropped",
            )
        }

    @Test
    fun aBufferSentThroughAnEncoderArrivesAsItWasAfterAnEncodersOwnPrefix() =
        VirtualPair.with(options(DatagramOptions.Default)) { pair ->
            val serverSide = pair.accept()
            val client = pair.client.connection.coreDatagrams
            val payload = payloadOf(SMALL, seed = 1)
            assertSame(DatagramAnswer.Queued, client.offer(payload, PrefixedBytes))
            pair.runFor(pair.oneWay * 2)
            val got = async(start = CoroutineStart.UNDISPATCHED) { serverSide.coreDatagrams.receiveDatagram() }
            pair.runUntil { got.isCompleted }
            val buffer = assertIs<SingleDatagramReceive.Received>(got.await()).buffer
            assertEquals(PREFIX, buffer.readByte(), "the prefix the encoder wrote before the buffer")
            assertEquals(List(SMALL) { (it + 1).toByte() }, List(buffer.remaining()) { buffer.readByte() }, "the buffer's own bytes")
            buffer.freeIfNeeded()
            payload.freeIfNeeded()
        }

    /** A value that is a prefix byte, then a buffer's bytes: what a protocol's datagram frame is. */
    private object PrefixedBytes : Encoder<ReadBuffer> {
        override fun encode(
            buffer: WriteBuffer,
            value: ReadBuffer,
            context: EncodeContext,
        ) {
            buffer.writeByte(PREFIX)
            Bytes.encode(buffer, value, context)
        }
    }

    @Test
    fun anOverrunRefusingSenderAndASlowReceiverAccountForEveryDatagram() =
        accountsForEveryDatagram(
            DatagramOptions.Default
                .withRecvQueueLen(
                    (DatagramQueueLength.of(RECEIVE_DEPTH) as DatagramQueueLength.Made.Ok).length,
                ).withSendQueueLen((DatagramQueueLength.of(DEPTH) as DatagramQueueLength.Made.Ok).length),
        )

    @Test
    fun anOverrunEvictingSenderWithAMaximumAgeAccountsForEveryDatagram() =
        accountsForEveryDatagram(
            DatagramOptions.Default
                .withRecvQueueLen(
                    (
                        DatagramQueueLength.of(
                            RECEIVE_DEPTH,
                        ) as DatagramQueueLength.Made.Ok
                    ).length,
                ).withSendQueueLen(
                    (
                        DatagramQueueLength.of(
                            DEPTH,
                        ) as DatagramQueueLength.Made.Ok
                    ).length,
                ).withOverflow(
                    DatagramOverflow.EvictOldest,
                ).withOutgoingMaxAge(DatagramMaxAge.Within(AGE))
                .withIncomingMaxAge(DatagramMaxAge.Within(AGE)),
        )

    /**
     * Bursts far past the send queue's depth, with the loop running only between bursts, and a receiver that reads only
     * after the last: attempts = sent + refused, sent = what quiche sent + evicted + expired + unsendable, and
     * received = delivered + dropped + expired.
     */
    private fun accountsForEveryDatagram(datagrams: DatagramOptions) =
        VirtualPair.with(options(datagrams)) { pair ->
            val serverSide = pair.accept()
            val client = pair.client.connection.coreDatagrams
            val payload = payloadOf(SMALL)
            var accepted = 0L
            var refused = 0L
            repeat(BURSTS) {
                repeat(BURST) {
                    when (client.offer(payload)) {
                        is DatagramAnswer.Queued -> accepted++
                        is DatagramAnswer.QueueFull -> refused++
                        is DatagramAnswer.TooLarge, is DatagramAnswer.NotQueued -> error("unexpected")
                    }
                }
                pair.runFor(AGE / 2)
            }
            pair.runFor(1.seconds)
            val sender = statsOf(pair, pair.client.connection)
            assertEquals((BURSTS * BURST).toLong(), accepted + refused, "attempts = accepted + refused")
            assertEquals(refused, sender.datagramDrops.refusedQueueFull)
            assertEquals(
                accepted,
                sender.datagramsSent + sender.datagramDrops.run { evicted + expiredOutgoing + unsendable },
                "accepted = sent + evicted + expired + unsendable: $sender",
            )
            when (datagrams.overflow) {
                is DatagramOverflow.RefuseNew -> assertTrue(refused > 0, "the overrun refused some sends")
                is DatagramOverflow.EvictOldest ->
                    assertTrue(
                        refused == 0L && sender.datagramDrops.evicted > 0,
                        "the overrun evicted: $sender",
                    )
            }
            var delivered = 0L
            while (true) {
                val got = async(start = CoroutineStart.UNDISPATCHED) { serverSide.coreDatagrams.receiveDatagram() }
                pair.runFor(pair.oneWay)
                if (!got.isCompleted) {
                    got.cancel()
                    pair.runFor(pair.oneWay)
                    break
                }
                assertIs<SingleDatagramReceive.Received>(got.await()).buffer.freeIfNeeded()
                delivered++
            }
            val receiver = statsOf(pair, serverSide)
            assertEquals(sender.datagramsSent, receiver.datagramsReceived, "the link loses nothing")
            assertTrue(receiver.datagramDrops.receiveQueue + receiver.datagramDrops.expiredIncoming > 0, "the slow receiver dropped some")
            assertEquals(
                receiver.datagramsReceived,
                delivered + receiver.datagramDrops.receiveQueue + receiver.datagramDrops.expiredIncoming,
                "received = delivered + dropped + expired: $receiver",
            )
            payload.freeIfNeeded()
        }

    private suspend fun kotlinx.coroutines.CoroutineScope.statsOf(
        pair: VirtualPair,
        connection: CoreConnection,
    ): QuicConnectionStats {
        val read = async(start = CoroutineStart.UNDISPATCHED) { connection.stats() }
        pair.runUntil { read.isCompleted }
        return assertIs<QuicStatsRead.Read>(read.await()).stats
    }

    /** A count the core keeps: every one it reports is counted. */

    private fun payloadOf(
        size: Int,
        seed: Int = 0,
    ): PlatformBuffer =
        BufferPool.io.allocate((maxOf(size, 1)).bytes).apply {
            repeat(size) { writeByte((it + seed).toByte()) }
            resetForRead()
        }

    private fun heapPayloadOf(size: Int): PlatformBuffer =
        BufferFactory.managed().allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val DEPTH = 64

        /** What an empty send path admits before the loop runs: the whole depth, nothing being in quiche's queue or at the door. */
        const val QUEUED = DEPTH
        const val RECEIVE_DEPTH = 8
        const val SMALL = 64
        const val PREFIX: Byte = 0x7a
        const val WARM_ROUNDS = 3

        /** Rounds of each measured window; a once-per-class allocation on the sending thread falls in one of them. */
        const val MEASURED_ROUNDS = 8
        const val REFUSED = 10_000
        const val STALE = 3
        const val FRESH = 77
        const val BURSTS = 6
        const val BURST = 400
        val AGE = 100.milliseconds
    }
}
