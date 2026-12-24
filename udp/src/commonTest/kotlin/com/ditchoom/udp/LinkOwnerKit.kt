@file:OptIn(
    InternalSocketApi::class,
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalAtomicApi::class,
)

package com.ditchoom.udp

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.testkit.datagram.VirtualDatagramLink
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** A clock the test moves by hand: a sleeper wakes exactly when [advance] passes its time, on any thread. */
class LinkTestClock : Clock {
    private class Sleeper(
        val at: Long,
        val wake: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private val time = AtomicLong(0L)
    private val sleepers = AtomicReference<List<Sleeper>>(emptyList())
    private val registered = AtomicReference<List<Pair<Long, CompletableDeferred<Unit>>>>(emptyList())

    /** Returns once something sleeps until [at] on this clock: the fact a forced-order test waits for before it moves time. */
    suspend fun awaitSleeperUntil(at: Duration) {
        val want = at.inWholeNanoseconds
        val waiter = CompletableDeferred<Unit>()
        while (true) {
            val seen = registered.load()
            if (registered.compareAndSet(seen, seen + (want to waiter))) break
        }
        // A sleeper that registered before this call was made is in the list already.
        if (sleepers.load().any { it.at == want }) waiter.complete(Unit)
        waiter.await()
    }

    override fun now(): Nanos = Nanos(time.load())

    override suspend fun sleepUntil(time: Nanos) {
        if (time.raw <= this.time.load()) return
        val sleeper = Sleeper(time.raw)
        while (true) {
            val seen = sleepers.load()
            if (sleepers.compareAndSet(seen, seen + sleeper)) break
        }
        registered.load().filter { it.first == time.raw }.forEach { it.second.complete(Unit) }
        // advance may have passed this time between the check above and the registration: nobody else would wake it then.
        if (time.raw <= this.time.load()) sleeper.wake.complete(Unit)
        sleeper.wake.await()
    }

    fun advance(by: Duration) {
        val now = time.addAndFetch(by.inWholeNanoseconds)
        while (true) {
            val seen = sleepers.load()
            val (due, rest) = seen.partition { it.at <= now }
            if (sleepers.compareAndSet(seen, rest)) {
                due.forEach { it.wake.complete(Unit) }
                return
            }
        }
    }

    fun config(): TransportConfig = TransportConfig.Default.withClocks(Clocks(this, Clocks.System.wall))
}

/** A virtual link whose socket the test can stop taking writes: while [blocked], a pass takes nothing and every record stays queued. */
class GatedLink(
    val inner: VirtualDatagramLink,
) : DatagramLink by inner {
    private val gate = AtomicBoolean(false)
    private val noneTaken = SendResult.Took(0)

    /** Completed by the first pass the gate stopped. */
    val firstBlocked = CompletableDeferred<Unit>()

    var blocked: Boolean
        get() = gate.load()
        set(value) = gate.store(value)

    val sendsTaken = AtomicInt(0)

    override fun send(records: SendRecords): SendResult {
        if (!blocked) {
            val result = inner.send(records)
            if (result is SendResult.Took) sendsTaken.addAndFetch(result.count)
            return result
        }
        firstBlocked.complete(Unit)
        return noneTaken
    }

    var closes: Int = 0
        private set

    override fun close(): com.ditchoom.io.datagram.LinkClosed {
        closes++
        return inner.close()
    }
}

/** What opens [GatedLink]s on one [VirtualDatagramNet]; [onOpen] runs after the socket is made and before the open answers. */
class VirtualEngine(
    val net: VirtualDatagramNet,
    private val onOpen: () -> Unit = {},
) : DatagramEngine {
    val links = ArrayList<GatedLink>()
    var opens = 0
        private set

    override fun openWithoutWaiting(spec: LinkSpec): Opening = Opening.Settled(open(spec))

    override fun open(spec: LinkSpec): Opened {
        opens++
        val link = GatedLink(net.link(spec.bind.address()))
        links.add(link)
        onOpen()
        return Opened.Link(link, NoPaths, LinkGroups.None, spec.bind.address(), GrantedSocketBuffers.NotReported)
    }

    private object NoPaths : LinkPaths {
        override fun openBeside(
            local: PeerKey,
            binding: NetworkBinding,
        ): Beside = Beside.Unsupported

        override fun settleBeside(): Beside = Beside.Unsupported

        override fun promote() = Unit

        override fun reopen(): Reopened = Reopened.Refused(DatagramRefusal.LinkRefusal.Broken.Unsupported)

        override fun closeSecond() = Unit
    }
}
