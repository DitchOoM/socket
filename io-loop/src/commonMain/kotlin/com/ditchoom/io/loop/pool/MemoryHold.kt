@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.io.loop.pool

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.Published
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What [MemoryHold.acquire] answers. */
@InternalIoApi
sealed interface Hold<out W> {
    /** The memory is held until [claim] is released. */
    class Held(
        val claim: MemoryHold<*>.Claim,
    ) : Hold<Nothing>

    /** The memory was freed: its founder let go for [why], and every claim after it. */
    class AlreadyFreed<out W>(
        val why: W,
    ) : Hold<W>
}

/** What [MemoryHold.Claim.release] and [MemoryHold.Founding.release] did. */
@InternalIoApi
enum class ClaimRelease { Released, AlreadyReleased }

/** Who holds a [MemoryHold]'s memory. */
private sealed interface Holders<out W> {
    /** The founder, and [claims] claims beside it. */
    class Founded(
        val claims: Int,
    ) : Holders<Nothing>

    /** The founder let go for [why]; [claims] claims, at least one, still hold. */
    class Draining<out W>(
        val claims: Int,
        val why: W,
    ) : Holders<W>

    /** Nobody: the memory was freed, its founder having let go for [why]. */
    class Freed<out W>(
        val why: W,
    ) : Holders<W>
}

/**
 * Memory shared by a loop and every connection on it, freed when the last holder lets go: the loop holds it from the
 * start through [founding], which lets go with why it did ([W]), and each connection through the claim [acquire] gave
 * it. Each claim lets go once, so no holder can release another's share; once freed the memory is never held again,
 * and a later [acquire] is told the founder's why.
 */
@Published
@InternalIoApi
class MemoryHold<W>(
    private val freeAll: Runnable,
) {
    private val holders = AtomicReference<Holders<W>>(Holders.Founded(0))

    /** The share the hold is made with: its maker's. */
    val founding = Founding()

    /** Any thread: a claim on the memory, unless it was freed already. */
    fun acquire(): Hold<W> {
        while (true) {
            val seen = holders.load()
            val next =
                when (seen) {
                    is Holders.Founded -> Holders.Founded(seen.claims + 1)
                    is Holders.Draining -> Holders.Draining(seen.claims + 1, seen.why)
                    is Holders.Freed -> return Hold.AlreadyFreed(seen.why)
                }
            if (holders.compareAndSet(seen, next)) return Hold.Held(Claim())
        }
    }

    /** One claim let go; a claim that holds keeps the memory, so a freed hold is never seen here. */
    private fun claimLetGo() {
        while (true) {
            val seen = holders.load()
            val next =
                when (seen) {
                    is Holders.Founded -> Holders.Founded(seen.claims - 1)
                    is Holders.Draining -> if (seen.claims == 1) Holders.Freed(seen.why) else Holders.Draining(seen.claims - 1, seen.why)
                    is Holders.Freed -> return
                }
            if (holders.compareAndSet(seen, next)) return freedBy(next)
        }
    }

    private fun freedBy(next: Holders<W>) =
        when (next) {
            is Holders.Freed -> freeAll.run()
            is Holders.Founded, is Holders.Draining -> Unit
        }

    /** The founder's share: released once, with why the founder let go; a second release does nothing. */
    @Published
    inner class Founding internal constructor() {
        fun release(why: W): ClaimRelease {
            while (true) {
                val seen = holders.load()
                val next =
                    when (seen) {
                        is Holders.Founded -> if (seen.claims == 0) Holders.Freed(why) else Holders.Draining(seen.claims, why)
                        is Holders.Draining, is Holders.Freed -> return ClaimRelease.AlreadyReleased
                    }
                if (holders.compareAndSet(seen, next)) {
                    freedBy(next)
                    return ClaimRelease.Released
                }
            }
        }
    }

    /** One holder's share: released once, by one compare-and-set; a second release does nothing. Made only by its hold. */
    @Published
    inner class Claim internal constructor() {
        private val state = AtomicInt(HELD)

        fun release(): ClaimRelease {
            if (!state.compareAndSet(HELD, RELEASED)) return ClaimRelease.AlreadyReleased
            claimLetGo()
            return ClaimRelease.Released
        }
    }

    private companion object {
        const val HELD = 0
        const val RELEASED = 1
    }
}
