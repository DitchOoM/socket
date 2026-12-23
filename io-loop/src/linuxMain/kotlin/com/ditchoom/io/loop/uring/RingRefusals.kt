package com.ditchoom.io.loop.uring

import platform.posix.EAGAIN
import platform.posix.EBUSY
import platform.posix.EINTR
import platform.posix.ENOMEM
import platform.posix.ETIME

/** What the loop does after a wait in the kernel. */
internal sealed interface AfterWait {
    /** The wait was one: something completed, or its time was over. */
    data object GoOn : AfterWait

    /** The kernel refused to wait, so the loop sleeps [micros] itself before it asks again. */
    class Sleep(
        val micros: Int,
    ) : AfterWait

    /** The kernel has refused with [errno] for longer than a passing shortage lasts: this ring is of no use. */
    class GiveUp(
        val errno: Int,
    ) : AfterWait
}

/**
 * Judges the answers of `io_uring_enter` to the loop's wait. A refused wait returns at once, so the sleep between two of them is the
 * loop's own: it doubles from 1 ms to 64 ms. A shortage (EAGAIN, EBUSY, ENOMEM) is waited out however long it lasts. Any other refusal
 * is an answer about this ring or this process (EBADFD, or EPERM from a seccomp filter that lets the setup through but not the enter):
 * after [GIVE_UP_AFTER_MICROS] of nothing else the life ends with it.
 */
internal class RingRefusals {
    private var nextSleep = FIRST_SLEEP_MICROS
    private var slept = 0

    /** [result] is what the wait returned: 0, or `-errno`. */
    fun after(result: Int): AfterWait {
        if (result >= 0 || result == -ETIME || result == -EINTR) {
            nextSleep = FIRST_SLEEP_MICROS
            slept = 0
            return AfterWait.GoOn
        }
        val passing = result == -EAGAIN || result == -EBUSY || result == -ENOMEM
        if (!passing && slept >= GIVE_UP_AFTER_MICROS) return AfterWait.GiveUp(-result)
        val sleep = nextSleep
        nextSleep = minOf(sleep * 2, LONGEST_SLEEP_MICROS)
        slept = minOf(slept + sleep, GIVE_UP_AFTER_MICROS)
        return AfterWait.Sleep(sleep)
    }

    companion object {
        const val FIRST_SLEEP_MICROS = 1_000
        const val LONGEST_SLEEP_MICROS = 64_000

        /** As long as setup waits for memory to come back ([ENOMEM_SETUP_PASSES]). */
        const val GIVE_UP_AFTER_MICROS = 2_000_000
    }
}
