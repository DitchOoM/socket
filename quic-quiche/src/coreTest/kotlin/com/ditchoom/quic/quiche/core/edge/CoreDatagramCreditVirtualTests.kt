@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.outcome.End
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionStats
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.core.conn.BatchLease
import com.ditchoom.quic.quiche.core.conn.BatchReader
import com.ditchoom.quic.quiche.core.conn.BatchWaiter
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.DatagramBox
import com.ditchoom.quic.quiche.core.conn.Datagrams
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.conn.LEND_WINDOW
import com.ditchoom.quic.quiche.core.conn.Receipt
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The receive side of a connection's datagrams against quiche's receive queue on a virtual link: a receiver that holds
 * what it was lent while datagrams arrive is a stall of exactly that many datagrams. Within the queue's length it loses
 * none; past it, it loses exactly the excess, oldest first, every one counted once, at a statistics read and at the
 * connection's end; one lend takes every datagram held and the steps after it never go back to the connection; a parked
 * receiver is woken by the first arrival; a cancelled one takes nothing; and a connection holds at most its lend window
 * of datagram slots.
 */
class CoreDatagramCreditVirtualTests {
    private fun options(
        recvQueueLen: Int,
        datagrams: DatagramSupport =
            DatagramSupport.Enabled(
                DatagramOptions.Default
                    .withRecvQueueLen(
                        (DatagramQueueLength.of(recvQueueLen) as DatagramQueueLength.Made.Ok).length,
                    ).withSendQueueLen((DatagramQueueLength.of(SEND_QUEUE) as DatagramQueueLength.Made.Ok).length),
            ),
    ) = QuicClientOptions.Default
        .withApplicationProtocols(listOf(ApplicationProtocol("test")))
        .withCertificateCheck(QuicCertificateCheck.Skipped)
        .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
        .withPmtuDiscovery(PmtuDiscovery.Off)
        .withDatagrams(datagrams)

    @Test
    fun aReceiverHoldingItsBatchLosesNothingWhileArrivalsStayWithinTheQueue() =
        VirtualPair.with(options(QUEUE)) { pair ->
            val receiver = pair.accept()
            takeFirst(pair, receiver)
            send(pair, 1..QUEUE)
            assertEquals(0L, statsOf(pair, receiver).datagramDrops.receiveQueue, "a stall within the queue drops none")
            assertEquals((1..QUEUE).toList(), read(pair, receiver, QUEUE), "every one is delivered, in order")
            assertParks(pair, receiver)
        }

    @Test
    fun aReceiverHoldingItsBatchLosesExactlyTheExcessOverTheQueueOldestFirstAndEveryDatagramIsCountedOnce() =
        VirtualPair.with(options(QUEUE)) { pair ->
            val receiver = pair.accept()
            takeFirst(pair, receiver)
            send(pair, 1..FLOOD)
            val stats = statsOf(pair, receiver)
            assertEquals((FLOOD - QUEUE).toLong(), stats.datagramDrops.receiveQueue, "the excess over the queue, counted: $stats")
            val delivered = read(pair, receiver, QUEUE)
            assertEquals((FLOOD - QUEUE + 1..FLOOD).toList(), delivered, "the newest are kept, in order")
            assertEquals(1 + FLOOD.toLong(), stats.datagramsReceived, "the link lost none")
            assertEquals(
                stats.datagramsReceived,
                1L + delivered.size + stats.datagramDrops.receiveQueue,
                "every datagram quiche received was delivered or counted dropped, none both",
            )
            repeat(
                3,
            ) { assertEquals((FLOOD - QUEUE).toLong(), statsOf(pair, receiver).datagramDrops.receiveQueue, "read again: counted once") }
            receiver.closeNow(QuicError.NoError)
            pair.runUntil { receiver.end() is EdgeEnd.Ended }
            assertEquals((FLOOD - QUEUE).toLong(), receiver.counts.datagramsOverflowed, "and once more at the end: still once")
        }

