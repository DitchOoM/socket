package com.ditchoom.http.h3

import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeText
import com.ditchoom.quic.Interleaving
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.Urgency
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The priority field's value is given back after it is read: a section's arena is freed once the section is released, however many
 * times its fields were read first. Where a platform's buffers say when they are freed, a value read and not given back keeps the arena out.
 */
class PriorityValueGivenBackTest {
    private class Section(
        val fields: H3Fields,
        val pool: BufferPool,
    ) {
        /** How many buffers the pool has back: the section's arena is one of them once it is given back whole. */
        fun returned(): Int {
            val back = pool.stats().currentPoolSize
            // What the pool holds idle is the platform's own memory (a wasm linear buffer), which nothing else frees.
            pool.trim()
            return back
        }
    }

    /** A section of one field named `priority`, valued `u=1, i`, over an arena the pool lent. */
    private fun section(): Section {
        val pool = BufferPool()
        val buffer = pool.allocate(256.bytes)
        val spans = IntArray(2)
        spans[0] = buffer.position()
        buffer.writeText("u=1, i", Utf8.Strict)
        spans[1] = buffer.position()
        buffer.resetForRead()
        return Section(H3Fields.Held(arrayOf(PriorityField.NAME), spans, 1, buffer), pool)
    }

    @Test
    fun aSectionThatWasNotReadIsGivenBackWhole() {
        val made = section()
        made.fields.release()
        assertEquals(1, made.returned())
    }

    @Test
    fun readingThePriorityFieldLeavesTheSectionsArenaToBeGivenBack() {
        val made = section()
        repeat(1000) { PriorityField.of(made.fields) }
        made.fields.release()
        assertEquals(1, made.returned(), "the arena of a section read 1000 times is back in the pool with the section")
    }

    @Test
    fun theFieldsOfASectionAsTextLeaveItsArenaToBeGivenBack() {
        val made = section()
        val section = ReceivedSection(emptyList(), made.fields, PseudoOrder.AllFirst)
        repeat(1000) { assertEquals(1, section.regularAsList().size) }
        made.fields.release()
        assertEquals(1, made.returned(), "the arena of a section whose fields were read as text is back in the pool with the section")
    }

    @Test
    fun theReadValueIsTheSame() {
        val made = section()
        val priority = PriorityField.of(made.fields)
        assertEquals(
            StreamPriority.Default.withUrgency((Urgency.of(1) as Urgency.Made.Ok).urgency).withInterleaving(Interleaving.Incremental),
            priority,
        )
        made.fields.release()
        made.returned()
    }
}
