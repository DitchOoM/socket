package com.ditchoom.socket.quic

import kotlin.jvm.JvmInline

/** Which of our ids Retire Prior To would ask the peer for next (RFC 9000 §5.1.2). */
internal enum class LowestOwnId {
    /** quiche names none: no id at or above Retire Prior To, or its sequence is past what the facts carry. */
    Unknown,

    /** The id the active path receives on: asking for it would make the peer move the carrying path to another. */
    Carrying,

    /** An id a path the connection left holds, or one no path uses. */
    NotCarrying,
}

/** Whether quiche holds as many of our ids as it can track (`2 * limit - 1` while the peer owes retirements). */
internal enum class OwnIdRoom { Open, Full }

/**
 * Our source connection ids as quiche holds them, in one word read with [QuicheApi.connOwnIds]: the sequence the
 * active path receives on, the lowest id Retire Prior To asks for next, how many ids no path uses and no Retire Prior
 * To covers, and whether quiche can take another. Packed by the patched-in `quiche_conn_socket_own_ids`.
 */
@JvmInline
internal value class OwnIdFacts(
    val bits: Long,
) {
    /** Our ids no path uses and no Retire Prior To covers: what the peer can open a new path on. */
    val spares: Int
        get() = ((bits ushr SPARES_SHIFT) and SPARES_MASK).toInt()

    val room: OwnIdRoom
        get() = if (bits and FULL == 0L) OwnIdRoom.Open else OwnIdRoom.Full

    val lowest: LowestOwnId
        get() =
            when {
                bits and LOWEST_KNOWN == 0L -> LowestOwnId.Unknown
                bits and ACTIVE_KNOWN != 0L && (bits and SEQ_MASK) == ((bits ushr LOWEST_SHIFT) and SEQ_MASK) -> LowestOwnId.Carrying
                else -> LowestOwnId.NotCarrying
            }

    companion object {
        /** Nothing known: what a backend without the export answers. */
        val UNKNOWN = OwnIdFacts(0L)

        private const val SEQ_MASK = (1L shl 20) - 1
        private const val LOWEST_SHIFT = 20
        private const val SPARES_SHIFT = 40
        private const val SPARES_MASK = 0xFFFFL
        private const val ACTIVE_KNOWN = 1L shl 60
        private const val LOWEST_KNOWN = 1L shl 61
        private const val FULL = 1L shl 62
    }
}
