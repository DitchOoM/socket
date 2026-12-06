package com.ditchoom.sansio

import kotlin.jvm.JvmInline

/**
 * The bounds of one session. One value is given to a client (the federal limits); every machine limit, the ordered
 * ring's capacity and a carrier's bounds are derived from it. A local choice (one subscription, one body) narrows it
 * through [narrowedBy] and can never exceed it.
 *
 * Built from [Default] with one `with…` per field, each returning a new value.
 */
@ExperimentalSansIoApi
@MustUseReturnValues
public class Limits private constructor(
    /** One inbound unit: an MQTT packet, a WebSocket message, an HTTP body when it is bounded. */
    public val maxMessageBytes: Long,
    /** Kept slices not yet released, per session. */
    public val maxHeldBytes: Long,
    /** Units handed up and not yet finished: the ordered ring's capacity. */
    public val maxHeldMessages: Int,
    /** Caller operations begun and not settled. */
    public val maxInFlightOps: Int,
    /** Sealed bodies waiting for room. */
    public val maxQueuedSendBytes: Long,
    /** What happens to what user code has not taken, past a local bound. */
    public val overflow: Overflow,
) {
    /** @throws LimitOutOfRange when [bytes] is less than one. */
    public fun withMaxMessageBytes(bytes: Long): Limits =
        Limits(positive(Limit.MessageBytes, bytes), maxHeldBytes, maxHeldMessages, maxInFlightOps, maxQueuedSendBytes, overflow)

    /** @throws LimitOutOfRange when [bytes] is less than one. */
    public fun withMaxHeldBytes(bytes: Long): Limits =
        Limits(maxMessageBytes, positive(Limit.HeldBytes, bytes), maxHeldMessages, maxInFlightOps, maxQueuedSendBytes, overflow)

    /** @throws LimitOutOfRange when [messages] is outside `1..`[OrderedRing.MAX_CAPACITY]. */
    public fun withMaxHeldMessages(messages: Int): Limits {
        if (messages !in 1..OrderedRing.MAX_CAPACITY) throw LimitOutOfRange(Limit.HeldMessages, messages.toLong())
        return Limits(maxMessageBytes, maxHeldBytes, messages, maxInFlightOps, maxQueuedSendBytes, overflow)
    }

    /** @throws LimitOutOfRange when [ops] is less than one. */
    public fun withMaxInFlightOps(ops: Int): Limits =
        Limits(
            maxMessageBytes,
            maxHeldBytes,
            maxHeldMessages,
            positive(Limit.InFlightOps, ops.toLong()).toInt(),
            maxQueuedSendBytes,
            overflow,
        )

    /** @throws LimitOutOfRange when [bytes] is less than one. */
    public fun withMaxQueuedSendBytes(bytes: Long): Limits =
        Limits(maxMessageBytes, maxHeldBytes, maxHeldMessages, maxInFlightOps, positive(Limit.QueuedSendBytes, bytes), overflow)

    public fun withOverflow(overflow: Overflow): Limits =
        Limits(maxMessageBytes, maxHeldBytes, maxHeldMessages, maxInFlightOps, maxQueuedSendBytes, overflow)

    /**
     * A local choice against these (federal) limits: [within] gets [local] when no bound of it is larger than this one's,
     * otherwise [exceeds] gets the first bound, in field order, that asked for too much. Build [local] from these limits
     * (`federal.withMaxHeldMessages(16)`), so the bounds it does not choose are equal, not larger.
     */
    public inline fun <R> narrowedBy(
        local: Limits,
        within: (Limits) -> R,
        exceeds: (LimitExceeded) -> R,
    ): R {
        val which = firstExceeded(local)
        return if (which == Limit.None) within(local) else exceeds(LimitExceeded(which, local.bound(which), bound(which)))
    }

    /** The first bound of [local] larger than this one's, or [Limit.None]. */
    @PublishedApi
    internal fun firstExceeded(local: Limits): Limit =
        when {
            local.maxMessageBytes > maxMessageBytes -> Limit.MessageBytes
            local.maxHeldBytes > maxHeldBytes -> Limit.HeldBytes
            local.maxHeldMessages > maxHeldMessages -> Limit.HeldMessages
            local.maxInFlightOps > maxInFlightOps -> Limit.InFlightOps
            local.maxQueuedSendBytes > maxQueuedSendBytes -> Limit.QueuedSendBytes
            else -> Limit.None
        }

    /** The value of [which]. */
    @PublishedApi
    internal fun bound(which: Limit): Long =
        when (which) {
            Limit.MessageBytes -> maxMessageBytes
            Limit.HeldBytes -> maxHeldBytes
            Limit.HeldMessages -> maxHeldMessages.toLong()
            Limit.InFlightOps -> maxInFlightOps.toLong()
            else -> maxQueuedSendBytes
        }

    override fun toString(): String =
        "Limits(maxMessageBytes=$maxMessageBytes, maxHeldBytes=$maxHeldBytes, maxHeldMessages=$maxHeldMessages, " +
            "maxInFlightOps=$maxInFlightOps, maxQueuedSendBytes=$maxQueuedSendBytes, overflow=$overflow)"

    public companion object {
        /** 16 MiB per message, 64 MiB held, 1 024 held messages, 1 024 operations in flight, 16 MiB queued to send, [Overflow.Fail]. */
        public val Default: Limits =
            Limits(
                maxMessageBytes = 16L shl 20,
                maxHeldBytes = 64L shl 20,
                maxHeldMessages = 1_024,
                maxInFlightOps = 1_024,
                maxQueuedSendBytes = 16L shl 20,
                overflow = Overflow.Fail,
            )

        private fun positive(
            which: Limit,
            value: Long,
        ): Long {
            if (value < 1) throw LimitOutOfRange(which, value)
            return value
        }
    }
}

