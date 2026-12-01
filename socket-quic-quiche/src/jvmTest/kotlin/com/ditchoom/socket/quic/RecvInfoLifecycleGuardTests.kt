package com.ditchoom.socket.quic

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The recv_info lifecycle guard: what it catches, and that checking a use allocates nothing, so an allocation gate run
 * with the guard on measures the product and not the guard.
 *
 * Handles here are odd, which no native allocation is, so they never meet a real recv_info's slot.
 */
class RecvInfoLifecycleGuardTests {
    @Test
    fun checkingAUseOfALiveRecvInfoAllocatesNothing() {
        val handles = LongArray(HANDLES) { FIRST_HANDLE + 2L * it }
        handles.forEach(RecvInfoLifecycleGuard::onNew)
        // Not warmed: a compiler that removes a box proves nothing of the interpreter and C1 code a short run executes.
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        threads.getThreadAllocatedBytes(id)
        val before = threads.getThreadAllocatedBytes(id)
        repeat(MEASURED_ROUNDS) { for (handle in handles) RecvInfoLifecycleGuard.onUse(handle) }
        val allocated = threads.getThreadAllocatedBytes(id) - before
        assertEquals(0L, allocated, "checking ${MEASURED_ROUNDS * HANDLES} uses allocated $allocated bytes")
    }

    @Test
    fun aUseAfterFreeIsCaught() {
        val handle = FIRST_HANDLE + 2L * HANDLES + 1_000L
        RecvInfoLifecycleGuard.onNew(handle)
        RecvInfoLifecycleGuard.onFree(handle)
        assertFailsWith<RuntimeException> { RecvInfoLifecycleGuard.onUse(handle) }
    }

    @Test
    fun aSecondFreeIsCaught() {
        val handle = FIRST_HANDLE + 2L * HANDLES + 2_000L
        RecvInfoLifecycleGuard.onNew(handle)
        RecvInfoLifecycleGuard.onFree(handle)
        assertFailsWith<RuntimeException> { RecvInfoLifecycleGuard.onFree(handle) }
    }

    @Test
    fun anAddressAllocatedAgainIsLive() {
        val handle = FIRST_HANDLE + 2L * HANDLES + 3_000L
        RecvInfoLifecycleGuard.onNew(handle)
        RecvInfoLifecycleGuard.onFree(handle)
        RecvInfoLifecycleGuard.onNew(handle)
        RecvInfoLifecycleGuard.onUse(handle)
    }

    private companion object {
        /** Odd and far above the small-number cache, as a boxed key would not be. */
        const val FIRST_HANDLE = 0x7F00_0000_0001L
        const val HANDLES = 64
        const val MEASURED_ROUNDS = 100
    }
}
