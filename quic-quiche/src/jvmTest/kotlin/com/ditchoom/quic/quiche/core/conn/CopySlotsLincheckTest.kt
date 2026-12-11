package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * [CopySlots] as a loop uses them: the loop thread takes a slot (making its memory the first time), connections give
 * slots back from any thread, and the loop's memory is let go while slots may be lent. The audit, after every lent slot
 * came back: no memory was freed while lent or twice, every slot made on use was freed once, the loop's never.
 */
abstract class CopySlotsModel(
    private val stopFreesEverySlot: Boolean,
) {
    private val makes = AtomicInteger()
    private val frees = ConcurrentHashMap<NativeBytes, AtomicInteger>()
    private val lent = ConcurrentHashMap.newKeySet<NativeBytes>()
    private val lentSlots = ConcurrentLinkedDeque<CopySlot>()
    private val violations = AtomicInteger()
    private val stopped = AtomicBoolean()
    private val free: (NativeBytes) -> Unit = { bytes ->
        if (bytes in lent || bytes === LOOPS) violations.incrementAndGet()
        if (frees.computeIfAbsent(bytes) { AtomicInteger() }.incrementAndGet() > 1) violations.incrementAndGet()
    }
    private val slots = CopySlots(eager = listOf(LOOPS), cap = CAP, make = { MadeMemory.Made(MADE[makes.getAndIncrement()]) }, free = free)

    @Operation(nonParallelGroup = "loop")
    fun loopTakes() {
        when (val taken = slots.take()) {
            is CopySlot -> {
                if (!lent.add(taken.bytes)) violations.incrementAndGet()
                lentSlots.add(taken)
            }
            is CopyTake.Empty, is CopyTake.NoMemory -> Unit
        }
    }

    @Operation
    fun connectionGivesBack() {
        // The last taken first: the loop's own slot, taken first, would otherwise always come back before one made on use.
        val slot = lentSlots.pollLast() ?: return
        lent.remove(slot.bytes)
        slots.give(slot)
    }

    @Operation
    fun loopStops() {
        stopped.set(true)
        if (stopFreesEverySlot) freeEverySlot() else slots.close()
    }

    /** The control's stop: every slot made on use is freed at once, lent or not, as a pool freed "once nobody holds" would. */
    private fun freeEverySlot() {
        for (index in 0 until CAP) {
            val place = slots[index]
            if (place is CopySlot && place.memory == CopyMemory.MadeOnUse) free(place.bytes)
        }
    }

    /** After every thread has finished: the rest come back, and a loop that never stopped stops now. */
    @Validate
    fun validate() {
        while (lentSlots.isNotEmpty()) connectionGivesBack()
        if (!stopped.get()) slots.close()
        val madeOnUse = MADE.take(makes.get())
        check(violations.get() == 0) { "memory freed while lent, twice, or the loop's own" }
        check(madeOnUse.all { frees[it]?.get() == 1 }) { "a slot made on use was not freed once" }
        check(makes.get() <= CAP - 1) { "more slots made than the cap leaves" }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(CopySlotsSpec::class.java)
            .threads(3)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))

    private companion object {
        const val CAP = 3
        val LOOPS = nativeBytes(16)
        val MADE = List(CAP - 1) { nativeBytes(16) }
    }
}

class CopySlotsLincheckTest : CopySlotsModel(stopFreesEverySlot = false) {
    @Test
    fun noSlotIsFreedWhileLentOrTwiceAndEveryMadeOneIsFreed() = options().check(this::class)
}

/** The control: a stop that frees every slot made on use, lent or not. The model must catch it. */
class CopySlotsFreedWhileLentLincheckTest : CopySlotsModel(stopFreesEverySlot = true) {
    @Test
    fun theModelCatchesAStopThatFreesALentSlot() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class CopySlotsSpec {
    fun loopTakes() = Unit

    fun connectionGivesBack() = Unit

    fun loopStops() = Unit
}
