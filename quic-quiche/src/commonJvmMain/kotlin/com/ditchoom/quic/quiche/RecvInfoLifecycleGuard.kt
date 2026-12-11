package com.ditchoom.quic.quiche

import com.ditchoom.quic.forEach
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
    fun onNew(handle: Long) = RecvInfoLiveness.mark(handle, HandleState.Alive)

    fun onFree(handle: Long) {
        val freed = HandleState.Freed(Thread.currentThread().name, Throwable().stackTrace)
        when (val prior = RecvInfoLiveness.mark(handle, freed)) {
            is HandleState.Freed -> report(RecvInfoLifecycleViolation(Violation.DoubleFree, handle, prior))
            is HandleState.Alive, is HandleState.Unseen -> Unit
        }
    }

    /** Throws [RecvInfoLifecycleViolation] when [handle] was freed; allocates nothing otherwise. */
    fun onUse(handle: Long) =
        when (val state = RecvInfoLiveness.stateOf(handle)) {
            is HandleState.Freed -> report(RecvInfoLifecycleViolation(Violation.UseAfterFree, handle, state))
            is HandleState.Alive, is HandleState.Unseen -> Unit
        }

    private fun report(violation: RecvInfoLifecycleViolation): Nothing {
        val banner = "===== RECV_INFO LIFECYCLE VIOLATION ====="
        System.err.println(
            buildString {
                appendLine(banner)
                appendLine(violation.message)
                appendLine("freed by thread [${violation.freed.thread}] at:")
                violation.freed.stack
                    .take(STACK_DEPTH)
                    .forEach { appendLine("    at $it") }
                appendLine("offending access on thread [${Thread.currentThread().name}] at:")
                Throwable().stackTrace.take(STACK_DEPTH).forEach { appendLine("    at $it") }
                append(banner)
            },
        )
        System.err.flush()
        throw violation
    }

    private const val STACK_DEPTH = 25
}

/** What the guard last saw of one recv_info address. */
internal sealed interface HandleState {
    /** The guard has no record of the address. */
    data object Unseen : HandleState

    data object Alive : HandleState

    /** Freed on [thread], at [stack]. */
    class Freed(
        val thread: String,
        val stack: Array<StackTraceElement>,
    ) : HandleState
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
        get() = "${violation.what} (handle=0x${handle.toString(HEX)}), freed on thread [${freed.thread}]; see stderr for both stacks"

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
 * compare-and-set and never removed, beside the state of each. Reading an address's state allocates nothing. Created on
 * the guard's first use, so a process without the guard holds none of it.
 */
private object RecvInfoLiveness {
    private const val SLOT_BITS = 18
    private const val SLOTS = 1 shl SLOT_BITS
    private const val MASK = SLOTS - 1

    /** No address is zero: a slot holding zero is unclaimed. */
    private const val UNCLAIMED = 0L
    private const val FIBONACCI = -7046029254386353131L

    private val addresses = AtomicLongArray(SLOTS)
    private val states = AtomicReferenceArray<HandleState>(Array<HandleState>(SLOTS) { HandleState.Unseen })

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

    /** Records [state] for [handle] and answers the state it replaced. */
    fun mark(
        handle: Long,
        state: HandleState,
    ): HandleState = states.getAndSet(claim(handle), state)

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
