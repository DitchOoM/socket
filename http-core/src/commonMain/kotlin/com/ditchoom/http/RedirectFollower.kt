@file:MustUseReturnValues

package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.after
import kotlin.concurrent.atomics.AtomicInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The content of a request a [RedirectHop] sends. */
@InternalHttpApi
public sealed interface RedirectContent {
    /** None. */
    public object None : RedirectContent

    /** [content], position to limit, sent from where it starts on every send: a redirect that needs it again sends it again. */
    public class Again(
        public val content: ReadBuffer,
    ) : RedirectContent

    /** Content that can be sent once (a stream): a redirect that needs it again is not followed. */
    public object Once : RedirectContent
}

/** One request as the follower hands it to a hop: [fields] carry no `Host`, the hop derives it from [url]. */
@InternalHttpApi
public class RedirectRequest(
    public val method: Method,
    public val url: Url,
    public val fields: Fields,
    public val content: RedirectContent,
)

/**
 * A response as a version's client hands it up: its [head] and its content, still to be read through what the version's reply adds. The
 * owner of a reply [close]s it exactly once when it is done, whatever happened. Extend [RedirectReplyBase] rather than implementing this.
 */
@InternalHttpApi
public interface RedirectReply : AutoCloseable {
    /** The final head. Valid until [close]. */
    public val head: ResponseHead

    /** The redirects that led to this reply; [RedirectChain.None] for a reply no redirect was followed to. */
    public val chain: RedirectChain

    /**
     * Reads and drops the content so the connection can be used again, as far as [bound] bytes; a longer content, or one that fails,
     * ends the stream instead (HTTP/2 and HTTP/3 reset it, HTTP/1.1 closes the connection). Returns when the stream is no longer the
     * connection's concern.
     */
    public suspend fun discardContent(bound: ByteCount)

    /** The follower's: this reply is the answer of a call that followed [chain], and the last request's [fields] are released with it. */
    public fun arrived(
        chain: RedirectChain,
        fields: RequestFields,
    )

    /** Gives back everything the reply holds. Safe to call twice. */
    override fun close()
}

/** The fields the follower built for a request: released with the reply that answered it. */
@InternalHttpApi
public sealed interface RequestFields {
    /** The caller's own fields: not the follower's to release. */
    public object Callers : RequestFields

    /** Fields the follower built from [list]. */
    public class Built internal constructor(
        internal val list: FieldList,
    ) : RequestFields
}

/** What every version's reply shares: the chain it was told, the request fields it releases, and a [close] that runs [releaseResponse] once. */
@InternalHttpApi
public abstract class RedirectReplyBase : RedirectReply {
    private val closed = AtomicInt(0)
    private var carried: RequestFields = RequestFields.Callers

    final override var chain: RedirectChain = RedirectChain.None
        private set

    final override fun arrived(
        chain: RedirectChain,
        fields: RequestFields,
    ) {
        this.chain = chain
        carried = fields
    }

    /** Gives back what the version's response holds. Called once. */
    protected abstract fun releaseResponse()

    final override fun close() {
        if (!closed.compareAndSet(0, 1)) return
        try {
            releaseResponse()
        } finally {
            val held = carried
            carried = RequestFields.Callers
            if (held is RequestFields.Built) held.list.release()
        }
    }
}

/** One connection (or pool of them) to one origin, of whichever version: a request in, a reply out. */
@InternalHttpApi
public fun interface RedirectHop {
    /** Sends [request]; the reply, or why there is none (a dial, an end, a refusal). */
    public suspend fun send(request: RedirectRequest): Outcome<RedirectReply, Failure>
}

/** Where a request for an origin goes: the hop to it (reused when there is one), or why there is none. */
@InternalHttpApi
public fun interface RedirectHops {
    public suspend fun hopTo(origin: Origin): Outcome<RedirectHop, Failure>
}

/**
 * Follows redirects on top of any version's client (RFC 9110 section 15.4): sends a request, and while the answer is a redirect it may
 * follow, discards that answer's content (so the connection is reusable), rewrites the request, and sends it to the place named, up to the
 * limit of [Redirects]. A call whose first answer is no redirect costs one status check and hands the hop's reply up untouched.
 *
 * Each redirect's reply is closed once, whatever the path: followed, answered, failed, or cancelled.
 */
