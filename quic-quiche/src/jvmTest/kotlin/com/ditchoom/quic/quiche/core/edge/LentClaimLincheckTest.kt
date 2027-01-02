@file:OptIn(WaitsWithoutBound::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test

// The seam asks for its address, which a heap buffer has not; this one is freed by hand and has no Cleaner.
private val MEMORY: PlatformBuffer = BufferFactory.deterministic().allocate(8.bytes)

private val CHANNEL =
    Proxy.newProxyInstance(AnyPeerDatagramChannel::class.java.classLoader, arrayOf(AnyPeerDatagramChannel::class.java)) { _, method, _ ->
        error("nothing is asked of the channel: ${method.name}")
    } as AnyPeerDatagramChannel

/** Runs the waiting caller where it is resumed. One with no dispatcher goes on on a thread that the model does not see. */
private object InPlace : CoroutineDispatcher() {
    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = block.run()
}

/**
 * One claim of a lent channel over the real [LentClaim], model checked: the setup lane makes the io's memory, the loop starts the io and ends
 * its pump, while the entry fails or closes on other threads. The memory is freed once and never under a running pump. The channel is let go of once, by whoever held the claim last: the waiting caller claims it again at once, and
 * a second letting go would take it from that next holder. The caller is told once.
 */
open class LentClaimModel {
    private val freed = AtomicInteger()
    private val freedUnderThePump = AtomicInteger()
    private val pumps = AtomicBoolean()
    private val told = AtomicInteger()
    private val gaveUp = AtomicInteger()
    private val releasedUnderThePump = AtomicInteger()
    private val toldWhileHeld = AtomicInteger()
    private val made = AtomicBoolean()
    private val letGo = AtomicBoolean()
    protected val cancelled = AtomicBoolean()
    protected val callersJob = Job()
    private val claim: LentClaim

    private inner class Counted :
        PlatformBuffer by MEMORY,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = MEMORY

        override fun freeNativeMemory() {
            if (pumps.get()) freedUnderThePump.incrementAndGet()
            freed.incrementAndGet()
        }
    }

    init {
        // An execution that was cut short may have left its claim.
        LentChannels.release(CHANNEL)
        claim = (LentChannels.claim(CHANNEL) as Claimed.Lent).channel.claim
        val waits: suspend () -> Unit = { claim.awaitReleased() }
        waits.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext = InPlace + callersJob

                override fun resumeWith(result: Result<Unit>) {
                    if (result.isFailure) {
                        gaveUp.incrementAndGet()
                        return
                    }
                    if (pumps.get()) releasedUnderThePump.incrementAndGet()
                    if (LentChannels.claim(CHANNEL) !is Claimed.Lent) toldWhileHeld.incrementAndGet()
                    told.incrementAndGet()
                }
            },
        )
    }

    @Operation(runOnce = true)
    fun slotsMade() {
        val slot = NativeBytes.of(Counted()) as Addressed.Native
        claim.slotsMade(listOf(slot.bytes))
        made.set(true)
    }

    @Operation(runOnce = true)
    fun startsAndEnds() {
        val start = claim.start()
        if (start !is Start.Taken) return
        pumps.set(true)
        pumps.set(false)
        for (slot in start.slots) slot.free()
        claim.pumpEnded()
        letGo.set(true)
    }

    @Operation(runOnce = true)
    fun entryFails() {
        claim.entryFailed()
        letGo.set(true)
    }

    @Operation(runOnce = true)
    fun closedUnstarted() {
        claim.closedUnstarted()
        letGo.set(true)
    }

    @Validate
    fun everythingIsLetGoOfOnce() {
        check(freedUnderThePump.get() == 0) { "freed under the pump" }
        check(releasedUnderThePump.get() == 0) { "the channel was let go of under the pump" }
        check(toldWhileHeld.get() == 0) { "told of the end while the channel was held" }
        val ends = if (letGo.get() || cancelled.get()) 1 else 0
        check(told.get() + gaveUp.get() == ends) { "told ${told.get()} times, gave up ${gaveUp.get()} times, expected $ends in all" }
        val held = LentChannels.claimed.value.any { it === CHANNEL }
        check(held == (told.get() == 1 || !letGo.get())) { "held: $held, told: ${told.get()}, let go: ${letGo.get()}" }
        val expected = if (letGo.get() && made.get()) 1 else 0
        check(freed.get() == expected) { "freed ${freed.get()} times, expected $expected" }
    }
}

/**
 * The same claim, and the wait is cancelled at any point: the caller ends once, told or cancelled. Every execution holds the cancel, which ends
 * a caller that nobody told, so that one is found by [LentClaimModel] alone.
 */
class CancelledWaitModel : LentClaimModel() {
    @Operation(runOnce = true)
    fun theWaitIsCancelled() {
        callersJob.cancel()
        cancelled.set(true)
    }
}

class LentClaimLincheckTest {
    @Test
    fun theMemoryAndTheChannelAreLetGoOfOnceByTheLastHolder() = check(LentClaimModel::class.java)

    @Test
    fun aWaitThatIsCancelledEndsOnceAndTheClaimIsLetGoOfOnce() = check(CancelledWaitModel::class.java)

    private fun check(model: Class<out LentClaimModel>) =
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(40))
            .invocationsPerIteration(LincheckBudget.scaled(2_000))
            .check(model)
}