    @Test
    fun aStoppedReceiverKeepsTheNewestFourAndCountsTheRestAtTheConnectionsEndWithoutAStatisticsRead() =
        VirtualPair.with(options(4)) { pair ->
            val receiver = pair.accept()
            takeFirst(pair, receiver)
            send(pair, 1..SMALL_FLOOD)
            assertEquals((SMALL_FLOOD - 3..SMALL_FLOOD).toList(), read(pair, receiver, 4), "the newest four, in order")
            send(pair, 1..SMALL_FLOOD)
            receiver.closeNow(QuicError.NoError)
            pair.runUntil { receiver.end() is EdgeEnd.Ended }
            assertEquals(
                2L * (SMALL_FLOOD - 4),
                receiver.counts.datagramsOverflowed,
                "every drop is counted once the connection ended, without a statistics read",
            )
        }

    @Test
    fun dropsAreCountedWhereTheReceiverStood() =
        VirtualPair.with(options(4)) { pair ->
            val receiver = pair.accept()
            takeFirst(pair, receiver)
            send(pair, 1..SMALL_FLOOD)
            assertEquals(SMALL_FLOOD - 4L, statsOf(pair, receiver).datagramDrops.receiveQueue)
            assertEquals(
                Drops(away = SMALL_FLOOD - 4L, parked = 0L, told = 0L),
                dropsBy(pair, receiver),
                "a receiver away with its batch fell behind",
            )
            read(pair, receiver, 4)
            val parked = async(start = CoroutineStart.UNDISPATCHED) { stepFirst(receiver) }
            pair.runFor(pair.oneWay)
            assertFalse(parked.isCompleted, "nothing is held: the step parks")
            send(pair, 1..SMALL_FLOOD)
            assertEquals(SMALL_FLOOD - 3, parked.await(), "the parked step is lent the newest four and takes the oldest of them")
            assertEquals(
                Drops(away = SMALL_FLOOD - 4L, parked = 0L, told = SMALL_FLOOD - 4L),
                dropsBy(pair, receiver),
                "the reads after the one that told the parked receiver outran the queue before it was lent",
            )
        }

    @Test
    fun dropsWhileAToldReceiverHasNotLentAgainAreTheHostsNotTheBoxs() =
        VirtualPair.with(options(4)) { pair ->
            val receiver = pair.accept()
            val told = ToldReader()
            lendTo(pair, receiver, told)
            send(pair, 1..1)
            assertEquals(1, told.told, "the first arrival told the parked receiver")
            send(pair, 2..SMALL_FLOOD)
            assertEquals(SMALL_FLOOD - 4L, statsOf(pair, receiver).datagramDrops.receiveQueue)
            assertEquals(
                Drops(away = 0L, parked = 0L, told = SMALL_FLOOD - 4L),
                dropsBy(pair, receiver),
                "the receiver was told and did not lend again: none of the drops is the box's",
            )
        }

    @Test
    fun aToldReceiverLentAgainTakesExactlyWhatItWasToldAndNothingMore() =
        VirtualPair.with(options(QUEUE)) { pair ->
            val receiver = pair.accept()
            val told = ToldReader()
            lendTo(pair, receiver, told)
            send(pair, 1..3)
            assertEquals(1, told.told, "told once, by the first arrival, however many followed")
            assertEquals(0, told.lent, "told is not lent: the datagrams stay in quiche's queue")
            lendTo(pair, receiver, told)
            assertEquals(3, told.lent, "lent exactly the three held")
            assertEquals(3, inside(pair, receiver, -1) { it.pressure.largestLend })
            assertEquals(1L, inside(pair, receiver, -1L) { it.pressure.lends }, "one lend took them all")
        }

    @Test
    fun aParkedStepIsWokenByTheFirstArrival() =
        VirtualPair.with(options(QUEUE)) { pair ->
            val receiver = pair.accept()
            val got = async(start = CoroutineStart.UNDISPATCHED) { stepFirst(receiver) }
            pair.runFor(pair.oneWay * 4)
            assertFalse(got.isCompleted, "nothing was sent: the step stays parked")
            queue(pair, 1..1)
            pair.runUntil(within = pair.oneWay * 2) { got.isCompleted }
            assertEquals(1, got.await(), "the first arrival woke it")
        }

    @Test
    fun oneLendTakesEveryDatagramHeldAndTheStepsAfterItDoNotGoBackToTheConnection() =
        VirtualPair.with(options(QUEUE)) { pair ->
            val receiver = pair.accept()
            send(pair, 1..COUNT)
            assertEquals((1..COUNT).toList(), read(pair, receiver, COUNT))
            assertEquals(1L, inside(pair, receiver, -1L) { it.pressure.lends }, "$COUNT steps, one lend")
            assertEquals(COUNT, inside(pair, receiver, -1) { it.pressure.largestLend }, "which took every datagram held")
        }

