package com.ditchoom.io

import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What an element costs in an [Unclaimed], beside a channel that hands it over, on the one thread that offers and takes. Neither makes an object
 * for an element: both make a block of places for every 32. The word that wakes a taker takes a place too, so an element that was waited for
 * costs its share of one more block, and one that was there already costs nothing more. `jvmAllocationC1Test` runs the same with C2 off.
 */
class UnclaimedAllocationTest {
    private class OneTask : CoroutineDispatcher() {
        private var task: Runnable = Runnable { }

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            task = block
        }

        fun turn() = task.run()
    }

    private val lane = OneTask()
    private val scope = CoroutineScope(SupervisorJob() + lane)
    private val element = Any()
    private var seen = 0L

    private inline fun bytesPerElement(crossinline round: () -> Unit): Long {
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().id
        return AllocationWindows.smallestOn(id, WINDOWS) { repeat(ROUNDS) { round() } } / ROUNDS
    }

    @Test
    fun anElementThatIsWaitedForCostsAPlaceForItsWord() {
        val channel = Channel<Any>(Channel.UNLIMITED)
        scope.launch { for (one in channel) seen++ }
        lane.turn()
        val handedOver =
            bytesPerElement {
                channel.trySend(element)
                lane.turn()
            }
        val here = Unclaimed<Any>()
        scope.launch {
            while (true) {
                here.take()
                seen++
            }
        }
        lane.turn()
        val taken =
            bytesPerElement {
                here.offer(element)
                lane.turn()
            }
        scope.cancel()
        assertTrue(taken <= handedOver + ONE_PLACE, "taken: $taken B an element, handed over: $handedOver B")
    }

    @Test
    fun anElementThatIsThereAlreadyCostsWhatItDoesInAChannel() {
        val channel = Channel<Any>(Channel.UNLIMITED)
        val inAChannel =
            bytesPerElement {
                channel.trySend(element)
                if (channel.tryReceive().isSuccess) seen++
            }
        val here = Unclaimed<Any>()
        val kept =
            bytesPerElement {
                here.offer(element)
                here.poll({ seen++ }, { })
            }
        assertTrue(kept <= inAChannel, "kept: $kept B an element, in a channel: $inAChannel B")
    }

    private companion object {
        const val WARM_UP = 20_000
        const val ROUNDS = 3_200
        const val WINDOWS = 20

        /** A 32nd of a block of places, and of what the block itself is. */
        const val ONE_PLACE = 16L
    }
}
