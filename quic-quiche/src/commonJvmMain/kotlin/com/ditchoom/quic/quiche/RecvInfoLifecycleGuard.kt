package com.ditchoom.quic.quiche

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Debug-gated lifecycle guard for `quiche_recv_info` allocations: tracks every recv_info handle's liveness and, the
 * instant a `connRecv` or a second `recvInfoFree` touches a freed handle, prints the freeing stack beside the offending
 * one and throws [RecvInfoLifecycleViolation], so a use-after-free names the free that raced it instead of ending in an
 * opaque native SIGSEGV.
 *
 * Enabled by `-Dquic.recvInfoGuard=1` or `QUIC_RECVINFO_GUARD=1`. Checking a use allocates nothing and takes no lock, so
 * a test that measures allocations or timing with the guard on measures the product.
 *
 * Liveness is keyed by native address: a freed address malloc hands out again as a fresh recv_info reads live.
 */
internal object RecvInfoLifecycleGuard {
    private val ACTIVE = setOf("1", "true", "yes", "on")

    val enabled: Boolean =
        System.getProperty("quic.recvInfoGuard")?.lowercase() in ACTIVE ||
            System.getenv("QUIC_RECVINFO_GUARD")?.lowercase() in ACTIVE

    /** A fresh allocation reclaims its address's slot, legitimately even when malloc reused a freed address. */
    fun onNew(handle: Long) {
        Liveness.table.alive(handle)
    }

    fun onFree(handle: Long) {
        val here = Throwable().stackTrace
        val freed = HandleState.Freed.Recent(Thread.currentThread().name, here.copyOf(minOf(here.size, STACK_DEPTH)).requireNoNulls())
        when (val prior = Liveness.table.free(handle, freed)) {
            is HandleState.Freed -> report(RecvInfoLifecycleViolation(Violation.DoubleFree, handle, prior))
            is HandleState.Alive, is HandleState.Unseen -> Unit
        }
    }

    /** Throws [RecvInfoLifecycleViolation] when [handle] was freed; allocates nothing otherwise. */
    fun onUse(handle: Long) =
        when (val state = Liveness.table.stateOf(handle)) {
            is HandleState.Freed -> report(RecvInfoLifecycleViolation(Violation.UseAfterFree, handle, state))
            is HandleState.Alive, is HandleState.Unseen -> Unit
        }

    private fun report(violation: RecvInfoLifecycleViolation): Nothing {
        val banner = "===== RECV_INFO LIFECYCLE VIOLATION ====="
        System.err.println(
            buildString {
                appendLine(banner)
                appendLine(violation.message)
                when (val freed = violation.freed) {
                    is HandleState.Freed.Recent -> {
                        appendLine("freed by thread [${freed.thread}] at:")
                        freed.stack.forEach { appendLine("    at $it") }
                    }
                    is HandleState.Freed.Earlier -> appendLine(EARLIER)
                }
                appendLine("offending access on thread [${Thread.currentThread().name}] at:")
                Throwable().stackTrace.take(STACK_DEPTH).forEach { appendLine("    at $it") }
                append(banner)
            },
        )
        System.err.flush()
        throw violation
    }

    private const val STACK_DEPTH = 25

    /** Created on the guard's first use, so a process without the guard holds none of it. */
    private object Liveness {
        val table = RecvInfoLiveness()
    }
}

private const val EARLIER = "freed before the newest frees the guard keeps a stack of"

/** What the guard last saw of one recv_info address. */
internal sealed interface HandleState {
    /** The guard has no record of the address. */
    data object Unseen : HandleState

    data object Alive : HandleState

    sealed interface Freed : HandleState {
        /** Freed on [thread], at [stack]: one of the newest frees. */
        class Recent(
            val thread: String,
            val stack: Array<StackTraceElement>,
        ) : Freed

        /** Freed longer ago than the guard keeps stacks. */
        data object Earlier : Freed
    }
}

/** Which misuse of a recv_info the guard caught. */
internal enum class Violation(
    val what: String,
) {
    UseAfterFree("USE-AFTER-FREE of recv_info in connRecv"),
    DoubleFree("DOUBLE FREE of recv_info"),
}

/** A recv_info [handle] was used or freed after [freed] freed it. */
internal class RecvInfoLifecycleViolation(
    val violation: Violation,
    val handle: Long,
    val freed: HandleState.Freed,
) : RuntimeException() {
    override val message: String
        get() = "${violation.what} (handle=0x${handle.toString(HEX)}), ${freedWhere()}"

    private fun freedWhere(): String =
        when (freed) {
            is HandleState.Freed.Recent -> "freed on thread [${freed.thread}]; see stderr for both stacks"
            is HandleState.Freed.Earlier -> "$EARLIER; see stderr for the offending stack"
        }

    private companion object {
        const val HEX = 16
    }
}

/** The guard's table has a slot for no further address. */
internal class RecvInfoGuardFull(
    val slots: Int,
) : RuntimeException() {
    override val message: String get() = "the recv_info guard tracks at most $slots distinct addresses"
}

/**
 * The state of each recv_info address the guard has seen: an open-addressed table of addresses, each claimed once by a
 * compare-and-set and never removed, beside the state of each. Reading an address's state allocates nothing. Every freed
 * address is known as freed; the stack that freed it is kept for the newest [stacks] frees only, so the table's own 4 MB and
 * those stacks (about 1.4 kB each) are all it ever holds.
 */
