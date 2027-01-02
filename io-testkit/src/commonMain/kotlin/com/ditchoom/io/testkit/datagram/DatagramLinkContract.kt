@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.io.testkit.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramInbox
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** How the kit learns that a link wants its loop: what a loop that sleeps on the link would be woken by. */
interface LinkNews {
    /** How many times the link has told so far. Only grows. */
    fun told(): Int

    /** Returns true once [told] is more than [seen], or false after [within] without news. Real time. */
    suspend fun after(
        seen: Int,
        within: Duration,
    ): Boolean

    companion object {
        /** The news of a link that wakes its loop itself ([LinkWaits.Callbacks]): the kit takes the place of the loop. */
        fun of(link: DatagramLink): LinkNews {
            val waits = link.waits
            check(waits is LinkWaits.Callbacks) {
                "a link that waits on $waits is waited on by the loop of its own engine: give the kit a LinkNews of that"
            }
            val count = AtomicInt(0)
            waits.wake.install { count.incrementAndFetch().let { } }
            return object : LinkNews {
                override fun told(): Int = count.load()

                override suspend fun after(
                    seen: Int,
                    within: Duration,
                ): Boolean =
                    withContext(Dispatchers.Default) {
                        val start = TimeSource.Monotonic.markNow()
                        while (count.load() <= seen) {
                            if (start.elapsedNow() > within) return@withContext false
                            delay(1)
                        }
                        true
                    }
            }
        }
    }
}

/** Whether a link can be told to take no more, and to take again: for the rule about room. */
sealed interface RoomControl {
    /** The link cannot be filled from the outside (a socket on the open network): the rule about room is left out. */
    data object Uncontrolled : RoomControl

    /** The peer stops taking what the link sends ([stop]), and takes it again ([resume]). */
    @Value
    class Controlled(
        val stop: () -> Unit,
        val resume: () -> Unit,
    ) : RoomControl
}

/** A link under test, and its peer. */
interface DatagramLinkRig {
    val link: DatagramLink

    /** What the link tells its loop: [LinkNews.of] for a link that wakes its loop itself. */
    val news: LinkNews

    /** Puts a datagram of [size] bytes in front of the link, as its peer sent it. Any thread. Returns at once. */
    fun arrive(size: Int)

    /** How many datagrams the peer has taken of what the link sent, since the last call. */
    fun peerTook(): Int

    val room: RoomControl get() = RoomControl.Uncontrolled

    /** The memory the kit lends the link for its slots: a platform whose sockets read and write only native memory says which. */
    val memory: BufferFactory get() = BufferFactory.Default

    /**
     * Whether closing the link itself wakes what waits on it. True for a link that wakes its loop ([LinkWaits.Callbacks]); false where the
     * loop that owns the link wakes its own wait when it closes the link (our socket links), and the rule is left out.
     */
    val closeWakesItself: Boolean get() = true

    /** Called at the end of every rule: what the rig opened is closed. */
    fun dispose() {}
}

/**
 * The rules of a [DatagramLink] of one's own, as checks on a [DatagramLinkRig]. Each check returns, or fails with a message that
 * says which rule a link broke and how it was seen. [DatagramLinkContract] runs them under the test framework; a link whose rig can
 * only be made inside a test calls them itself.
 */
object DatagramLinkRules {
    private const val SLOT = 64
    private val WAIT = 2.seconds

    private fun inbox(rig: DatagramLinkRig) = DatagramInbox(rig.memory, 16, SLOT)

    private fun outbox(rig: DatagramLinkRig) = DatagramOutbox(rig.link, rig.memory, 16, SLOT)

    private fun datagram(
        rig: DatagramLinkRig,
        size: Int,
    ): PlatformBuffer =
        rig.memory.allocate(size.coerceAtLeast(1).bytes).also { buffer ->
            for (i in 0 until size) buffer[i] = (i and 0x7F).toByte()
        }

    /** Receives until nothing waits: the lengths of what came, in order. */
    fun drain(
        link: DatagramLink,
        inbox: DatagramInbox,
    ): List<Int> {
        val lengths = ArrayList<Int>()
        var more = true
        var passes = 0
        while (more) {
            if (++passes >
                10_000
            ) {
                fail("the link says more waits after ${lengths.size} datagrams, for ever: a receive that gives nothing must say Empty")
            }
            val count =
                when (val result = link.receive(inbox)) {
                    is ReceiveResult.Got -> result.count.also { more = false }
                    is ReceiveResult.Backlog -> result.count
                    ReceiveResult.Empty -> 0.also { more = false }
                    is ReceiveResult.PeerRefused -> 0
                    is ReceiveResult.Refused -> fail("the link refused a receive while it was open: ${result.refusal}")
                }
            for (i in 0 until count) lengths += inbox.length(i)
        }
        return lengths
    }