    @Test
    fun datagramsArrivingBetweenTwoStepsOfABatchAreTakenByTheNextLendAfterTheRestOfTheBatch() =
        VirtualPair.with(options(QUEUE)) { pair ->
            val receiver = pair.accept()
            send(pair, 1..3)
            assertEquals(listOf(1), read(pair, receiver, 1), "the first step is lent all three")
            send(pair, 4..6)
            assertEquals((2..6).toList(), read(pair, receiver, 5), "the rest of the batch, then the later arrivals, in order, none lost")
            assertEquals(2L, inside(pair, receiver, -1L) { it.pressure.lends })
            assertParks(pair, receiver)
        }

    @Test
    fun aCancelledParkedStepTakesNothingAndTheNextOneGetsTheDatagram() =
        VirtualPair.with(options(QUEUE)) { pair ->
            val receiver = pair.accept()
            val parked = async(start = CoroutineStart.UNDISPATCHED) { stepFirst(receiver) }
            assertFalse(parked.isCompleted)
            parked.cancelAndJoin()
            send(pair, 2..2)
            assertEquals(listOf(2), read(pair, receiver, 1))
            assertEquals(0L, statsOf(pair, receiver).datagramDrops.receiveQueue)
        }

    @Test
    fun aConnectionWithDatagramsOffAnswersTheFlowIsClosed() =
        VirtualPair.with(options(QUEUE, DatagramSupport.Disabled)) { pair ->
            val receiver = pair.accept()
            val closed = assertIs<DatagramReceipt.Closed>(receiver.coreDatagrams.receiveStep(DatagramHandler { }))
            assertIs<End.WeClosed>(closed.end)
        }

    @Test
    fun aConnectionHoldsAtMostItsLendWindowOfSlotsAfterAFlood() =
        VirtualPair.with(options(BIG_QUEUE)) { pair ->
            val receiver = pair.accept()
            takeFirst(pair, receiver)
            send(pair, 1..BIG_QUEUE)
            assertEquals(BIG_QUEUE, read(pair, receiver, BIG_QUEUE).size, "the flood fit the queue")
            val slots = inside(pair, receiver, -1) { it.slotsHeld() }
            assertTrue(slots in 1..LEND_WINDOW, "slots held after the flood: $slots; the lend window is $LEND_WINDOW")
        }

    /** The receiver takes the first datagram, whose batch of one it has read out, so it is away until it steps again. */
    private suspend fun CoroutineScope.takeFirst(
        pair: VirtualPair,
        receiver: CoreConnection,
    ) {
        val first = async(start = CoroutineStart.UNDISPATCHED) { stepFirst(receiver) }
        send(pair, 0..0)
        pair.runUntil { first.isCompleted }
        assertEquals(0, first.await(), "the first datagram")
    }

    /** One step, answering the number the datagram it read carries. */
    private suspend fun stepFirst(receiver: CoreConnection): Int {
        var number = -1
        assertSame(ReceiveStep.Delivered, receiver.coreDatagrams.receiveStep(DatagramHandler { number = it.payload.readShort().toInt() }))
        return number
    }

    /** [count] steps, each answered, and the numbers they read. */
    private suspend fun CoroutineScope.read(
        pair: VirtualPair,
        receiver: CoreConnection,
        count: Int,
    ): List<Int> {
        val numbers = ArrayList<Int>(count)
        repeat(count) {
            val step = async(start = CoroutineStart.UNDISPATCHED) { stepFirst(receiver) }
            if (!step.isCompleted) pair.runUntil { step.isCompleted }
            numbers += step.await()
        }
        return numbers
    }

    /** The next step waits: nothing more is held, and it is cancelled so it takes nothing. */
    private suspend fun CoroutineScope.assertParks(
        pair: VirtualPair,
        receiver: CoreConnection,
    ) {
        val step = async(start = CoroutineStart.UNDISPATCHED) { stepFirst(receiver) }
        pair.runFor(pair.oneWay * 2)
        assertFalse(step.isCompleted, "nothing is left to take")
        step.cancelAndJoin()
    }

