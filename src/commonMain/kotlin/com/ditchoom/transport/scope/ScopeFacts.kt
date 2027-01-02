@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put
import kotlin.time.Duration

/** What a connection owner tells the observer of its config ([TransportConfig.observe] with [Scopes]). */
sealed interface ScopeObserved : Observed

/** The layer of an owner's facts, on the owner's own name (`scope#3`): when it began to end and what its end left. */
object Scopes : Layer<ScopeObserved>("Scopes", { it is ScopeObserved })

/** The owner began to end, [by] the reason it says, [how]; [open] things were on it. Told once. */
@Value
class ScopeShutdownAsked internal constructor(
    override val at: Where,
    val how: Shutdown,
    val by: ScopeEnd,
    val open: Int,
) : Fact(),
    ScopeObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("how", Shown(how.toString()))
        out.put("by", Shown(by.name))
        out.put("open", open)
    }
}

/** The owner's end has waited [after] and some connection has still not ended: nothing is interrupted. Told once, at [Level.Warning]. */
@Value
class ScopeStillEnding internal constructor(
    override val at: Where,
    val after: Duration,
) : Fact(),
    ScopeObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("after", after)
    }
}

/** The owner ended after [took]; [unfinished] connections ended with something missing, and [unseen] could not say. Told once. */
@Value
class ScopeShutdownEnded internal constructor(
    override val at: Where,
    val unfinished: Int,
    val unseen: Int,
    val took: Duration,
) : Fact(),
    ScopeObserved {
    override val level: Level get() = if (unfinished == 0) Level.Info else Level.Warning

    override fun write(out: FactWriter) {
        out.put("unfinished", unfinished)
        out.put("unseen", unseen)
        out.put("took", took)
    }
}

/**
 * One thing an owner's end left undelivered, in its own transport's typed account ([Unfinished.describe]): its item, why it was
 * left, and each count and per-stream or per-request split its protocol keeps. Told once per [unfinished], with the owner's end
 * or when the connection ended alone, so a report that is [ShutdownReport.Incomplete] explains itself from one run.
 */
@Value
class ScopeUnfinishedTold internal constructor(
    override val at: Where,
    val unfinished: Unfinished,
) : Fact(),
    ScopeObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("item", Shown(unfinished.at.toString()))
        out.put("why", Shown(unfinished.why.toString()))
        unfinished.describe(out)
    }
}

/**
 * One held [item] of an owner's end was taken: its end finished and its slot is free. [why] is what cut it short (the graceful
 * limit, an overtaking immediate shutdown, a throw...), or null when it ended in time with nothing left; [unfinished] and [unseen]
 * count what it left. Told once per item: the progress of a drain or a shutdown.
 */
@Value
class ScopeItemEnded internal constructor(
    override val at: Where,
    val item: Where.Link,
    val unfinished: Int,
    val unseen: Int,
    val why: UnfinishedWhy?,
) : Fact(),
    ScopeObserved {
    override val level: Level get() = if (why == null && unseen == 0) Level.Info else Level.Warning

    override fun write(out: FactWriter) {
        out.put("item", Shown(item.toString()))
        out.put("unfinished", unfinished)
        out.put("unseen", unseen)
        out.put("why", Shown(why?.toString() ?: "InTime"))
    }
}

/**
 * The `onDrain` of the connection [item] threw [cause]. The throw changes nothing about the connection's end: its graceful goodbye
 * follows whatever the owner's [OnThrow] says (a drain asks for a graceful end, and `onDrain` is only the app's "please move").
 * Told once per connection, before its [ScopeItemEnded].
 */
@Value
class ScopeDrainThrew internal constructor(
    override val at: Where,
    val item: Where.Link,
    val cause: Throwable,
) : Fact(),
    ScopeObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("item", Shown(item.toString()))
        out.put("cause", cause)
    }
}

/**
 * A server stopped accepting or ended, and nobody had ever called its `serve` (or a QUIC listener's `accept`): the clients that came were left
 * waiting and none was answered. The usual reason is a bind block without `serve { }`. [at] is the listener under it (`tcp-server#3`,
 * `quic-server#3`, an HTTP server's too), [port] what it was bound to. Told once.
 */
@Value
class ServerNeverServed internal constructor(
    override val at: Where,
    val port: Int,
) : Fact(),
    ScopeObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("port", port)
    }
}

/**
 * What an open gave back (a connection no interceptor answered, a stream, a response, a session) threw [cause] while it was released. The
 * caller's answer was given before, and nothing else changes: the throw is this fact and reaches no uncaught handler. Told by the owner of the
 * release, named [at] (`releases#3`).
 */
@Value
class ScopeReleaseThrew internal constructor(
    override val at: Where,
    val cause: Throwable,
) : Fact(),
    ScopeObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("cause", cause)
    }
}