    /** A wake comes whether the datagram was there before we asked, arrives while we read, or after a receive found nothing. */
    suspend fun wakes(rig: DatagramLinkRig) {
        val link = rig.link
        val inbox = inbox(rig)
        // Before: it arrived before the first receive. A link that has it at once gives it to that receive; one that hears of it a moment later
        // (a platform that calls back) wakes the loop for it. Either way it is received, and none is lost.
        val first = rig.news.told()
        rig.arrive(10)
        var before = drain(link, inbox)
        if (before.isEmpty() && rig.news.after(first, WAIT)) before = drain(link, inbox)
        assertEquals(listOf(10), before, "a datagram that arrived before the first receive was neither received nor announced within $WAIT")
        // After: a receive found nothing; what comes next must wake the loop.
        var seen = rig.news.told()
        assertEquals(emptyList(), drain(link, inbox), "nothing waits, yet a receive gave something")
        seen = maxOf(seen, rig.news.told())
        rig.arrive(11)
        if (!rig.news.after(seen, WAIT)) {
            fail(
                "a datagram arrived after a receive found nothing, and the link did not wake its loop within $WAIT: its `waits` never fired",
            )
        }
        assertEquals(listOf(11), drain(link, inbox), "the wake came, and a receive did not find the datagram that caused it")
        // While: arrivals from another thread while the loop reads. Every one is received, each through a wake or a read already under way.
        val total = 200
        val producer =
            withContext(Dispatchers.Default) {
                async {
                    for (n in 1..total) {
                        rig.arrive(1 + n % 40)
                        if (n % 7 == 0) delay(1)
                    }
                }
            }
        var got = 0
        while (got < total) {
            val before = rig.news.told()
            val lengths = drain(link, inbox)
            got += lengths.size
            if (got < total && lengths.isEmpty() && !rig.news.after(before, WAIT)) {
                fail(
                    "$got of $total datagrams were received, then no wake came within $WAIT: the wake of an arrival that came while a receive was under way was lost",
                )
            }
        }
        producer.await()
        assertEquals(total, got, "datagrams were received more than once or not at all")
    }

    /** After "no room", the link says so (its `sendWait`, the record's outcome), and when room comes again it wakes the loop (RoomWake.Signalled) or is simply asked again. */
    suspend fun roomAgain(rig: DatagramLinkRig) {
        val room =
            when (val control = rig.room) {
                is RoomControl.Controlled -> control
                is RoomControl.Uncontrolled -> return
            }
        val link = rig.link
        val out = outbox(rig)
        room.stop()
        var put = 0
        var blocked = false
        var passes = 0
        while (!blocked) {
            if (++passes >
                10_000
            ) {
                fail("the peer takes nothing and the link never said no room after $put datagrams: a full link answers WouldBlock")
            }
            while (!out.isFull) {
                check(out.put(PeerKey.Unknown, PeerKey.Unknown, datagram(rig, 20)) == com.ditchoom.sansio.Put.Taken)
                put++
            }
            val before = out.count
            when (val result = link.send(out)) {
                is SendResult.Took -> {
                    out.consume(result.count)
                    if (out.count > 0) {
                        blocked = true
                        assertTrue(
                            out.outcome(0) === RecordOutcome.WouldBlock || out.outcome(0) === RecordOutcome.NoBuffers,
                            "the record the link did not take must be settled WouldBlock or NoBuffers, not ${out.outcome(0)}",
                        )
                        assertTrue(before > out.count || result.count == 0, "Took reported more than it took")
                    }
                }
                is SendResult.Refused -> fail("the link refused a send while it was open: ${result.refusal}")
            }
        }
        assertTrue(
            link.sendWait != SendWait.Open,
            "a send ended on no room, and `sendWait` still says Open: the loop would not know to wait for room",
        )
        val seen = rig.news.told()
        room.resume()
        if (link.roomWake == RoomWake.Signalled && !rig.news.after(seen, WAIT)) {
            fail(
                "room came again after no room and the link did not wake its loop within $WAIT: roomWake says Signalled, so its `waits` must fire",
            )
        }
        var tries = 0
        while (out.count > 0) {
            if (++tries > 10_000) fail("room came again and the link still took nothing")
            when (val result = link.send(out)) {
                is SendResult.Took -> out.consume(result.count)
                is SendResult.Refused -> fail("the link refused a send after room came again: ${result.refusal}")
            }
        }
        var taken = rig.peerTook()
        val start = TimeSource.Monotonic.markNow()
        while (taken < put && start.elapsedNow() < WAIT) {
            delay(1)
            taken += rig.peerTook()
        }
        assertEquals(put, taken, "datagrams the link said it took did not reach the peer, or reached it twice")
    }

    /** A close wakes what waits on the link, so that its loop learns it ended. */
    suspend fun closeWakesWhatWaits(rig: DatagramLinkRig) {
        if (!rig.closeWakesItself) return
        val seen = rig.news.told()
        withContext(Dispatchers.Default) {
            async {
                delay(20)
                assertSame(LinkClosed.Closed, rig.link.close())
            }
        }
        if (!rig.news.after(seen, WAIT)) {
            fail(
                "the link was closed while the loop waited on it, and it did not wake the loop within $WAIT: the loop would sleep on a closed link",
            )
        }
    }

