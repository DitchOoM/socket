@file:OptIn(
    com.ditchoom.sansio.InternalSansIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    ExperimentalAtomicApi::class,
)

package com.ditchoom.http.h2.server

import com.ditchoom.io.Begins
import com.ditchoom.io.Deadline
import com.ditchoom.io.startOwed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.LinkMoves
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.after
import com.ditchoom.tcp.SendProgress
import kotlinx.coroutines.CoroutineScope
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** What a [SendWatch] saw: for [lasted] the client took nothing, of the [limit] it had. */
internal class SendStalled(
    val lasted: Duration,
    val limit: Duration,
)

/**
 * Whether the client of one served connection still takes what is written to it. While bytes wait in the connection's pump it looks four
 * times in [limit], and tells [stalled] once a whole [limit] passed in which not one byte was taken. Any progress begins the wait anew, seen to the
 * byte where the connection can say so ([SendProgress]) and otherwise by the pump's portions of up to 64 KiB.
 *
 * With [Deadline.UntilClosed] it only knows whether bytes wait. It costs a message two stores and no memory. The coroutine that looks exists while bytes wait, and ends at the first look that finds none.
 */
internal class SendWatch(
    private val limit: Deadline,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val transport: Transport,
    private val stalled: (SendStalled) -> Unit,
) : LinkMoves {
    private sealed interface Watcher {
        object None : Watcher

        object Looking : Watcher
    }

    /** Bytes written and not taken, as the lane told last. */
    private val waiting = AtomicLong(0L)
    private val taken = AtomicLong(0L)
    private val watcher = AtomicReference<Watcher>(Watcher.None)

    /** Whether bytes that were written wait for the client to take them. */
    fun isWaiting(): Boolean = waiting.load() != 0L

    override fun arrived() = Unit

    override fun left(
        written: Long,
        taken: Long,
    ) {
        this.taken.store(taken)
        waiting.store(written - taken)
        if (written == taken || limit !is Deadline.Within) return
        if (watcher.load() === Watcher.Looking || !watcher.compareAndSet(Watcher.None, Watcher.Looking)) return
        scope.startOwed(begins = Begins.WhileActive, work = { look(limit.duration) }) { }
    }

    private suspend fun look(wait: Duration) {
        var atTaken = taken.load()
        var atProgress = progress()
        var since = clock.now()
        while (true) {
            clock.sleepUntil(clock.now().after(wait / LOOKS))
            if (waiting.load() == 0L) {
                watcher.store(Watcher.None)
                // The lane may have written between the look and that store, and found a watcher.
                if (waiting.load() == 0L || !watcher.compareAndSet(Watcher.None, Watcher.Looking)) return
            }
            val nowTaken = taken.load()
            val nowProgress = progress()
            val now = clock.now()
            if (nowTaken != atTaken || nowProgress != atProgress) {
                atTaken = nowTaken
                atProgress = nowProgress
                since = now
            } else {
                val lasted = (now.raw - since.raw).nanoseconds
                if (lasted >= wait) return stalled(SendStalled(lasted, wait))
            }
        }
    }

    private suspend fun progress(): Long = if (transport is SendProgress) transport.sendProgress() else 0L

    private companion object {
        const val LOOKS = 4
    }
}
