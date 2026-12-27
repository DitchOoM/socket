@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, InternalSansIoApi::class, InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.writeText
import com.ditchoom.io.chunk.FactoryChunkMemory
import com.ditchoom.io.chunk.KeptMemory
import com.ditchoom.io.chunk.ReceiveChunkPool
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Backlog
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.CreditedRun
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Unread
import com.ditchoom.sansio.Want
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [KeptMemory] at the lane: what one flow does not read is moved together once kept pieces hold a good part of the link's read buffers, so
 * it holds its own size and not that of what came between it.
 */
class PackedPiecesTests {
    private class Flow {
        val credit = Credit()
        val backlog = Backlog()
        val kept = ArrayList<ByteSegments>()

        fun text(): String {
            val all = StringBuilder()
            for (piece in kept) piece.forEachRun { run -> for (i in run.position() until run.limit()) all.append(run[i].toInt().toChar()) }
            return all.toString()
        }

        fun letGo() {
            for (piece in kept) piece.close()
            kept.clear()
        }
    }

    /** A read is a [UNIT] of a flow nobody reads, or none, and then `-` to its end, which is read at once. */
    private class Shared(
        private val unit: Int,
    ) : Machine {
        val flows = HashMap<Char, Flow>()

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            for (one in flows.values) one.backlog.unread = one.kept.sumOf { it.size.inWholeBytes }
            while (input.bytes.remaining() >= unit) {
                val of = input.bytes[input.bytes.position()].toInt().toChar()
                val flow = flows.getOrPut(of) { Flow() }
                var left = if (of == READ && unit == UNIT) input.bytes.remaining() else unit
                while (left > 0) {
                    val piece = input.keep(left, flow.credit, flow.backlog)
                    left -= piece.size.inWholeBytes.toInt()
                    if (of == READ) piece.close() else flow.kept.add(piece)
                }
            }
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next = Next.Idle

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private object LazyLink : ByteLink {
        override val info: LinkInfo get() = LinkInfo.ByteStream
        override val readsWithoutBuffer: Boolean get() = true

        override suspend fun read(
            into: WriteBuffer,
            to: LinkReads,
        ) = Unit

        override suspend fun write(
            portion: Portion,
            to: LinkWrites,
        ) = Unit

        override suspend fun finish(to: LinkWrites) = Unit

        override fun stop(code: EndCode) = Unit

        override suspend fun abort(code: EndCode) = Unit

        override suspend fun close() = Unit
    }

    /** [pieces]: how many octets a piece has. */
    private class Rig(
        pieces: Int = UNIT,
    ) {
        /** How often the pool told that a read may be possible again. */
        var woken = 0
        val memory = FactoryChunkMemory(BufferFactory.Default)
        val bounds =
            DriveBounds(chunkBytes = CHUNK, chunks = CHUNKS, maxMessageBytes = 65_536, stagingBytes = 1024, maxQueuedSendBytes = 4096)
        val pool = ReceiveChunkPool(CHUNK, CHUNKS, memory) { woken++ }
        val machine = Shared(pieces)
        val lane = DriverLane(machine, LazyLink, pool, memory, bounds, LaneWake { })
        private var at = 0L

        init {
            lane.start(Nanos(0))
        }

        /** Whether a read was granted: [text] arrived with it. */
        fun reads(text: String): Boolean {
            at++
            if (lane.grantRead(Nanos(at)) != DriverLane.Grant.Go) return false
            lane.room.take().writeText(text)
            lane.reads.bytes(text.length)
            lane.turn(DriverLane.READ, Nanos(at))
            return true
        }

        /** Chunks that hold something now. */
        fun held(): Int = pool.lentNow

        fun close() {
            for (flow in machine.flows.values) flow.letGo()
            assertEquals(true, pool.allHome, "every chunk went home, and nobody else holds one")
            lane.release()
            pool.close()
        }
    }

    private companion object {
        const val UNIT = 1024
        const val CHUNK = 16_384
        const val CHUNKS = 64
        const val READ = '-'

        fun of(flow: Char): String = flow.toString().repeat(UNIT)

        /** A read as large as a chunk: one unit of [flow], and the rest is read at once. */
        fun between(flow: Char): String = of(flow) + of(READ).repeat(CHUNK / UNIT - 1)
    }

    /** 64 chunks: 4 may hold pieces where they arrived before what is not read is packed. Unpacked, the 64th read would have been the last. */
    @Test
    fun whatNobodyReadsTakesItsOwnSizeAndTheLinkReadsOn() {
        val rig = Rig()
        for (i in 0 until 200) assertTrue(rig.reads(between('a')), "read $i")
        val unread = 200 * UNIT
        assertEquals(of('a').repeat(200), rig.machine.flows['a']!!.text(), "in order, and as they came")
        assertTrue(rig.held() <= CHUNKS / 16 + unread / CHUNK + 2, "${rig.held()} chunks of $CHUNK hold $unread bytes")
        rig.close()
    }

    /** What one flow lets go of is not held by what another keeps: each has buffers of its own. */
    @Test
    fun flowsThatArePackedDoNotKeepEachOthersMemory() {
        val rig = Rig()
        for (i in 0 until 100) for (flow in "ab") assertTrue(rig.reads(between(flow)), "read $i")
        rig.machine.flows['a']!!.letGo()
        val unread = 100 * UNIT
        assertTrue(rig.held() <= CHUNKS / 16 + unread / CHUNK + 2, "${rig.held()} chunks hold the $unread bytes of one flow")
        assertEquals(of('b').repeat(100), rig.machine.flows['b']!!.text())
        rig.close()
    }

    /** A flow's buffer that went home and was lent again is somebody else's: the flow's next piece begins another. */
    @Test
    fun aBufferThatWentHomeIsNotPackedIntoAgain() {
        val rig = Rig()
        for (i in 0 until 10) assertTrue(rig.reads(between('p')))
        for (i in 0 until 10) assertTrue(rig.reads(between('a')))
        rig.machine.flows['a']!!.letGo()
        for (i in 0 until 40) assertTrue(rig.reads(between('b')))
        for (i in 0 until 40) assertTrue(rig.reads(between('a')))
        assertEquals(of('p').repeat(10), rig.machine.flows['p']!!.text())
        assertEquals(of('b').repeat(40), rig.machine.flows['b']!!.text())
        assertEquals(of('a').repeat(40), rig.machine.flows['a']!!.text())
        rig.close()
    }

    /** The credit of a piece that was moved is paid when that is let go of, once, and for all of it. */
    @Test
    fun aMovedPiecePaysItsCreditWhenItIsLetGoOf() {
        val rig = Rig()
        for (i in 0 until 50) assertTrue(rig.reads(between('a')))
        val flow = rig.machine.flows['a']!!
        assertEquals(0L, flow.credit.take().inWholeBytes, "all of it is held")
        flow.letGo()
        assertEquals(50L * UNIT, flow.credit.take().inWholeBytes)
        rig.close()
    }

    /** Small pieces of many flows, one each: they share buffers. */
    @Test
    fun manyFlowsWithOneSmallPieceShareABuffer() {
        val rig = Rig()
        for (flow in '.'..'}') assertTrue(rig.reads(between(flow)), "flow $flow")
        val unread = 80 * UNIT
        assertTrue(rig.held() <= CHUNKS / 8 + unread / CHUNK + 2, "${rig.held()} chunks hold $unread bytes of 80 flows")
        rig.close()
    }

    /** A reader that keeps up while others hold little is lent what arrived, where it arrived: nothing is copied. */
    @Test
    fun aReaderThatKeepsUpIsNotCopiedFor() {
        val rig = Rig()
        assertTrue(rig.reads(between('a')))
        for (i in 0 until 500) assertTrue(rig.reads(of(READ).repeat(CHUNK / UNIT)))
        assertEquals(2, rig.pool.alive, "the buffer of the piece that is held, and the one that is read into: none to copy into")
        rig.close()
    }

    /**
     * A piece is an object however small it is, so a link reads on while there are few enough: two of three octets here, each its own piece.
     * One read's may come on top.
     */
    @Test
    fun piecesOfOneOctetStopTheReadsUntilSomeAreRead() {
        val rig = Rig(pieces = 1)
        assertEquals(CHUNKS * CHUNK / KeptMemory.PIECE, rig.pool.mostUnread)
        var reads = 0
        while (reads < 1000 && rig.reads("aa-".repeat(100))) reads++
        val flow = rig.machine.flows['a']!!
        assertEquals(6, reads, "each brought 200 pieces, and $CHUNKS KiB may have 1024")
        assertEquals(1200, rig.pool.unreadNow)
        val before = rig.woken
        repeat(176) { flow.kept.removeAt(0).close() }
        assertEquals(before, rig.woken, "1024 are as many as may be")
        flow.kept.removeAt(0).close()
        assertEquals(before + 1, rig.woken, "one fewer: the lane is told, once")
        flow.kept.removeAt(0).close()
        assertEquals(before + 1, rig.woken)
        assertTrue(rig.reads("aa-"), "and it reads on")
        rig.close()
        assertEquals(0, rig.pool.unreadNow)
    }

    /** What a reader keeps past its read is its own to bound: a body of small pieces that is kept whole does not stop at the pieces' bound. */
    @Test
    fun aPieceKeptPastItsReadIsNoLongerUnread() {
        val rig = Rig(pieces = 1)
        assertTrue(rig.reads("aa-".repeat(10)))
        val flow = rig.machine.flows['a']!!
        for (piece in flow.kept) piece.forEachRunInPlace { (it as CreditedRun).payCreditNow() }
        assertEquals(0, rig.pool.unreadNow)
        assertEquals(20L, flow.credit.take().inWholeBytes)
        rig.close()
        assertEquals(0, rig.pool.unreadNow, "and is not counted again when it is let go of")
    }

    /** The owner's word stands; without one a session with windows gets what they need, more than the default or less. */
    @Test
    fun aLinkHoldsWhatItsSessionsWindowsNeedUnlessItsOwnerSaid() {
        val windows = Unread.AtMost(101.MiB, 100)
        val need = KeptMemory.linkFor(101.MiB.inWholeBytes, 100, 65_536)
        assertEquals(need, KeptMemory.boundFor(Limits.Default, windows, 65_536))
        assertTrue(need in 129.MiB.inWholeBytes..131.MiB.inWholeBytes, "$need")
        val small = KeptMemory.boundFor(Limits.Default, Unread.AtMost(16.MiB, 100), 65_536)
        assertTrue(small in 32.MiB.inWholeBytes..34.MiB.inWholeBytes, "$small")
        assertEquals(Limits.Default.maxHeldBytes.inWholeBytes, KeptMemory.boundFor(Limits.Default, Unread.Unsaid, 65_536))
        for (own in listOf(1.MiB, 256.MiB)) {
            assertEquals(own.inWholeBytes, KeptMemory.boundFor(Limits.Default.withMaxHeldBytes(own), windows, 65_536))
        }
    }

    /** The one place that says how much a link must be allowed to hold. */
    @Test
    fun theLinksBoundCoversItsFormula() {
        for (readBuffer in listOf(4096L, 65_536L)) {
            for (flows in listOf(1, 4, 100, 1000)) {
                for (window in listOf(16_384L, 1_048_576L)) {
                    val unread = (flows + 1) * window
                    val link = KeptMemory.linkFor(unread, flows, readBuffer)
                    // Whole buffers, as the lane counts them.
                    val buffers = link / readBuffer
                    val packed = unread / readBuffer + 2 * (flows + 1)
                    assertTrue(buffers / 8 + packed <= buffers, "$flows flows of $window in $buffers buffers of $readBuffer")
                }
            }
        }
    }
}
