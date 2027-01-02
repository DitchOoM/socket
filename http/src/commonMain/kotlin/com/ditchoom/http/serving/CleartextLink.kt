@file:OptIn(
    EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.http.serving

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h2.Http2ClientPreface
import com.ditchoom.http.server.ServedConnection
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.read
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.after
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** Which HTTP version a connection in clear text is served as. */
internal class CleartextVersions(
    val http1: () -> ServingCore<*>,
    val http2: () -> ServingCore<*>,
)

/**
 * A connection in clear text: nothing but its first bytes says which version its client speaks. A client that knows the server speaks HTTP/2 begins
 * with the preface (RFC 9113 section 3.3), and the first byte that is not the preface's makes it HTTP/1.1, so no HTTP/1.1 client waits to be told
 * from one. The bytes are looked at and stay the connection's: the version's own code reads them.
 *
 * It has its place on its owner from the start, and keeps it as the connection of its version: an owner's end finds it whichever it is.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class CleartextLink(
    private val connection: TcpConnection,
    private val clock: Clock,
    /** How long the client may send nothing at all. */
    private val silence: Deadline,
    /** How long the preface may take from its first byte to its last. */
    private val slowness: Deadline,
    private val versions: CleartextVersions,
    override val onThrow: OnThrow,
) : ServedLink,
    Owned {
    private sealed interface Standing {
        /** Its version is not known. */
        object Undecided : Standing

        /** It was told to go before anybody knew: it carries no request. */
        object Leaving : Standing

        class Decided(
            val core: ServingCore<*>,
        ) : Standing
    }

    /** What the first bytes, or their absence, make of it. */
    private sealed interface Start {
        object Http1 : Start

        object Http2 : Start

        class Nothing(
            val why: Failure,
        ) : Start
    }

    private val name = LinkNames.next("http")
    private val standing = AtomicReference<Standing>(Standing.Undecided)
    private val told = CompletableDeferred<Unit>()

    override val at: Where.Link
        get() =
            when (val now = standing.load()) {
                is Standing.Decided -> now.core.at
                Standing.Undecided, Standing.Leaving -> name
            }

    override suspend fun serveOn(owner: ConnectionScope): Outcome<ServedConnection, Failure> {
        val place = owner.admit(this) ?: return Outcome.failed(owner.refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
        val start =
            try {
                start()
            } catch (thrown: Throwable) {
                owner.leave(place)
                throw thrown
            }
        val decided =
            when (start) {
                Start.Http1 -> decided(versions.http1())
                Start.Http2 -> decided(versions.http2())
                is Start.Nothing -> Outcome.failed(start.why)
            }
        return decided.fold(
            { core -> Outcome.ok(core.serveAt(owner, place)) },
            { why ->
                owner.leave(place)
                Outcome.failed(why)
            },
        )
    }

    /** It is [core]'s from now on, unless it was told to go meanwhile. */
    private fun decided(core: ServingCore<*>): Outcome<ServingCore<*>, Failure> =
        if (standing.compareAndSet(Standing.Undecided, Standing.Decided(core))) Outcome.ok(core) else Outcome.failed(toldToGo)

    /** Looks at the first bytes until they say it, or until it is told to go. */
    private suspend fun start(): Start =
        coroutineScope {
            val looking = async(start = CoroutineStart.UNDISPATCHED) { firstBytes() }
            val start =
                select {
                    looking.onAwait { it }
                    told.onAwait { Start.Nothing(toldToGo) }
                }
            looking.cancel()
            start
        }

    private suspend fun firstBytes(): Start {
        var seen = 0
        var until = limitOf(silence)
        while (true) {
            val before = seen
            val answer = connection.read(until.left(), atLeast = before + 1) { look(before) }
            answer.fold(
                { seen = it },
                // A client that is gone is told apart by the code that reads its connection to the end, HTTP/1.1's.
                { why -> return if (why is DeadlinePassed) Start.Nothing(why) else Start.Http1 },
            )
            if (seen < 0) return Start.Http1
            if (seen == Http2ClientPreface.length) return Start.Http2
            if (before == 0) until = limitOf(slowness)
        }
    }

    /**
     * Looks at what is there, from [known] on. A block that uses nothing says it wants more bytes than it was lent, and the next read waits for them;
     * this one has seen enough and leaves them for a reader that has not, as a block that threw does.
     */
    private fun Lent.look(known: Int): Int = like(known).also { connection.scopedReads.blockThrew() }

    /** How many of the preface's bytes are here, of which the first [known] were seen before, or [OTHER] when one of them is not the preface's. */
    private fun Lent.like(known: Int): Int {
        val here = minOf(remaining, Http2ClientPreface.length)
        // per-byte: 24 bytes of a connection, each looked at once
        for (i in known until here) if (this[i].toInt() != Http2ClientPreface[i].code) return OTHER
        return here
    }

    private sealed interface Limit {
        object None : Limit

        class At(
            val time: Nanos,
        ) : Limit
    }

    private fun limitOf(wait: Deadline): Limit =
        when (wait) {
            Deadline.UntilClosed -> Limit.None
            is Deadline.Within -> Limit.At(clock.now().after(wait.duration))
        }

    private fun Limit.left(): Deadline =
        when (this) {
            Limit.None -> Deadline.UntilClosed
            is Limit.At -> Deadline.Within((time.raw - clock.now().raw).nanoseconds.coerceAtLeast(Duration.ZERO))
        }

    // ── ending ───────────────────────────────────────────────────────────────────────────────────────────────────────

    override fun sayGoodbye() = ending { it.sayGoodbye() }

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): ShutdownReport {
        ending { return it.endGracefully(by, within) }
        // May it say Confirmed? Yes: no inner link was left to end, so this holds nothing that could be missing.
        return ShutdownReport.Clean.Confirmed
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): ShutdownReport {
        ending { return it.endImmediately(by, why) }
        return ShutdownReport.Clean.Confirmed
    }

    /** [decided] ends the connection of its version. One that has none yet owes nobody an answer: its server closes it. */
    private inline fun ending(decided: (ServingCore<*>) -> Unit) {
        while (true) {
            when (val now = standing.load()) {
                is Standing.Decided -> return decided(now.core)
                Standing.Leaving -> return
                Standing.Undecided ->
                    if (standing.compareAndSet(now, Standing.Leaving)) {
                        told.complete(Unit).let { }
                        return
                    }
            }
        }
    }

    override fun toString(): String = "CleartextLink($at)"

    private companion object {
        const val OTHER = -1

        val toldToGo: Failure = ScopeEnded(ScopeEnd.ShutdownCalled)
    }
}
