@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.transport

import com.ditchoom.io.DescriptorCeiling
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorLimits
import com.ditchoom.io.DescriptorRaise
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.raiseDescriptorLimit
import com.ditchoom.io.readDescriptorCeiling
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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

/**
 * A server bound with the process's descriptor limit at [limits] (after [raise]), below the [threshold] of
 * [LOW_DESCRIPTOR_LIMIT]: past that many open sockets the server's accepts fail with `EMFILE`. Raise it with `ulimit -n`
 * (a shell), `LimitNOFILE=` (a systemd unit), `launchctl limit maxfiles` (macOS) or the container's `--ulimit nofile`.
 * A [Level.Warning], told once per bind to the observer of the config ([TransportConfig.observe]).
 */
@Value
class DescriptorLimitLow internal constructor(
    val limits: DescriptorLimits,
    val raise: DescriptorRaise,
    val threshold: Long,
    override val at: Where,
) : Fact(),
    SocketObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("soft", Shown(limits.soft.toString()))
        out.put("hard", Shown(limits.hard.toString()))
        out.put("raise", Shown(raise.toString()))
        out.put("threshold", threshold)
    }
}

/**
 * The soft limit below which a server is warned. 4096: the classic 1024 default ends a server at a thousand clients and
 * macOS's 256 at two hundred, so anything under four times the former was not chosen for a server; at 4096 and above
 * the limit was set on purpose and the warning stays quiet.
 */
@InternalSocketApi
const val LOW_DESCRIPTOR_LIMIT: Long = 4096L

/**
 * The process's descriptor limit at a server's bind, raised once per budget under [DescriptorLimitPolicy.RaiseToHard]
 * and reported through the observer when it stays low. Binds use [Process], the one budget of the process; a test makes
 * its own to see the first raise again.
 */
@InternalSocketApi
class DescriptorBudget
    internal constructor(
        private val firstRead: CoroutineDispatcher,
    ) {
        @InternalSocketApi
        constructor() : this(blockingWork)

        private val raised = AtomicReference<DescriptorRaise?>(null)

        /** True once a bind has read the limits: the first read may load a native library, the ones after it only call `getrlimit`. */
        private val warm = AtomicReference(false)

        /**
         * Called by a bind that succeeded on [at]: raises the soft limit as [policy] says, then tells [watch] when what is
         * left is below [LOW_DESCRIPTOR_LIMIT]. Cheap after the first call: one read of the limits. A
         * [DescriptorLimitPolicy.LeaveAsIs] bind does not use up the one raise.
         *
         * The first read of the limits may block (the JVM loads its `management` library), so the first call does it on
         * [blockingWork] and never on the caller's thread, which may be a main thread; every call after it runs in place,
         * so a bind pays one atomic load more and no thread hop. No cancellation is raised here: the server is already bound,
         * and would be left with no owner. That takes a [NonCancellable] around the hop: one added to the hop's own context lets
         * the report run, and still raises the caller's cancellation as it returns.
         */
        suspend fun onServerBind(
            policy: DescriptorLimitPolicy,
            watch: Watch,
            at: Where.Server,
            facts: LinkFacts = LinkFacts.OfTcp,
        ) {
            if (warm.load()) return report(policy, watch, at, facts)
            withContext(NonCancellable) { withContext(firstRead) { report(policy, watch, at, facts) } }
            warm.store(true)
        }

        private fun report(
            policy: DescriptorLimitPolicy,
            watch: Watch,
            at: Where.Server,
            facts: LinkFacts,
        ) {
            val raise =
                when (policy) {
                    DescriptorLimitPolicy.LeaveAsIs -> DescriptorRaise.Declined
                    DescriptorLimitPolicy.RaiseToHard -> raisedOnce()
                }
            warnIfLow(descriptorLimitOnBlockingWork(), ::readDescriptorCeiling, raise, watch, at, facts)
        }

        private fun raisedOnce(): DescriptorRaise {
            raised.load()?.let { return it }
            val now = raiseDescriptorLimit()
            raised.compareAndSet(null, now).let { }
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
    facts: LinkFacts = LinkFacts.OfTcp,
) {
    if (soft is DescriptorLimit.Soft && soft.descriptors < LOW_DESCRIPTOR_LIMIT) {
        watch.tell { facts.descriptorLimitLow(DescriptorLimits(soft, hard()), raise, LOW_DESCRIPTOR_LIMIT, at) }
    }
}
