package com.ditchoom.io

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/**
 * Proof that the code holding it does not run on a caller's thread, which may be a main thread. What opens files, loads a library
 * or asks the JDK for something it loads on first use takes one, so it cannot be reached from a public function's own thread:
 * [run] hands one to work it moved to the blocking-work threads, and [vouchedOwnThread] is the claim of code that already runs on
 * a thread the library owns (a setup lane, a loop).
 */
@InternalIoApi
class OffCaller private constructor() {
    companion object {
        private val proof = OffCaller()

        /** Counted apart from Dispatchers.IO's 64, which an app may have blocked in calls that wait for the very open this prepares. */
        private val threads = Dispatchers.IO.limitedParallelism(4)

        /** Runs [work] on the blocking-work threads and answers what it made. */
        suspend fun <T> run(work: (OffCaller) -> T): T = withContext(threads) { work(proof) }

        /**
         * The proof for code that is on a thread of the library's own already. The caller vouches for it; every use is found by
         * this name.
         */
        fun vouchedOwnThread(): OffCaller = proof
    }
}

/** What an [OpenPreparation] left. */
@InternalIoApi
sealed interface Prepared {
    /** Everything is made and kept: later opens read one reference and dispatch nothing. */
    data object Ready : Prepared

    /** The process has too few free descriptors for its first open ([FirstOpen]): nothing was begun. */
    data object NoRoom : Prepared

    /** Something could not be made for a reason that may pass: the open goes on without it, and the next open prepares again. */
    data object Again : Prepared
}

/**
 * What a module makes before it opens a socket (its errno table, its native library, the descriptor limit), made off the caller's
 * thread: the first open of a process hops to the blocking-work threads for [prepare], and every open after a [Prepared.Ready]
 * is one read of a reference, with no dispatch.
 */
@InternalIoApi
class OpenPreparation(
    private val prepare: (OffCaller) -> Prepared,
) {
    private val state = AtomicReference<Prepared>(Prepared.Again)

    /** [Prepared.Ready] at once when it is; else [prepare] on the blocking-work threads, and its answer. */
    suspend fun ensure(): Prepared {
        val now: Prepared = state.get()
        if (now === Prepared.Ready) return now
        return OffCaller.run { on ->
            ForeignMemory.first()
            prepare(on).also { state.set(it) }
        }
    }
}