    /** The client sends one datagram numbered by each of [numbers], all queued before its loop runs, and the link carries them. */
    private suspend fun send(
        pair: VirtualPair,
        numbers: IntRange,
    ) {
        queue(pair, numbers)
        pair.runFor(pair.oneWay * 3)
    }

    /** The client queues one datagram numbered by each of [numbers]; none leaves before the pair runs. */
    private fun queue(
        pair: VirtualPair,
        numbers: IntRange,
    ) {
        val channel = pair.client.connection.coreDatagrams
        for (n in numbers) {
            val payload = payloadOf(n)
            assertSame(DatagramSend.Sent, channel.send(payload), "send $n")
            payload.freeIfNeeded()
        }
    }

    private fun payloadOf(n: Int): PlatformBuffer =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            writeShort(n.toShort())
            repeat(PAYLOAD - 2) { writeByte(0) }
            resetForRead()
        }

    private suspend fun CoroutineScope.statsOf(
        pair: VirtualPair,
        connection: CoreConnection,
    ): QuicConnectionStats {
        val read = async(start = CoroutineStart.UNDISPATCHED) { connection.stats() }
        pair.runUntil { read.isCompleted }
        return assertIs<QuicStatsRead.Read>(read.await()).stats
    }

    /** Drops counted by where the batch receiver stood. */
    private data class Drops(
        val away: Long,
        val parked: Long,
        val told: Long,
    )

    private suspend fun dropsBy(
        pair: VirtualPair,
        connection: CoreConnection,
    ): Drops =
        inside(pair, connection, Drops(-1L, -1L, -1L)) {
            Drops(it.pressure.dropsWhileAway, it.pressure.dropsWhileParked, it.pressure.dropsWhileTold)
        }

    /** [reader] is lent what [connection]'s box holds, inside it: with none held, it parks there. */
    private suspend fun lendTo(
        pair: VirtualPair,
        connection: CoreConnection,
        reader: BatchWaiter,
    ) {
        val lent = CompletableDeferred<Unit>()
        connection.conn.submit(
            object : ConnWork() {
                override fun run(inside: Inside) {
                    when (val datagrams = inside.datagrams) {
                        is Datagrams.On ->
                            when (datagrams.box.lend(reader) { inside.now() }) {
                                Receipt.Delivered -> reader.lease.lent()
                                Receipt.Parked -> Unit
                            }
                        is Datagrams.Off -> Unit
                    }
                    lent.complete(Unit)
                }

                override fun gone(end: ConnEnd) {
                    lent.complete(Unit)
                }
            },
            CallerPlace.HandToLoop,
        )
        pair.runUntil { lent.isCompleted }
    }

    /** A batch receiver that is told datagrams arrived and lends again only when the test says, as one whose thread the host does not run. */
    private class ToldReader : BatchWaiter {
        var told = 0
        var lent = 0

        override val lease = BatchLease()
        override val parking = BatchReader.Parked(this)

        override fun lent(
            buffer: PlatformBuffer,
            length: Int,
        ) {
            lent++
        }

        override fun arrived() {
            told++
        }

        override fun connectionEnded(end: ConnEnd) = Unit
    }

    /** What [read] answers of [connection]'s datagram box, inside it; [gone] once it ended. */
    private suspend fun <T> inside(
        pair: VirtualPair,
        connection: CoreConnection,
        gone: T,
        read: (DatagramBox) -> T,
    ): T {
        val answer = CompletableDeferred<T>()
        connection.conn.submit(
            object : ConnWork() {
                override fun run(inside: Inside) {
                    when (val datagrams = inside.datagrams) {
                        is Datagrams.On -> answer.complete(read(datagrams.box))
                        is Datagrams.Off -> answer.complete(gone)
                    }
                }

                override fun gone(end: ConnEnd) {
                    answer.complete(gone)
                }
            },
            CallerPlace.HandToLoop,
        )
        pair.runUntil { answer.isCompleted }
        return answer.await()
    }

    private companion object {
        /** Small datagrams, so a packet carries many and quiche's queue can fill inside one receive. */
        const val PAYLOAD = 16
        const val QUEUE = 32
        const val COUNT = 6
        const val FLOOD = 100
        const val SMALL_FLOOD = 20
        const val BIG_QUEUE = 600
        const val SEND_QUEUE = 2_048
    }
}
