package com.ditchoom.http.client

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.SyntaxKind
import com.ditchoom.http.h1.H1Settings
import com.ditchoom.http.isHostValue
import com.ditchoom.outcome.EvidenceLimits
import com.ditchoom.transport.Deadline
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The origin's `host[:port]` as every request's Host field carries it (RFC 9110 §7.2).
 *
 * @throws InvalidSyntax when [text] is empty or not `uri-host [":" port]`.
 */
@ExperimentalHttpApi
@JvmInline
public value class Authority(
    public val text: String,
) {
    init {
        if (text.isEmpty() || !isHostValue(text.length) { text[it].code }) throw InvalidSyntax(SyntaxKind.FieldValue, 0)
    }

    override fun toString(): String = text
}

/** How long a connection may live: for ever, or retired once it is [Bounded.lifetime] old (DNS and load balancers move). */
@ExperimentalHttpApi
public sealed interface Lifetime {
    /** Kept while it works. */
    public object Unbounded : Lifetime {
        override fun toString(): String = "Lifetime.Unbounded"
    }

    /** Retired when idle once it is [lifetime] old, or after the exchange it carries then. */
    public class Bounded(
        public val lifetime: Duration,
    ) : Lifetime {
        init {
            if (!lifetime.isPositive()) throw PoolLimitOutOfRange(PoolSetting.Lifetime)
        }

        override fun toString(): String = "Lifetime.Bounded($lifetime)"
    }
}

/**
 * The HTTP/1.1 connections of one origin. At most [maxConnections] at once, each carrying one exchange at a time; a
 * call that finds them all busy waits its turn (first come, first served) for as long as [wait] allows, then fails
 * [com.ditchoom.outcome.Busy] ([HttpBusy.Connections]). A connection idle for [idleFor] is closed, and one the server said it keeps for less
 * (`Keep-Alive: timeout=N`) is retired a second before the server would close it, so a request is not sent into a
 * connection the server is closing. Built from [Default] with one `with…` per field.
 */
@ExperimentalHttpApi
public class PoolLimits private constructor(
    /** Connections per origin at once. */
    public val maxConnections: Int,
    /** How long an idle connection is kept. */
    public val idleFor: Duration,
    /** How long a connection may live. */
    public val lifetime: Lifetime,
    /** How long a call waits for a connection when all are busy. */
    public val wait: Deadline,
) {
    /** @throws PoolLimitOutOfRange when [count] is below 1. */
    public fun withMaxConnections(count: Int): PoolLimits {
        if (count < 1) throw PoolLimitOutOfRange(PoolSetting.MaxConnections)
        return PoolLimits(count, idleFor, lifetime, wait)
    }

    /** @throws PoolLimitOutOfRange when [time] is negative. */
    public fun withIdleFor(time: Duration): PoolLimits {
        if (time.isNegative()) throw PoolLimitOutOfRange(PoolSetting.IdleFor)
        return PoolLimits(maxConnections, time, lifetime, wait)
    }

    public fun withLifetime(lifetime: Lifetime): PoolLimits = PoolLimits(maxConnections, idleFor, lifetime, wait)

    public fun withWait(policy: Deadline): PoolLimits = PoolLimits(maxConnections, idleFor, lifetime, policy)

    override fun toString(): String = "PoolLimits(max=$maxConnections, idleFor=$idleFor, $lifetime, wait=$wait)"

    public companion object {
        /** 6 connections (the browsers' figure), idle for 55 s (under common 60–75 s server timeouts), 10 min old at most, waiting until closed. */
        public val Default: PoolLimits = PoolLimits(6, 55.seconds, Lifetime.Bounded(10.minutes), Deadline.UntilClosed)
    }
}

