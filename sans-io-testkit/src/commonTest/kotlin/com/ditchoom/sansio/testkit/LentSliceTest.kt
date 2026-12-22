package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A slice of the lent bytes lives for the call that took it: a machine that reads one later is told which rule it broke. */
@OptIn(ExperimentalSansIoApi::class)
class LentSliceTest {
    private class Slicing(
        private val readLater: Boolean,
    ) : Machine {
        private var held: ReadBuffer? = null
        var read = 0

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val view = input.bytes.slice()
            read += view.readByte().toInt()
            if (readLater) held = view
            input.bytes.position(input.bytes.limit())
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            held?.let { read += it.readByte().toInt() }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private fun bytesOf(vararg values: Int): ReadBuffer {
        val b = BufferFactory.Default.allocate(values.size.bytes)
        for (v in values) b.writeByte(v.toByte())
        b.resetForRead()
        return b
    }

    @Test
    fun aSliceReadInsideTheCallThatTookItIsFine() {
        val machine = Slicing(readLater = false)
        val h = MachineHarness(machine)
        h.room(64)
        h.feed(bytesOf(7, 8))
        assertEquals(7, machine.read)
    }

    @Test
    fun aSliceReadAfterTheCallThatTookItBreaksTheRule() {
        val h = MachineHarness(Slicing(readLater = true))
        h.room(64)
        val broke = assertFailsWith<ContractViolation> { h.feed(bytesOf(7, 8)) }
        assertEquals(ContractRule.LentAfterCall, broke.rule)
    }
}
