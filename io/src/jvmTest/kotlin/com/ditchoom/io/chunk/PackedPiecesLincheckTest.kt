@file:OptIn(ExperimentalSansIoApi::class, InternalSansIoApi::class, InternalBufferApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.pool.isolateSegmentTable
import com.ditchoom.sansio.Backlog
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.LaneWake
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [Packing] over the real [ReceiveChunkPool], model checked: the lane keeps one octet of a flow after the other, each read into a buffer of
 * its own and moved behind the flow's last one when that is still held, while any thread lets pieces go. The two meet at that question: the
 * last piece may leave a buffer, which goes home and is lent for a read, just as the lane looks whether to go on in it.
 *
 * Each piece must have the octet it was kept with for as long as it is held, what was read behind it must stay as it came, and once all are let go of no buffer is out and no piece counts.
 *
 * [PacksIntoWhatIsHeldModel] is the control: it goes on in a buffer because somebody holds it, not asking whether that is still the holding it
 * knew. It MUST fail.
 */
@Param(name = "slot", gen = IntGen::class, conf = "0:2")
abstract class PackedPiecesModel {
    // As in PoolModel: a segment table for each run.
    init {
        isolateSegmentTable()
    }

    private class Held(
        val piece: ByteSegments,
        val octet: Byte,
    )

    internal val pool = ReceiveChunkPool(CHUNK, CAPACITY, FactoryChunkMemory(BufferFactory.managed()))
    internal val credit = Credit()
    internal val wake = LaneWake { }
    private val held = AtomicReferenceArray<Held?>(SLOTS)
    private var kept = 0

    /** What an operation found wrong, for [Validate]: thrown there it would be an answer, which the same order run by itself gives as well. */
    private val wrong = AtomicReference("")

    /** The octet at 0 of [read], as the lane keeps it. */
    internal abstract fun keep(read: ReceiveChunk): ByteSegments

    @Operation(nonParallelGroup = LANE)
    fun arrives(
        @Param(name = "slot") slot: Int,
    ) {
        if (held.get(slot) != null) return
        val octet = (++kept).toByte()
        pool.acquire({ read ->
            // The octet, and behind it what the lane has not looked at yet.
            read.buffer.writeByte(octet)
            for (i in 1..REST) read.buffer.writeByte(UNSEEN)
            held.set(slot, Held(keep(read), octet))
            for (i in 1..REST) if (read.buffer[i] != UNSEEN) wrong.set("what was read behind $octet became ${read.buffer[i]}")
            read.release()
        }, { }, { })
    }

    @Operation
    fun reads(
        @Param(name = "slot") slot: Int,
    ) {
        val one = held.getAndSet(slot, null) ?: return
        checkWhole(one)
        one.piece.close()
    }

    private fun checkWhole(one: Held) =
        one.piece.forEachRunInPlace { run ->
            val now = run[run.position()]
            if (now != one.octet) wrong.set("a piece of ${one.octet} became $now")
        }

    @Validate
    fun everyPieceIsWholeAndNothingElseIsHeld() {
        val out = (0 until SLOTS).mapNotNull { held.get(it) }
        out.forEach(::checkWhole)
        check(wrong.get() == "") { wrong.get() }
        check(pool.unreadNow == out.size) { "${pool.unreadNow} pieces count, ${out.size} are held" }
        if (out.isEmpty()) {
            check(
                pool.allHome && pool.readInto == 0,
            ) { "${pool.lentNow} buffers are out, ${pool.readInto} of them read into" }
        }
    }

    companion object {
        const val LANE = "lane"
        const val SLOTS = 3
        const val CHUNK = 64
        const val CAPACITY = 5
        const val REST = 3
        const val UNSEEN: Byte = 0
    }
}

class RealPackingModel : PackedPiecesModel() {
    private val packing = Packing(pool, wake)
    private val backlog = Backlog().also { it.unread = 1 }

    override fun keep(read: ReceiveChunk): ByteSegments =
        if (packing.leaves(1, backlog) || !packing.hasRoom(1, backlog)) {
            read.keepUnread(0, 1, credit, wake)
        } else {
            packing.pack(read.buffer, 0, 1, credit, backlog)
        }
}

class PacksIntoWhatIsHeldModel : PackedPiecesModel() {
    private var last: ReceiveChunk? = null
    private var tail = 0

    override fun keep(read: ReceiveChunk): ByteSegments {
        val into = last
        if (into == null || !into.retainIfHeld()) {
            last = read
            tail = 1
            return read.keepUnread(0, 1, credit, wake)
        }
        val to = into.buffer
        to.setLimit(to.capacity)
        to.position(tail)
        to.write(read.buffer, 0, 1)
        return into.keepUnread(tail++, 1, credit, wake).also { into.release() }
    }
}

private fun packedOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(1000)
        .addCustomScenario {
            initial {
                actor(PackedPiecesModel::arrives, 0)
                actor(PackedPiecesModel::arrives, 1)
            }
            parallel {
                thread {
                    actor(PackedPiecesModel::arrives, 2)
                    actor(PackedPiecesModel::arrives, 1)
                }
                thread {
                    actor(PackedPiecesModel::reads, 1)
                    actor(PackedPiecesModel::reads, 0)
                }
            }
        }

class PackedPiecesLincheckTest {
    @Test
    fun aPieceIsWholeWhileItIsHeldWhateverIsLetGoOfAsTheNextIsPacked() {
        packedOptions().check(RealPackingModel::class.java)
    }

    @Test
    fun goingOnInABufferBecauseItIsHeldIsCaught() {
        val failure = assertFailsWith<LincheckAssertionError> { packedOptions().check(PacksIntoWhatIsHeldModel::class.java) }
        assertContains(failure.message.orEmpty(), "became")
    }
}
