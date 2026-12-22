package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeText
import com.ditchoom.quic.Interleaving
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.Urgency
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The priority field's value is given back after it is read: a section's arena is freed once the section is released, however many
 * times its fields were read first. Where a platform's buffers say when they are freed, a value read and not given back keeps the arena out.
 */
class PriorityValueGivenBackTest {
    private class Section(
        val fields: H3Fields,
        val arena: CloseableBuffer,
    )

    /** A section of [count] fields, each named `priority` with the value `u=1, i`, over an arena of its own. */
    private fun section(count: Int): Section? {
        val buffer = BufferFactory.deterministic().allocate(256.bytes)
        if (buffer !is CloseableBuffer) {
            buffer.freeNativeMemory()
            return null
        }
        val value = "u=1, i"
        val spans = IntArray(count * 2)
        for (i in 0 until count) {
            spans[i * 2] = buffer.position()
            buffer.writeText(value, Utf8.Strict)
            spans[i * 2 + 1] = buffer.position()
        }
        buffer.resetForRead()
        val names = Array(count) { PriorityField.NAME }
        return Section(H3Fields.Held(names, spans, count, buffer), buffer)
    }

    private fun measurable(body: (Section) -> Unit) {
        // A platform whose runtime frees its buffers cannot hold one out: there is nothing to see, and nothing to hold.
        body(section(1) ?: return)
    }

    @Test
    fun readingThePriorityFieldLeavesTheSectionsArenaToBeFreed() =
        measurable { made ->
            repeat(1000) { PriorityField.of(made.fields) }
            made.fields.release()
            assertTrue(made.arena.isFreed, "the arena of a section read 1000 times is freed with the section")
        }

    @Test
    fun theFieldsOfASectionAsTextLeaveItsArenaToBeFreed() =
        measurable { made ->
            val section = ReceivedSection(emptyList(), made.fields, PseudoOrder.AllFirst)
            repeat(1000) { assertEquals(1, section.regularAsList().size) }
            made.fields.release()
            assertTrue(made.arena.isFreed, "the arena of a section whose fields were read as text is freed with the section")
        }

    @Test
    fun theReadValueIsTheSame() =
        measurable { made ->
            val priority = PriorityField.of(made.fields)
            assertEquals(StreamPriority.Default.withUrgency((Urgency.of(1) as Urgency.Made.Ok).urgency).withInterleaving(Interleaving.Incremental), priority)
            made.fields.release()
        }
}
