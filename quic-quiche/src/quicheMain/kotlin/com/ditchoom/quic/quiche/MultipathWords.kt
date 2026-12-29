package com.ditchoom.quic.quiche

import com.ditchoom.quic.quiche.core.udp.NativeBytes
import kotlin.jvm.JvmInline

/*
 * What crosses the binding for multipath (RFC 10069). Every type here is one number, so no call allocates: quiche keeps what is known of
 * a path, and these only say it.
 */

/** The id of a path (RFC 10069 section 1.1): the same at both ends, counted from the handshake's 0, never used for a second path. */
@JvmInline
internal value class MultipathId(
    val value: Int,
) {
    companion object {
        /** The path of the handshake. */
        val First = MultipathId(0)
    }
}

/** What a call answers that yields a number: the number, from 0 up, or quiche's error code, which is negative. */
@JvmInline
internal value class QuicheNumber(
    val raw: Long,
) {
    inline fun <R> fold(
        number: (Long) -> R,
        refused: (code: Int) -> R,
    ): R = if (raw >= 0L) number(raw) else refused(raw.toInt())
}

/** What opening a path answers: its id, or quiche's error code. */
@JvmInline
internal value class PathOpening(
    val raw: Long,
) {
    inline fun <R> fold(
        opened: (MultipathId) -> R,
        refused: (code: Int) -> R,
    ): R = if (raw >= 0L) opened(MultipathId(raw.toInt())) else refused(raw.toInt())
}

/** The largest path id both ends allow now, or that they did not agree on multipath. */
@JvmInline
internal value class PathIdLimit(
    val raw: Long,
) {
    inline fun <R> fold(
        agreed: (largest: MultipathId) -> R,
        without: () -> R,
    ): R = if (raw >= 0L) agreed(MultipathId(raw.toInt())) else without()

    companion object {
        /** The connection has one path at a time, as RFC 9000 has it. */
        val Without = PathIdLimit(-1L)
    }
}

/** Which path carries what has no path of its own. */
@JvmInline
internal value class CarryOrder private constructor(
    val raw: Long,
) {
    companion object {
        /** quiche's own rule chooses: proven, answering, no backup, the shortest round trip. */
        val Rule = CarryOrder(-1L)

        /** [path], also while it is silent, until it ends. */
        fun on(path: MultipathId): CarryOrder = CarryOrder(path.value.toLong())
    }
}

/** Where the data of one stream is sent: a kind and, for two of them, a path. */
@JvmInline
internal value class StreamPlace private constructor(
    val raw: Long,
) {
    val kind: Int get() = (raw ushr KIND_SHIFT).toInt()

    val path: MultipathId get() = MultipathId(raw.toInt())

    companion object {
        private const val KIND_SHIFT = 32
        private const val PREFER = 1L
        private const val ONLY = 2L
        private const val BOTH = 3L

        /** On the path that carries. */
        val Carrying = StreamPlace(0L)

        /** On the path that carries, and a copy on the next best: for little data that is urgent. */
        val Both = StreamPlace(BOTH shl KIND_SHIFT)

        /** On [path] while it answers, else on the one that carries. */
        fun prefer(path: MultipathId) = StreamPlace((PREFER shl KIND_SHIFT) or path.value.toLong())

        /** On [path] and no other: without it the data waits. */
        fun only(path: MultipathId) = StreamPlace((ONLY shl KIND_SHIFT) or path.value.toLong())
    }
}

/** Whether quiche may write packets for a path: not while the path's socket is full. */
internal enum class PathWrites { Go, Held }

/** What this end asks its peer to use a path for (RFC 10069 section 3.3). */
internal enum class PathWish {
    /** As any other. */
    Available,

    /** Only without another. */
    Backup,
}

/** The bytes [QuicheApi.connPaths] writes for one path: four numbers of 8 bytes in native order. */
internal const val PATH_ROW_BYTES = 32

/** What quiche holds of an open path besides its id, one bit each, as `quiche_conn_paths` packs them. */
@JvmInline
internal value class PathFlags(
    val bits: Long,
) {
    /** The peer answered there. */
    val proven: Boolean get() = bits and 1L != 0L

    /** What has no path of its own is sent there. */
    val carries: Boolean get() = bits and 2L != 0L

    /** Two probe timeouts in a row passed there, and nothing was acknowledged since. */
    val silent: Boolean get() = bits and 4L != 0L

    /** Either end asked for it to be used only without another. */
    val backup: Boolean get() = bits and 8L != 0L
}

/** The rows [QuicheApi.connPaths] wrote into [bytes], read by index: nothing is copied or kept. */
@JvmInline
internal value class PathRows(
    private val bytes: NativeBytes,
) {
    fun id(row: Int): MultipathId = MultipathId(bytes.longAt(row * PATH_ROW_BYTES).toInt())

    fun flags(row: Int): PathFlags = PathFlags(bytes.longAt(row * PATH_ROW_BYTES + FLAGS))

    /** The smoothed round trip, or what it is taken for until it is measured. */
    fun roundTripNanos(row: Int): Long = bytes.longAt(row * PATH_ROW_BYTES + ROUND_TRIP)

    /** The largest datagram quiche sends there. */
    fun largestDatagram(row: Int): Int = bytes.longAt(row * PATH_ROW_BYTES + LARGEST).toInt()

    private companion object {
        const val FLAGS = 8
        const val ROUND_TRIP = 16
        const val LARGEST = 24
    }
}