/** Which setting of a [PoolLimits] was refused. An open set: a later release may add one. */
@ExperimentalHttpApi
@JvmInline
public value class PoolSetting private constructor(
    public val id: Int,
) {
    override fun toString(): String =
        when (this) {
            MaxConnections -> "PoolSetting.MaxConnections"
            IdleFor -> "PoolSetting.IdleFor"
            Lifetime -> "PoolSetting.Lifetime"
            else -> "PoolSetting($id)"
        }

    public companion object {
        /** [PoolLimits.withMaxConnections]. */
        public val MaxConnections: PoolSetting = PoolSetting(0)

        /** [PoolLimits.withIdleFor]. */
        public val IdleFor: PoolSetting = PoolSetting(1)

        /** [Lifetime.Bounded]. */
        public val Lifetime: PoolSetting = PoolSetting(2)
    }
}

/** A `with…` of [PoolLimits] or a [Lifetime] was given a value outside the range of [setting]. */
@ExperimentalHttpApi
public class PoolLimitOutOfRange(
    public val setting: PoolSetting,
) : IllegalArgumentException() {
    override fun toString(): String = "PoolLimitOutOfRange($setting)"
}

/**
 * The federal settings of one [Http]: what every call through it shares. Built from [Default] with one `with…` per
 * field.
 */
@ExperimentalHttpApi
public class HttpSettings private constructor(
    /** The connections. */
    public val pool: PoolLimits,
    /** Each HTTP/1.1 connection's own settings (head bounds, 100-continue wait). */
    public val h1: H1Settings,
    /** The most content one response may carry into a decoded value. */
    public val maxContentBytes: ByteCount,
    /**
     * Where connections are pumped and where a call made on a main thread decodes. Never a main dispatcher. The default,
     * on the JVM and Android, is the library's pump threads (up to 4, started with the first connection, ended when
     * idle): each connection pinned to one, so its pump's hand-offs stay on that thread, and connections pinned to one
     * thread take turns on it. A main-thread call decodes on `Dispatchers.Default` then. Any other dispatcher pumps
     * each connection one task at a time on it; elsewhere the default is `Dispatchers.Default`.
     */
    public val dispatcher: CoroutineDispatcher,
    /** How much of an error body a failure keeps, and all of a client's failures not yet handled keep together. */
    public val evidence: EvidenceLimits,
) {
    public fun withPool(limits: PoolLimits): HttpSettings = HttpSettings(limits, h1, maxContentBytes, dispatcher, evidence)

    public fun withH1(settings: H1Settings): HttpSettings = HttpSettings(pool, settings, maxContentBytes, dispatcher, evidence)

    public fun withEvidence(limits: EvidenceLimits): HttpSettings = HttpSettings(pool, h1, maxContentBytes, dispatcher, limits)

    /** @throws ContentBoundOutOfRange when [bytes] is below 0 or above `Int.MAX_VALUE`. */
    public fun withMaxContentBytes(bytes: ByteCount): HttpSettings {
        if (bytes < ByteCount.ZERO || bytes > Int.MAX_VALUE.bytes) throw ContentBoundOutOfRange(bytes.inWholeBytes)
        return HttpSettings(pool, h1, bytes, dispatcher, evidence)
    }

    public fun withDispatcher(dispatcher: CoroutineDispatcher): HttpSettings = HttpSettings(pool, h1, maxContentBytes, dispatcher, evidence)

    override fun toString(): String = "HttpSettings($pool, $h1, maxContentBytes=$maxContentBytes)"

    public companion object {
        /**
         * [PoolLimits.Default], [H1Settings.Default], 8 MiB of content, the library's pump threads (see [dispatcher]),
         * 64 KiB of an error body and 1 MiB of them together.
         */
        public val Default: HttpSettings =
            HttpSettings(
                PoolLimits.Default,
                H1Settings.Default,
                (8L * 1024 * 1024).bytes,
                defaultPump(),
                EvidenceLimits.Default.withPerFailureBytes(64 * 1024).withTotalBytes(1024L * 1024),
            )
    }
}

/** [HttpSettings.withMaxContentBytes] was given [bytes]. */
@ExperimentalHttpApi
public class ContentBoundOutOfRange(
    public val bytes: Long,
) : IllegalArgumentException() {
    override fun toString(): String = "ContentBoundOutOfRange($bytes)"
}
