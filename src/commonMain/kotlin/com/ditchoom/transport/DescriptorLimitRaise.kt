@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.transport

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What a server's bind may do about the process's open-file limit (`RLIMIT_NOFILE`), set on the config with
 * [TransportConfig.withDescriptorLimit]. Every accepted connection and every QUIC endpoint holds one descriptor, and
 * the usual soft limits (1024 on Linux, 256 on macOS) end a busy server with `EMFILE` long before its hardware does.
 */
sealed interface DescriptorLimitPolicy {
    /**
     * The first bind of the process raises the soft limit to the hard limit (on macOS to `kern.maxfilesperproc`, as the
     * JDK does), on Kotlin/Native on Linux and Apple. The default. A limit is never lowered. The JVM's own launcher already
     * raises it, and Node and a browser expose none, so there it only reads.
     */
    data object RaiseToHard : DescriptorLimitPolicy

    /** The bind leaves the limit as the embedder set it: the embedder manages limits itself. It still reports a low one. */
    data object LeaveAsIs : DescriptorLimitPolicy
}

/** The hard limit of `RLIMIT_NOFILE`: the most the soft limit can be raised to without privilege. */
sealed interface DescriptorCeiling {
    /** At most [descriptors]. */
    data class Bounded(
        val descriptors: Long,
    ) : DescriptorCeiling

    /** No hard limit (`RLIM_INFINITY`). */
    data object Unlimited : DescriptorCeiling

    /** The platform does not expose it here. */
    data object Unreadable : DescriptorCeiling
}

/** The soft and hard limits of the process, as the platform reports them. */
data class DescriptorLimits(
    val soft: DescriptorLimit,
    val hard: DescriptorCeiling,
)

/** What this process's bind-time raise of the soft limit came to. */
sealed interface DescriptorRaise {
    /** The soft limit was raised from [from] to [to] descriptors. */
    data class Raised(
        val from: Long,
        val to: Long,
    ) : DescriptorRaise

    /** The soft limit already was as high as it may go, [descriptors]. */
    data class AtCeiling(
        val descriptors: Long,
    ) : DescriptorRaise

    /** The config's policy is [DescriptorLimitPolicy.LeaveAsIs]. */
    data object Declined : DescriptorRaise

    /** This platform's runtime sets the limit itself (the JVM) or has none to set (Node, a browser). */
    data object NotOurs : DescriptorRaise

    /** The platform refused to set the limit: [errno] is its error number. */
    data class Refused(
        val errno: Int,
    ) : DescriptorRaise
}

/**
 * A server bound with the process's descriptor limit at [limits] (after [raise]), below the [threshold] of
 * [LOW_DESCRIPTOR_LIMIT]: past that many open sockets the server's accepts fail with `EMFILE`. Raise it with `ulimit -n`
 * (a shell), `LimitNOFILE=` (a systemd unit), `launchctl limit maxfiles` (macOS) or the container's `--ulimit nofile`.
 * A [Level.Warning], told once per bind to the observer of the config ([TransportConfig.withObserver]).
 */
@ConsistentCopyVisibility
data class DescriptorLimitLow internal constructor(
    val limits: DescriptorLimits,
    val raise: DescriptorRaise,
    val threshold: Long,
    override val at: Where,
) : SocketObserved {
    override val level: Level get() = Level.Warning

    override fun toString(): String =
        "$level $at DescriptorLimitLow(${limits.soft}, hard=${limits.hard}, raise=$raise, threshold=$threshold; " +
            "raise it with ulimit -n, systemd LimitNOFILE or launchctl limit maxfiles)"
}

/**
 * The soft limit below which a server is warned. 4096: the classic 1024 default ends a server at a thousand clients and
 * macOS's 256 at two hundred, so anything under four times the former was not chosen for a server; at 4096 and above
 * the limit was set on purpose and the warning stays quiet.
 */
const val LOW_DESCRIPTOR_LIMIT: Long = 4096L

/** The highest soft limit a hard limit of [hard] allows, [cap] where it is unlimited or above the platform's own cap. */
internal fun raisedSoftLimit(
    soft: Long,
    hard: DescriptorCeiling,
    cap: Long,
): Long? {
    val most =
        when (hard) {
            is DescriptorCeiling.Bounded -> minOf(hard.descriptors, cap)
            DescriptorCeiling.Unlimited -> cap
            DescriptorCeiling.Unreadable -> return null
        }
    return if (most > soft) most else null
}

/**
 * The process's descriptor limit at a server's bind, raised once per budget under [DescriptorLimitPolicy.RaiseToHard]
 * and reported through the observer when it stays low. Binds use [Process], the one budget of the process; a test makes
 * its own to see the first raise again.
 */
@InternalSocketApi
class DescriptorBudget
    @InternalSocketApi
    constructor() {
        private val raised = AtomicReference<DescriptorRaise?>(null)

        /**
         * Called by a bind that succeeded on [at]: raises the soft limit as [policy] says, then tells [watch] when what is
         * left is below [LOW_DESCRIPTOR_LIMIT]. Cheap after the first call: one read of the limits. A
         * [DescriptorLimitPolicy.LeaveAsIs] bind does not use up the one raise.
         */
        fun onServerBind(
            policy: DescriptorLimitPolicy,
            watch: Watch,
            at: Where.Server,
        ) {
            val raise =
                when (policy) {
                    DescriptorLimitPolicy.LeaveAsIs -> DescriptorRaise.Declined
                    DescriptorLimitPolicy.RaiseToHard -> raisedOnce()
                }
            warnIfLow(readDescriptorLimit(), ::readDescriptorCeiling, raise, watch, at)
        }

        private fun raisedOnce(): DescriptorRaise {
            raised.load()?.let { return it }
            val now = raiseDescriptorLimit()
            raised.compareAndSet(null, now)
            return raised.load() ?: now
        }

        companion object {
            /** The process's budget: every bind of this library reports to it. */
            @InternalSocketApi
            val Process: DescriptorBudget = DescriptorBudget()
        }
    }

/** Tells [watch] a [DescriptorLimitLow] when [soft] is readable and below [LOW_DESCRIPTOR_LIMIT]; [hard] is read only then. */
internal fun warnIfLow(
    soft: DescriptorLimit,
    hard: () -> DescriptorCeiling,
    raise: DescriptorRaise,
    watch: Watch,
    at: Where.Server,
) {
    if (soft is DescriptorLimit.Soft && soft.descriptors < LOW_DESCRIPTOR_LIMIT) {
        watch.tell { DescriptorLimitLow(DescriptorLimits(soft, hard()), raise, LOW_DESCRIPTOR_LIMIT, at) }
    }
}

/** Raises the soft limit to the highest the hard limit and the platform allow; never lowers it. Where the platform does so. */
internal expect fun raiseDescriptorLimit(): DescriptorRaise

/** The hard limit of `RLIMIT_NOFILE`, read without opening a descriptor where the platform allows. */
@InternalSocketApi
expect fun readDescriptorCeiling(): DescriptorCeiling
