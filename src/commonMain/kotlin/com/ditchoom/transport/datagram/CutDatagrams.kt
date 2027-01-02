@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.transport.datagram

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.DatagramsTruncated
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.after
import com.ditchoom.sansio.tell
import com.ditchoom.transport.InternalSocketApi
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.seconds

/**
 * The datagrams a channel dropped because they were larger than its receive buffer of [room]. The receive that met one goes on waiting
 * and its caller is told nothing, so each is counted here and told to the observer of whoever opened the channel, with the fact a
 * datagram link tells ([DatagramsTruncated]). A peer nobody chose decides how many there are, so they are summed: the first is told at
 * once, those of the next [TELL_EVERY] in one fact by the first after it, and what is left when the channel closes.
 */
@InternalSocketApi
class CutDatagrams(
    private val room: ByteCount,
) {
    /** Who hears of them. */
    private sealed interface Told {
        data object Nobody : Told

        class To(
            val watch: Watch,
            val at: Where.Link,
            val clock: Clock,
        ) : Told
    }

    private val dropped = AtomicLong(0L)
    private val untold = AtomicLong(0L)
    private val tellsAgainAt = AtomicLong(Long.MIN_VALUE)
    private val told = AtomicReference<Told>(Told.Nobody)

    val count: Long get() = dropped.load()

    /** From now on they are told to [watch], as the channel [at], in the time of [clock]. Before the channel's first receive, so none is missed. */
    fun tellTo(
        watch: Watch,
        at: Where.Link,
        clock: Clock,
    ) = told.store(if (watch is Watch.Off) Told.Nobody else Told.To(watch, at, clock))

    /** One was dropped. Any thread. */
    fun drop() {
        dropped.addAndFetch(1L).let { }
        when (val to = told.load()) {
            is Told.Nobody -> Unit
            is Told.To -> {
                untold.addAndFetch(1L).let { }
                val now = to.clock.now()
                val due = tellsAgainAt.load()
                if (now.raw >= due && tellsAgainAt.compareAndSet(due, now.after(TELL_EVERY).raw)) tellRest(to)
            }
        }
    }

    /** Tells those no fact named yet: the channel closes. Any thread. */
    fun tellRest() =
        when (val to = told.load()) {
            is Told.Nobody -> Unit
            is Told.To -> tellRest(to)
        }

    private fun tellRest(to: Told.To) {
        val rest = untold.exchange(0L)
        if (rest == 0L) return
        to.watch.tell(DatagramLayer, Level.Warning) { DatagramsTruncated(rest, room, to.at) }
    }

    internal companion object {
        /** At most one fact in this time, however many are dropped in it. */
        val TELL_EVERY = 1.seconds
    }
}

/** A channel whose receive buffer a datagram may not fit in. Node's is none: it delivers every datagram whole. */
@InternalSocketApi
interface DropsWhatIsCut {
    val cut: CutDatagrams
}
