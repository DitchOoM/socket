package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.udp.AnyPeerDatagramChannel
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test

private val MEMORY: PlatformBuffer = BufferFactory.Default.allocate(8.bytes)

private val CHANNEL =
    Proxy.newProxyInstance(AnyPeerDatagramChannel::class.java.classLoader, arrayOf(AnyPeerDatagramChannel::class.java)) { _, method, _ ->
        error("nothing is asked of the channel: ${method.name}")
    } as AnyPeerDatagramChannel

/**
 * One claim of a lent channel over the real [LentClaim], model checked: the setup lane makes the io's memory, the loop starts the io and ends
 * its pump, while the entry fails or closes on other threads. The memory is freed once and never under a running pump, and the channel is let
 * go of once, by whoever held the claim last.
 */
class LentClaimModel {
    private val freed = AtomicInteger()
    private val freedUnderThePump = AtomicInteger()
    private val pumps = AtomicBoolean()
    private val released = AtomicInteger()
    private val releasedUnderThePump = AtomicInteger()
    private val made = AtomicBoolean()
    private val letGo = AtomicBoolean()
    private val claim = LentClaim(CHANNEL)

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
        val waits: suspend () -> Unit = { claim.awaitReleased() }
        waits.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Unit>) {
                    if (pumps.get()) releasedUnderThePump.incrementAndGet()
                    released.incrementAndGet()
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
        check(released.get() == if (letGo.get()) 1 else 0) { "released ${released.get()} times, let go: ${letGo.get()}" }
        val expected = if (letGo.get() && made.get()) 1 else 0
        check(freed.get() == expected) { "freed ${freed.get()} times, expected $expected" }
    }
}

class LentClaimLincheckTest {
    @Test
    fun theMemoryAndTheChannelAreLetGoOfOnceByTheLastHolder() =
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(40)
            .invocationsPerIteration(2_000)
            .check(LentClaimModel::class.java)
}
