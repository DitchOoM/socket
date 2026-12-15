package com.ditchoom.quic.quiche

import com.ditchoom.quic.forEach
import com.ditchoom.testshared.AllocationWindows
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
        // One pass of the measured code loads and links what it touches (a fixed 944 B measured); both stay short of the
        // compiler that would remove a box, which would prove nothing of the interpreted code a short run executes.
        AllocationWindows.bytesOf { repeat(MEASURED_ROUNDS) { for (handle in handles) RecvInfoLifecycleGuard.onUse(handle) } }
        // A real allocation per check is in every window; a compile request's one-time charge is in one.
        val nothing = AllocationWindows.smallestOf { }
        val checked =
            AllocationWindows.smallestOf {
                repeat(
                    MEASURED_ROUNDS,
                ) { for (handle in handles) RecvInfoLifecycleGuard.onUse(handle) }
            }
        assertEquals(nothing, checked, "checking ${MEASURED_ROUNDS * HANDLES} uses allocated $checked bytes, measuring nothing $nothing")
    }

    @Test
    fun aUseAfterFreeIsCaught() {
        val handle = FIRST_HANDLE + 2L * HANDLES + 1_000L
        RecvInfoLifecycleGuard.onNew(handle)
        RecvInfoLifecycleGuard.onFree(handle)
        assertEquals(Violation.UseAfterFree, assertFailsWith<RecvInfoLifecycleViolation> { RecvInfoLifecycleGuard.onUse(handle) }.violation)
    }

    @Test
    fun aSecondFreeIsCaught() {
        val handle = FIRST_HANDLE + 2L * HANDLES + 2_000L
        RecvInfoLifecycleGuard.onNew(handle)
        RecvInfoLifecycleGuard.onFree(handle)
        assertEquals(Violation.DoubleFree, assertFailsWith<RecvInfoLifecycleViolation> { RecvInfoLifecycleGuard.onFree(handle) }.violation)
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
