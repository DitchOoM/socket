package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.reference.QpackTraffic
import com.ditchoom.testshared.FixtureBuffers
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What RFC 9204 §2.1 asks of an encoder, held by [QpackRfcModel] (counts, not the encoder's own bookkeeping): an entry is
 * evicted only once its insertion is acknowledged and no section out references it.
 */
class QpackEncoderRfcTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val pool = BufferPool(threadingMode = ThreadingMode.SingleThreaded, factory = FixtureBuffers)

    private fun field(i: Int) = QpackHeaderField("x-$i", "v") // 1 + digits + 1 + 32 octets: 36 for one digit

    private class Wire(
        val encoder: QpackEncoder,
        val model: QpackRfcModel,
    ) {
        val instructions = mutableListOf<QpackEncoderInstruction>()

        fun flush() =
            encoder.sendInstructions {
                instructions += it
                model.sent(it)
            }
    }

    private fun wire(
        maxCapacity: Long,
        blocked: Long,
        capacity: Long = maxCapacity,
    ) = Wire(QpackEncoder(maxCapacity.bytes, blocked), QpackRfcModel(maxCapacity)).also {
        it.encoder.setCapacity(capacity.bytes)
        it.flush()
    }

    private fun Wire.encode(
        stream: Long,
        vararg fields: QpackHeaderField,
    ): Pair<Int, Int> {
        val section = encoder.encodeSection(fields.toList(), Http3StreamId(stream), pool)
        flush()
        return model.section(stream, section.payload)
    }

    private fun Wire.ack(stream: Long) {
        model.acknowledge(stream)
        encoder.receive(QpackDecoderInstruction.SectionAck(Http3StreamId(stream)))
    }

    private fun Wire.increment(by: Long) {
        model.increment(by)
        encoder.receive(QpackDecoderInstruction.InsertCountIncrement(InsertCountDelta(by)))
    }

    // --- 1. nothing is evicted before its insertion is acknowledged ---------------------------------------------------

    @Test
    fun anEntryThePeerHasNotAcknowledgedIsNotEvicted() {
        // Room for three 36-octet entries in 120.
        val w = wire(maxCapacity = 120, blocked = 0)
        for (i in 0 until 3) w.encode(0, field(i))
        assertEquals(3L, w.encoder.insertCount.value)
        // A fourth needs entry 0's room, which nothing has acknowledged: it goes as a literal and is not inserted.
        w.encode(0, field(3))
        assertEquals(3L, w.encoder.insertCount.value, "no insertion that evicts an entry not acknowledged")
        assertEquals(emptyList(), w.model.violations)
        // Every attempt after is the same, and costs nothing: the table is as it was.
        repeat(5) { w.encode(4, field(4 + it)) }
        assertEquals(3L, w.encoder.insertCount.value)
    }

    @Test
    fun anAcknowledgementLetsTheTableMoveOnAgain() {
        val w = wire(maxCapacity = 120, blocked = 0)
        for (i in 0 until 3) w.encode(0, field(i))
        w.encode(0, field(3))
        assertEquals(3L, w.encoder.insertCount.value)
        // Entry 0 is acknowledged: the fourth field now fits by evicting it, and entry 1 is not (still unacknowledged).
        w.increment(1)
        w.encode(0, field(3))
        assertEquals(4L, w.encoder.insertCount.value)
        w.encode(0, field(4))
        assertEquals(4L, w.encoder.insertCount.value, "entry 1 is not acknowledged yet")
        w.increment(3)
        w.encode(0, field(4))
        assertEquals(5L, w.encoder.insertCount.value)
        assertEquals(emptyList(), w.model.violations)
    }

    @Test
    fun anAcknowledgedEntryAnOutstandingSectionReferencesStaysToo() {
        val w = wire(maxCapacity = 120, blocked = 100)
        // With room to block, each field is inserted and referenced; three sections on three streams.
        for (i in 0 until 3) w.encode(4L * i, field(i))
        w.increment(3)
        // All acknowledged by count, all referenced by a section out: nothing may go.
        w.encode(100, field(9))
        assertEquals(3L, w.encoder.insertCount.value)
        // Stream 0's section is acknowledged: entry 0 is acknowledged and free.
        w.ack(0)
        w.encode(100, field(9))
        assertEquals(4L, w.encoder.insertCount.value)
        assertEquals(emptyList(), w.model.violations)
    }

    @Test
    fun aDuplicateIsHeldToTheSameRule() {
        // 4 entries of 36 in 150: 1 octet of draining reserve is nothing, so the oldest are draining and duplicated when met.
        val w = wire(maxCapacity = 150, blocked = 100)
        for (i in 0 until 4) w.encode(4L * i, field(i))
        for (i in 0 until 4) w.ack(4L * i)
        // Met again, draining, with the table full and every entry acknowledged: a duplicate evicting entry 0 is allowed.
        w.encode(40, field(0))
        // Now entries 1..3 are acknowledged and entry 4 (the duplicate) is referenced by a section out and not acknowledged.
        for (i in 1 until 4) w.encode(40 + 4L * i, field(i))
        assertEquals(emptyList(), w.model.violations)
    }

    @Test
    fun aCapacityThatWouldEvictAnEntryNotAcknowledgedIsNotSet() {
        val w = wire(maxCapacity = 400, blocked = 0)
        for (i in 0 until 3) w.encode(0, field(i))
        val before = w.instructions.size
        w.encoder.setCapacity(40.bytes)
        w.flush()
        assertEquals(before, w.instructions.size, "no Set Dynamic Table Capacity that evicts unacknowledged entries")
        w.increment(3)
        w.encoder.setCapacity(40.bytes)
        w.flush()
        assertEquals(QpackEncoderInstruction.SetCapacity(40), w.instructions.last())
        assertEquals(emptyList(), w.model.violations)
    }

    @Test
    fun theTableCannotBeStuckForGood() {
        // A peer that acknowledges only at the end: until then every unseen field is a literal, which is what is asked of us.
        val w = wire(maxCapacity = 120, blocked = 0)
        repeat(50) { w.encode(0, field(it % 10)) }
        assertEquals(3L, w.encoder.insertCount.value)
        w.increment(3)
        w.encode(0, field(7))
        w.encode(0, field(8))
        w.encode(0, field(9))
        assertTrue(w.encoder.insertCount.value > 3, "after the acknowledgement it inserts again")
        assertEquals(emptyList(), w.model.violations)
    }

    @Test
    fun randomTrafficEvictsOnlyWhatMayBe() {
        var evictingTables = 0
        var fieldsSeen = 0
        var dynamicReferences = 0
        for (seed in 0 until SEEDS) {
            val traffic = QpackTraffic(seed)
            val random = Random(seed * 31 + 7)
            val maxCapacity = longArrayOf(64, 130, 256, 400, 1024)[random.nextInt(5)]
            val blocked = longArrayOf(0, 1, 3, 100)[random.nextInt(4)]
            val w = wire(maxCapacity, blocked, capacity = if (random.nextBoolean()) maxCapacity else maxCapacity / 2 + 1)
            repeat(STEPS) {
                val streams = w.model.streamsWithSections()
                when (random.nextInt(20)) {
                    in 0..9 -> {
                        val stream = 4L * random.nextInt(8)
                        val before = w.model.streamsWithSections()
                        val blockedBefore = w.model.blockedStreams()
                        val knownReceived = w.model.knownReceived
                        val (fields, dynamic) = w.encode(stream, *traffic.fields().toTypedArray())
                        fieldsSeen += fields
                        dynamicReferences += dynamic
                        // §2.1.2: a section that waits on an insertion takes one of the streams the peer allows to wait.
                        val lastSection = w.model.blockedStreams()
                        if (lastSection > blockedBefore && stream !in before) {
                            assertTrue(
                                blockedBefore < blocked,
                                "seed $seed: stream $stream blocked past the $blocked allowed (knew $knownReceived)",
                            )
                        }
                        assertTrue(w.model.blockedStreams() <= maxOf(blocked, blockedBefore.toLong()), "seed $seed")
                    }
                    in 10..13 -> if (streams.isNotEmpty()) w.ack(streams[random.nextInt(streams.size)])
                    14 ->
                        if (streams.isNotEmpty()) {
                            streams[random.nextInt(streams.size)].let {
                                w.model.cancel(it)
                                w.encoder.receive(QpackDecoderInstruction.StreamCancellation(Http3StreamId(it)))
                            }
                        }
                    in 15..17 ->
                        if (w.model.inserted > w.model.knownReceived) {
                            w.increment(random.nextLong(1, w.model.inserted - w.model.knownReceived + 1))
                        }
                    else -> {
                        w.encoder.setCapacity((random.nextLong(1, maxCapacity + 1)).bytes)
                        w.flush()
                    }
                }
                assertEquals(emptyList(), w.model.violations, "seed $seed")
                assertEquals(w.model.blockedStreams(), w.encoder.blockedStreams, "seed $seed: streams waiting on an insertion")
            }
            if (w.model.inserted * 32 > maxCapacity) evictingTables++
        }
        assertTrue(evictingTables > SEEDS / 4, "$evictingTables of $SEEDS tables evicted")
        assertTrue(dynamicReferences > fieldsSeen / 20, "$dynamicReferences dynamic references in $fieldsSeen fields")
    }

    @Test
    fun theStreamsBlockedAreCountedAsSectionsComeAndGo() {
        val w = wire(maxCapacity = 1024, blocked = 100)
        // Three streams each reference an entry of their own: three are blocked until the peer has them.
        for (i in 0 until 3) w.encode(4L * i, field(i))
        assertEquals(3, w.encoder.blockedStreams)
        // A second section on a blocked stream is one stream, not two.
        w.encode(0, field(3))
        assertEquals(3, w.encoder.blockedStreams)
        // The count rises past entries 0 and 1 (counts 1 and 2): only the streams that needed more are still blocked.
        w.increment(2)
        assertEquals(2, w.encoder.blockedStreams, "stream 0 has a section that needs four, stream 2 one that needs three")
        w.ack(0)
        assertEquals(2, w.encoder.blockedStreams, "stream 0's first section is acknowledged; the second (4 > 2) still blocks it")
        w.encoder.receive(QpackDecoderInstruction.StreamCancellation(Http3StreamId(0)))
        w.model.cancel(0)
        assertEquals(1, w.encoder.blockedStreams, "only stream 2 (3 > 2) is left")
        w.increment(w.model.inserted - w.model.knownReceived)
        assertEquals(0, w.encoder.blockedStreams)
    }

    @Test
    fun manyStreamsBlockedAtOnceAreCountedAndLetGoOfTogether() {
        // More streams than the ring starts with, each on an insertion of its own, then all of them acknowledged at once.
        val w = wire(maxCapacity = 8192, blocked = 1000)
        for (i in 0 until 100) w.encode(4L * i, QpackHeaderField("x-n-$i", "v"))
        assertEquals(100, w.encoder.blockedStreams)
        w.increment(60)
        assertEquals(40, w.encoder.blockedStreams)
        w.increment(40)
        assertEquals(0, w.encoder.blockedStreams)
        assertEquals(emptyList(), w.model.violations)
    }

    private companion object {
        const val SEEDS = 400
        const val STEPS = 80
    }
}
