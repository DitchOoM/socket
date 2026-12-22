package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi
import kotlin.jvm.JvmInline

/** The three ECN codepoints a sender may set (RFC 3168). Closed. */
@InternalIoApi
enum class SendMark { NotEct, Ect0, Ect1 }

/** Whether a router on the way may cut one datagram (IPv4 DF bit; IPv6 routers never cut). Closed. */
@InternalIoApi
enum class SendFragmentation {
    /** The don't-fragment bit is set: a datagram larger than the path takes is refused or lost. */
    Forbidden,

    /** A router may cut it (SCTP resends a message that was cut for a larger route this way, RFC 9260 section 6.9). */
    Allowed,

    /** As the link itself was opened. What a datagram that asks nothing gets. */
    LinkDefault,
}

/** A DSCP codepoint, 0..63. */
@InternalIoApi
@JvmInline
value class Dscp(
    val codepoint: Int,
) {
    init {
        if (codepoint !in 0..DSCP_MAX) throw OutOfRange(RangedValue.Dscp, codepoint.toLong(), 0L..DSCP_MAX)
    }

    private companion object {
        const val DSCP_MAX = 63
    }
}

/**
 * What one datagram asks of the network besides its bytes. One `Long`, so a record costs no object: bits 0-1 the mark, 2-10 the hop
 * limit, 11-17 the DSCP, 18-19 fragmentation, 32-63 the interface. An unset field means the link's own default. A link that does not
 * honour a field ignores it; its [LinkInfo] says which it honours.
 */
@InternalIoApi
@JvmInline
value class SendOptions private constructor(
    internal val raw: Long,
) {
    fun mark(mark: SendMark): SendOptions = SendOptions((raw and MARK_MASK.inv()) or (mark.ordinal + 1).toLong())

    /** 1..255; unset means the link's default. */
    fun hopLimit(hops: Int): SendOptions {
        if (hops !in 1..HOPS_MAX) throw OutOfRange(RangedValue.HopLimit, hops.toLong(), 1L..HOPS_MAX)
        return SendOptions((raw and HOP_MASK.inv()) or (hops.toLong() shl HOP_SHIFT))
    }

    fun dscp(dscp: Dscp): SendOptions = SendOptions((raw and DSCP_MASK.inv()) or ((dscp.codepoint + 1).toLong() shl DSCP_SHIFT))

    fun fragmentation(mode: SendFragmentation): SendOptions =
        SendOptions(
            (raw and FRAG_MASK.inv()) or if (mode == SendFragmentation.LinkDefault) 0L else (mode.ordinal + 1).toLong() shl FRAG_SHIFT,
        )

    /** The interface it leaves by (multicast, link-local). */
    fun via(via: Via): SendOptions = SendOptions((raw and VIA_MASK.inv()) or ((via.raw.toLong() and INT_MASK) shl VIA_SHIFT))

    /** The mark: [SendMark.NotEct] unless one was set. */
    fun mark(): SendMark =
        when ((raw and MARK_MASK).toInt()) {
            2 -> SendMark.Ect0
            3 -> SendMark.Ect1
            else -> SendMark.NotEct
        }

    /** The hop limit, [HopLimit.Unknown] when unset (the link's default). */
    fun hopLimit(): HopLimit {
        val hops = ((raw and HOP_MASK) ushr HOP_SHIFT).toInt()
        return if (hops == 0) HopLimit.Unknown else HopLimit.of(hops)
    }

    /** The DSCP, 0 (best effort) when unset. */
    fun dscp(): Dscp = Dscp(maxOf(0, ((raw and DSCP_MASK) ushr DSCP_SHIFT).toInt() - 1))

    /** What was set, [SendFragmentation.LinkDefault] when nothing was. */
    fun fragmentation(): SendFragmentation =
        when (((raw and FRAG_MASK) ushr FRAG_SHIFT).toInt()) {
            1 -> SendFragmentation.Forbidden
            2 -> SendFragmentation.Allowed
            else -> SendFragmentation.LinkDefault
        }

    fun via(): Via = Via.fromRaw((raw ushr VIA_SHIFT).toInt())

    override fun toString(): String = "SendOptions(${mark()}, ${hopLimit()}, ${dscp()}, ${fragmentation()}, ${via()})"

    @InternalIoApi
    companion object {
        /** Nothing asked: the link's defaults. */
        val Plain: SendOptions = SendOptions(0L)

        internal fun fromRaw(raw: Long): SendOptions = SendOptions(raw)

        private const val HOPS_MAX = 255
        private const val MARK_MASK = 3L
        private const val HOP_SHIFT = 2
        private const val HOP_MASK = 0x1FFL shl HOP_SHIFT
        private const val DSCP_SHIFT = 11
        private const val DSCP_MASK = 0x7FL shl DSCP_SHIFT
        private const val FRAG_SHIFT = 18
        private const val FRAG_MASK = 3L shl FRAG_SHIFT
        private const val VIA_SHIFT = 32
        private const val VIA_MASK = 0xFFFFFFFFL shl VIA_SHIFT
        private const val INT_MASK = 0xFFFFFFFFL
    }
}