internal class RecvInfoLiveness(
    private val stacks: Int = STACKS,
) {
    /** A place in the ring of the newest frees. */
    private sealed interface Place {
        data object Vacant : Place

        /** A free that still has its stack: the table slot it marked, and the state it put there. */
        class Taken(
            val slot: Int,
            val freed: HandleState.Freed.Recent,
        ) : Place
    }

    private val addresses = AtomicLongArray(SLOTS)
    private val states = AtomicReferenceArray<HandleState>(Array<HandleState>(SLOTS) { HandleState.Unseen })

    /** The frees that still have their stack: a ring, each new one taking the place of the oldest. */
    private val newest = AtomicReferenceArray(Array<Place>(stacks) { Place.Vacant })
    private val frees = AtomicInteger()

    fun stateOf(handle: Long): HandleState {
        var i = home(handle)
        repeat(SLOTS) {
            when (addresses.get(i)) {
                handle -> return states.get(i)
                UNCLAIMED -> return HandleState.Unseen
            }
            i = (i + 1) and MASK
        }
        return HandleState.Unseen
    }

    /** Records [handle] as live. */
    fun alive(handle: Long) = states.set(claim(handle), HandleState.Alive)

    /** Records [handle] as freed by [freed] and answers the state that replaced. */
    fun free(
        handle: Long,
        freed: HandleState.Freed.Recent,
    ): HandleState {
        val slot = claim(handle)
        val prior = states.getAndSet(slot, freed)
        val turn = Math.floorMod(frees.getAndIncrement(), stacks)
        when (val oldest = newest.getAndSet(turn, Place.Taken(slot, freed))) {
            // Only if that free is still what the address's slot says: the address may be live again, or freed again since.
            is Place.Taken -> states.compareAndSet(oldest.slot, oldest.freed, HandleState.Freed.Earlier)
            is Place.Vacant -> Unit
        }
        return prior
    }

    private fun claim(handle: Long): Int {
        var i = home(handle)
        repeat(SLOTS) {
            if (addresses.get(i) == handle) return i
            if (addresses.compareAndSet(i, UNCLAIMED, handle) || addresses.get(i) == handle) return i
            i = (i + 1) and MASK
        }
        throw RecvInfoGuardFull(SLOTS)
    }

    private fun home(handle: Long): Int = ((handle * FIBONACCI) ushr (Long.SIZE_BITS - SLOT_BITS)).toInt()

    private companion object {
        const val SLOT_BITS = 18
        const val SLOTS = 1 shl SLOT_BITS
        const val MASK = SLOTS - 1

        /** No address is zero: a slot holding zero is unclaimed. */
        const val UNCLAIMED = 0L
        const val FIBONACCI = -7046029254386353131L

        /** The frees whose stack is kept: about 3 MB of them. */
        const val STACKS = 2048
    }
}

/**
 * Returns [api] wrapped in the recv_info lifecycle guard when it's enabled, else [api] unchanged.
 * Call from every `loadQuicheApi` so both the JNI and FFM backends are covered. Public (not
 * `internal`) because the JDK 21+ FFM loader lives in the separate `jvm21Main` multi-release source
 * set, which can only see public common symbols; the guard types it delegates to stay internal.
 */
internal fun maybeGuardRecvInfo(api: QuicheApi): QuicheApi = if (RecvInfoLifecycleGuard.enabled) RecvInfoGuardQuicheApi(api) else api

/**
 * Wraps a [QuicheApi] to route recv_info new/free/use through [RecvInfoLifecycleGuard]. Kotlin
 * interface delegation (`by delegate`) forwards every other call unchanged, so only the three
 * lifecycle-relevant methods carry guard overhead.
 */
internal class RecvInfoGuardQuicheApi(
    // Not private: the backend-identity guard has to see *through* this wrapper to name the
    // concrete backend, otherwise "which backend ran" stays unobservable and the FFM CI lane can
    // report green having silently run JNI.
    internal val delegate: QuicheApi,
) : QuicheApi by delegate {
    init {
        // Every call but the recv_info lifecycle is forwarded, so the backend's clock pin is this wrapper's too.
        when (val bound = QuicheClockPins.of(delegate)) {
            is PinLookup.Bound -> QuicheClockPins.bind(this, bound.pin)
            is PinLookup.NotBound -> Unit
        }
    }

    override fun recvInfoNew(
        fromAddr: Long,
        fromAddrLen: Int,
        toAddr: Long,
        toAddrLen: Int,
    ): QuicheRecvInfo =
        delegate
            .recvInfoNew(fromAddr, fromAddrLen, toAddr, toAddrLen)
            .also { RecvInfoLifecycleGuard.onNew(it.handle) }

    override fun recvInfoFree(info: QuicheRecvInfo) {
        RecvInfoLifecycleGuard.onFree(info.handle)
        delegate.recvInfoFree(info)
    }

    override fun connRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        recvInfo: QuicheRecvInfo,
    ): Int {
        RecvInfoLifecycleGuard.onUse(recvInfo.handle)
        return delegate.connRecv(conn, buf, bufLen, recvInfo)
    }
}
