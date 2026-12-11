package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * A loop's copy slots, each step forced in order: a slot's memory is made once and reused, and the loop's stop frees
 * what was made on use exactly once, never while a connection still holds the slot.
 */
class CopySlotsTests {
    private val made = ArrayList<NativeBytes>()
    private val freed = ArrayList<NativeBytes>()
    private val loops = nativeBytes(1500)
    private val slots =
        CopySlots(
            eager = listOf(loops),
            cap = 3,
            make = { MadeMemory.Made(nativeBytes(1500).also(made::add)) },
            free = { freed.add(it) },
        )

    @Test
    fun theLoopsMemoryIsTakenFirstThenASlotIsMadeOnceAndTakenAgainWhenGivenBack() {
        val first = assertIs<CopySlot>(slots.take())
        assertSame(loops, first.bytes)
        val second = assertIs<CopySlot>(slots.take())
        assertEquals(listOf(second.bytes), made)
        slots.give(second)
        val again = assertIs<CopySlot>(slots.take())
        assertSame(second, again, "the slot given back is the next taken")
        assertEquals(1, made.size, "and nothing was made for it")
    }

    @Test
    fun pastTheCapThereIsNoSlot() {
        repeat(3) { assertIs<CopySlot>(slots.take()) }
        assertSame(CopyTake.Empty, slots.take())
        assertEquals(2, made.size)
    }

    @Test
    fun theStopFreesTheFreeSlotsMadeOnUseAndNeverTheLoopsMemory() {
        val a = assertIs<CopySlot>(slots.take())
        val b = assertIs<CopySlot>(slots.take())
        slots.give(a)
        slots.give(b)
        slots.close()
        assertEquals(listOf(b.bytes), freed, "only the memory made on use, once")
        assertSame(CopyTake.Empty, slots.take(), "a stopped loop's slots are gone")
    }

    @Test
    fun aSlotLentAtTheStopIsFreedWhenGivenBackAndOnlyThen() {
        assertIs<CopySlot>(slots.take())
        val lent = assertIs<CopySlot>(slots.take())
        val free = assertIs<CopySlot>(slots.take())
        slots.give(free)
        slots.close()
        assertEquals(listOf(free.bytes), freed, "the lent slot's memory is still the connection's")
        slots.give(lent)
        assertEquals(listOf(free.bytes, lent.bytes), freed, "given back after the stop, it is freed then")
        slots.close()
        assertEquals(2, freed.size, "a second stop frees nothing again")
    }
}