@InternalHttpApi
@OptIn(ExperimentalSansIoApi::class)
public class RedirectFollower(
    private val hops: RedirectHops,
    private val buffers: BufferFactory,
    /** What a `Retry-After` is waited on: the transport config's clock. */
    private val clock: Clock,
    private val redirects: Redirects = Redirects.Default,
    /** Told the names of the fields that stayed behind when a redirect went to another origin; not called when none did. */
    private val withheld: (to: Origin, names: List<FieldName>) -> Unit = { _, _ -> },
) {
    /**
     * Sends [request] (for [fragment], the part of its URL reference after `#`, which redirects inherit) and follows what [policy] allows.
     * The reply is the caller's to close.
     */
    public suspend fun send(
        request: RedirectRequest,
        policy: Redirects = redirects,
        fragment: Fragment = Fragment.None,
    ): Outcome<RedirectReply, Failure> {
        val hop = hops.hopTo(request.url.origin).orReturn { return Outcome.failed(it) }
        val first = hop.send(request).orReturn { return Outcome.failed(it) }
        // Asked here too: a call that is no redirect takes no further frame.
        if (first.head.status.statusClass != StatusClass.Redirection) return Outcome.ok(first)
        return continueFrom(first, request, policy, fragment)
    }

    /** As [send], for a [request] whose [first] answer is already there: a client that sends the first hop its own way goes on here. */
    public suspend fun continueFrom(
        first: RedirectReply,
        request: RedirectRequest,
        policy: Redirects = redirects,
        fragment: Fragment = Fragment.None,
    ): Outcome<RedirectReply, Failure> {
        if (first.head.status.statusClass != StatusClass.Redirection) return Outcome.ok(first)
        return when (policy) {
            Redirects.Off -> {
                first.arrived(RedirectChain.Stopped(emptyList(), NotFollowed.TurnedOff), RequestFields.Callers)
                Outcome.ok(first)
            }
            is Redirects.Follow -> follow(first, request, policy, fragment)
        }
    }

    private suspend fun follow(
        first: RedirectReply,
        request: RedirectRequest,
        policy: Redirects.Follow,
        fragment: Fragment,
    ): Outcome<RedirectReply, Failure> {
        // What this call holds lives in one object, so the one `finally` gives back exactly what was not handed up or released.
        val holding = Holding(first)
        var current = request
        var inherited = fragment
        val done = ArrayList<Redirected>()
        val visited = ArrayList<RedirectRequest>()
        visited.add(request)
        try {
            while (true) {
                val held = holding.reply()
                val status = held.head.status
                if (status.statusClass != StatusClass.Redirection) {
                    val chain = if (done.isEmpty()) RedirectChain.None else RedirectChain.Followed(done)
                    return Outcome.ok(holding.handUp(chain))
                }
                val decided =
                    decide(
                        status,
                        current.method,
                        current.url,
                        inherited,
                        locationOf(held.head.fields),
                        repeatable(current.content),
                    )
                if (decided is Next.Stop) return Outcome.ok(holding.handUp(RedirectChain.Stopped(done, decided.why)))
                val next = decided as Next.Follow
                val hopMade = Redirected(status, current.url, next.to, next.fragment)
                if (done.size >= policy.maxHops) {
                    return Outcome.ok(holding.handUp(RedirectChain.Stopped(done, NotFollowed.LimitReached(policy.maxHops))))
                }
                for (seen in visited) {
                    if (seen.method == next.method && seen.url == next.to) {
                        return Outcome.ok(holding.handUp(RedirectChain.Stopped(done, NotFollowed.Loop)))
                    }
                }
                val wait = retryAfter(held.head.fields)
                if (wait > policy.retryAfterUpTo) {
                    return Outcome.ok(holding.handUp(RedirectChain.Stopped(done, NotFollowed.RetryAfterTooLong)))
                }
                done.add(hopMade)
                held.discardContent(DISCARD_BOUND)
                holding.closeReply()
                if (wait > Duration.ZERO) clock.sleepUntil(clock.now().after(wait))
                val fields = rebuilt(current.fields, next, policy.fieldsAcrossOrigins)
                holding.own(fields)
                inherited = next.fragment
                current =
                    RedirectRequest(
                        next.method,
                        next.to,
                        fields,
                        if (next.content == ContentAfter.SentAgain) current.content else RedirectContent.None,
                    )
                visited.add(current)
                val hop = hopOrFailure(next.to.origin)
                if (hop is Failure) return Outcome.failed(hop)
                val reply = replyOrFailure(hop as RedirectHop, current)
                if (reply is Failure) return Outcome.failed(reply)
                holding.take(reply as RedirectReply)
            }
        } finally {
            holding.giveBack()
        }
    }

    // The suspensions below are in functions of their own that answer `Any` (the value or the Failure): folding a suspend call's
    // value-class answer with a non-local return, in a function that goes on to a try or a loop, is mis-compiled when the call really
    // switches threads (Kotlin 2.4.21 and 2.5.0; CoreDefaultsCheck rule X).
    private suspend fun hopOrFailure(origin: Origin): Any = hops.hopTo(origin).fold({ it }, { it })

    private suspend fun replyOrFailure(
        hop: RedirectHop,
        request: RedirectRequest,
    ): Any = hop.send(request).fold({ it }, { it })

    private fun rebuilt(
        from: Fields,
        next: Next.Follow,
        named: Set<FieldName>,
    ): FieldList {
        val list = FieldList(buffers)
        val behind = ArrayList<FieldName>(0)
        try {
            for (i in 0 until from.size) {
                val name = from.name(i)
                when (fieldGoes(name.text, next.content, next.leaves, named)) {
                    FieldGoes.Along -> list.addBinary(name, from.value(i))
                    FieldGoes.Out -> Unit
                    FieldGoes.Withheld -> behind.add(name)
                }
            }
            if (behind.isNotEmpty()) withheld(next.to.origin, behind)
        } catch (e: Throwable) {
            list.release()
            throw e
        }
        return list
    }

    /** The `Retry-After` in seconds (RFC 9110 section 10.2.3), zero when there is none, a date (no wall clock here) or it is not a number. */
    private fun retryAfter(fields: Fields): Duration {
        var found = -1
        for (i in 0 until fields.size) {
            if (!fields.nameIs(i, FieldNames.RetryAfter)) continue
            if (found >= 0) return Duration.ZERO
            found = i
        }
        if (found < 0) return Duration.ZERO
        val text = fields.valueText(found).trim()
        if (text.isEmpty() || text.length > MAX_RETRY_AFTER_DIGITS || !text.all { it in '0'..'9' }) return Duration.ZERO
        return text.toLong().seconds
    }

    /** The one `Location`; none, or more than one (which one is meant?), is [Location.Absent]. */
    private fun locationOf(fields: Fields): Location {
        var found = -1
        for (i in 0 until fields.size) {
            if (!fields.nameIs(i, FieldNames.Location)) continue
            if (found >= 0) return Location.Absent
            found = i
        }
        return if (found < 0) Location.Absent else Location.Value(fields.valueText(found))
    }

    private fun repeatable(content: RedirectContent): Repeatable =
        when (content) {
            RedirectContent.None -> Repeatable.NoContent
            is RedirectContent.Again -> Repeatable.Again
            RedirectContent.Once -> Repeatable.Once
        }

    /** The reply and the request fields a followed call holds right now: what [giveBack] releases and [handUp] passes on. */
    private class Holding(
        first: RedirectReply,
    ) {
        private var held: HeldReply = HeldReply.Has(first)
        private var owned: HeldFields = HeldFields.Empty

        fun reply(): RedirectReply =
            when (val now = held) {
                is HeldReply.Has -> now.value
                HeldReply.Empty -> throw NoReplyHeld()
            }

        /** The reply held is the call's answer: told the way it went, with the fields of the last request, and no longer ours. */
        fun handUp(chain: RedirectChain): RedirectReply {
            val answer = reply()
            val fields = owned
            answer.arrived(chain, if (fields is HeldFields.Has) RequestFields.Built(fields.value) else RequestFields.Callers)
            held = HeldReply.Empty
            owned = HeldFields.Empty
            return answer
        }

        /** The reply held is done with: closed, and none is held. */
        fun closeReply() {
            val now = held
            held = HeldReply.Empty
            if (now is HeldReply.Has) now.value.close()
        }

        /** [fields] are the next request's: the last request's are released. */
        fun own(fields: FieldList) {
            val last = owned
            owned = HeldFields.Has(fields)
            if (last is HeldFields.Has) last.value.release()
        }

        fun take(next: RedirectReply) {
            held = HeldReply.Has(next)
        }

        fun giveBack() {
            closeReply()
            val last = owned
            owned = HeldFields.Empty
            if (last is HeldFields.Has) last.value.release()
        }
    }

    private class NoReplyHeld : IllegalStateException()

    private sealed interface HeldReply {
        object Empty : HeldReply

        class Has(
            val value: RedirectReply,
        ) : HeldReply
    }

    private sealed interface HeldFields {
        object Empty : HeldFields

        class Has(
            val value: FieldList,
        ) : HeldFields
    }

    private companion object {
        /** A redirect's body is a few lines of text: more than this is not worth reading to reuse a connection. */
        val DISCARD_BOUND: ByteCount = 16_384.bytes
        const val MAX_RETRY_AFTER_DIGITS = 9
    }
}
