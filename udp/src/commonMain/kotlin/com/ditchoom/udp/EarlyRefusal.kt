package com.ditchoom.udp

/**
 * What a connected link does when its peer's host answers a datagram with "port unreachable". The answer is a hint: the guarantee that a
 * dead peer is noticed is the timeout of whatever sits above the link, which every engine meets the same way. A hint only lets the layer
 * above give up earlier, so a platform that keeps it to itself loses nothing but that head start.
 */
internal sealed interface EarlyRefusal {
    /** The socket reports the error: a send after it is refused as [com.ditchoom.io.datagram.DatagramRefusal.PeerRefusal.Unreachable.Port]. */
    data object OnALaterSend : EarlyRefusal

    /**
     * The platform raises the error only on a read of the socket (Windows' JDK channel): every send is taken, and the read that meets
     * the error carries nothing, so no send of the link ever says it.
     */
    data object OnARead : EarlyRefusal

    /** The platform keeps the error until its connection ends: every datagram is taken and a read has nothing. */
    data object NotGiven : EarlyRefusal
}

/** A link that says whether it gives the early refusal; each engine's link states it, nothing is inferred from its type. */
internal interface StatesEarlyRefusal {
    val earlyRefusal: EarlyRefusal
}