    /** A datagram larger than a slot is dropped and counted, and the next one arrives whole. */
    suspend fun anArrivalLargerThanTheSlot(rig: DatagramLinkRig) {
        val link = rig.link
        val inbox = inbox(rig)
        rig.arrive(SLOT + 1)
        rig.arrive(10)
        val lengths = ArrayList<Int>()
        val start = TimeSource.Monotonic.markNow()
        while (lengths.isEmpty() && start.elapsedNow() < WAIT) {
            lengths += drain(link, inbox)
            if (lengths.isEmpty()) delay(1)
        }
        assertEquals(listOf(10), lengths, "a datagram larger than a slot was handed over cut or whole, or the one after it was lost")
        assertEquals(1L, inbox.truncatedCount, "the datagram larger than a slot was not counted with `truncated`")
    }

    /** Closing twice says Closed twice, and every call after the close is refused. */
    suspend fun theEndIsToldOnce(rig: DatagramLinkRig) {
        val link = rig.link
        assertSame(LinkClosed.Closed, link.close(), "the first close")
        assertSame(LinkClosed.Closed, link.close(), "a second close must be harmless, not a failure")
        val sent = link.send(outbox(rig))
        assertTrue(
            sent is SendResult.Refused && sent.refusal === DatagramRefusal.LinkRefusal.Closed,
            "a send after the close must be refused as Closed, not $sent",
        )
        val received = link.receive(inbox(rig))
        assertTrue(
            received is ReceiveResult.Refused && received.refusal === DatagramRefusal.LinkRefusal.Closed,
            "a receive after the close must be refused as Closed, not $received",
        )
    }

    /** After the close a send settles no record and a receive fills no slot. */
    suspend fun nothingIsTouchedAfterClose(rig: DatagramLinkRig) {
        val link = rig.link
        assertSame(LinkClosed.Closed, link.close())
        val out = outbox(rig)
        check(out.put(PeerKey.Unknown, PeerKey.Unknown, datagram(rig, 10)) == com.ditchoom.sansio.Put.Taken)
        val spySends = SpySends(out)
        val spySlots = SpySlots(inbox(rig))
        rig.arrive(10)
        link.send(spySends)
        link.receive(spySlots)
        assertEquals(
            0,
            spySends.settled,
            "a send after the close settled ${spySends.settled} records: the link touched memory it was told is not its own any more",
        )
        assertEquals(0, spySlots.filled, "a receive after the close filled ${spySlots.filled} slots")
    }

    private class SpySends(
        private val inner: DatagramOutbox,
    ) : SendRecords by inner {
        var settled = 0

        override fun settle(
            index: Int,
            outcome: RecordOutcome,
        ) {
            settled++
            inner.settle(index, outcome)
        }
    }

    private class SpySlots(
        private val inner: DatagramInbox,
    ) : ReceiveRecords by inner {
        var filled = 0

        override fun fill(
            index: Int,
            offset: Int,
            length: Int,
        ) {
            filled++
            inner.fill(index, offset, length)
        }

        override fun from(
            index: Int,
            family: PeerFamily,
            port: Int,
            hi: Long,
            lo: Long,
            scope: Int,
        ) = inner.from(index, family, port, hi, lo, scope)
    }
}

/**
 * What every [DatagramLink] of one's own does, whatever it is a link to. A link's tests subclass it once, saying how to make a rig
 * ([rig]: a link and its peer, fresh for every test), and inherit one test per rule of [DatagramLinkRules]. The checks run under
 * JUnit 4 and JUnit 5 alike, as [com.ditchoom.io.testkit.ByteLinkContract]'s do.
 */
abstract class DatagramLinkContract {
    /** A link with nothing waiting and nothing queued, and its peer; fresh for every test. */
    protected abstract suspend fun rig(): DatagramLinkRig

    private fun rule(check: suspend (DatagramLinkRig) -> Unit): TestResult =
        runTest {
            val rig = rig()
            try {
                check(rig)
            } finally {
                rig.dispose()
            }
        }

    @Test
    @JupiterTest
    fun aWakeComesBeforeWhileAndAfterWeAsk() = rule(DatagramLinkRules::wakes)

    @Test
    @JupiterTest
    fun roomComesAgainAfterNoRoom() = rule(DatagramLinkRules::roomAgain)

    @Test
    @JupiterTest
    fun aCloseWakesWhatWaits() = rule(DatagramLinkRules::closeWakesWhatWaits)

    @Test
    @JupiterTest
    fun anArrivalLargerThanTheSlotIsDroppedAndCounted() = rule(DatagramLinkRules::anArrivalLargerThanTheSlot)

    @Test
    @JupiterTest
    fun theEndIsToldOnce() = rule(DatagramLinkRules::theEndIsToldOnce)

    @Test
    @JupiterTest
    fun nothingIsTouchedAfterTheClose() = rule(DatagramLinkRules::nothingIsTouchedAfterClose)
}