/**
 * One bound of [Limits]. An open set: a later release may add bounds. Ids 0…0xFFFF belong to sans-io; a protocol's own
 * bounds (MQTT's store bound, say) carry its prefix in the upper half.
 */
@ExperimentalSansIoApi
@JvmInline
public value class Limit(
    public val id: Int,
) {
    override fun toString(): String =
        when (this) {
            MessageBytes -> "MessageBytes"
            HeldBytes -> "HeldBytes"
            HeldMessages -> "HeldMessages"
            InFlightOps -> "InFlightOps"
            QueuedSendBytes -> "QueuedSendBytes"
            else -> "Limit($id)"
        }

    public companion object {
        public val MessageBytes: Limit = Limit(1)
        public val HeldBytes: Limit = Limit(2)
        public val HeldMessages: Limit = Limit(3)
        public val InFlightOps: Limit = Limit(4)
        public val QueuedSendBytes: Limit = Limit(5)

        /** No bound: what [Limits.firstExceeded] answers when every bound is within. */
        @PublishedApi internal val None: Limit = Limit(0)
    }
}

/** A local choice asked [asked] for the bound [which], where the federal limits allow [allowed]. */
@ExperimentalSansIoApi
public class LimitExceeded(
    public val which: Limit,
    public val asked: Long,
    public val allowed: Long,
) : Failure.Rejected {
    override val kind: FailureKind get() = FailureKind.LimitExceeded

    override fun toString(): String = "LimitExceeded($which, asked=$asked, allowed=$allowed)"
}

/** A `with…` of [Limits] was given [asked] for [which], outside that bound's range. */
@ExperimentalSansIoApi
public class LimitOutOfRange(
    public val which: Limit,
    public val asked: Long,
) : IllegalArgumentException()

/**
 * What happens to what user code has not taken, past a local bound. An open set. [DropOldest] and [DropLatest] are
 * reported in-band as a gap count; [Fail] ends that subscription typed; [Store] leaves the message in the session store
 * (MQTT QoS 1/2 only). Ids 0…0xFFFF belong to sans-io.
 */
@ExperimentalSansIoApi
@JvmInline
public value class Overflow(
    public val id: Int,
) {
    override fun toString(): String =
        when (this) {
            DropOldest -> "DropOldest"
            DropLatest -> "DropLatest"
            Fail -> "Fail"
            Store -> "Store"
            else -> "Overflow($id)"
        }

    public companion object {
        public val DropOldest: Overflow = Overflow(0)
        public val DropLatest: Overflow = Overflow(1)
        public val Fail: Overflow = Overflow(2)
        public val Store: Overflow = Overflow(3)
    }
}
