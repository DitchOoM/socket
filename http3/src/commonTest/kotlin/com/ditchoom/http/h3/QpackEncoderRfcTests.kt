package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.reference.QpackTraffic
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What RFC 9204 §2.1 asks of an encoder, held by [QpackRfcModel] (counts, not the encoder's own bookkeeping): an entry is
 * evicted only once its insertion is acknowledged and no section out references it.
 */
class QpackEncoderRfcTests {
    private val pool = BufferPool(threadingMode = ThreadingMode.SingleThreaded, factory = BufferFactory.Default)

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
    ) = Wire(QpackEncoder(maxCapacity, blocked), QpackRfcModel(maxCapacity)).also {
        it.encoder.setCapacity(capacity)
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
        w.encoder.setCapacity(40)
        w.flush()
        assertEquals(before, w.instructions.size, "no Set Dynamic Table Capacity that evicts unacknowledged entries")
        w.increment(3)
        w.encoder.setCapacity(40)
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
                        w.encoder.setCapacity(random.nextLong(1, maxCapacity + 1))
                        w.flush()
                    }
                }
                assertEquals(emptyList(), w.model.violations, "seed $seed")
            }
            if (w.model.inserted * 32 > maxCapacity) evictingTables++
        }
        assertTrue(evictingTables > SEEDS / 4, "$evictingTables of $SEEDS tables evicted")
        assertTrue(dynamicReferences > fieldsSeen / 20, "$dynamicReferences dynamic references in $fieldsSeen fields")
    }

    private companion object {
        const val SEEDS = 400
        const val STEPS = 80
    }
}
