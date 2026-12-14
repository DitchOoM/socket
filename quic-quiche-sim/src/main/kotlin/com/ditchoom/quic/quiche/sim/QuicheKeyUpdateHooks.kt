package com.ditchoom.quic.quiche.sim

/**
 * What the simulation library lets a test do to RFC 9001 section 6 key updates: bring the AEAD limits within reach of a
 * test, and update a connection's keys whether or not section 6.1 allows one yet.
 */
interface QuicheKeyUpdateHooks {
    /**
     * Every connection of this process takes [confidentiality] and [integrity] as the packet counts of its
     * AEAD limits (RFC 9001 section 6.6) until [clearAeadLimits]. A key is replaced at half of [confidentiality].
     */
    fun setAeadLimits(
        confidentiality: Long,
        integrity: Long,
    )

    /** The limits of the AEAD in use apply again. */
    fun clearAeadLimits()

    /** Updates the keys of the connection at [conn] now, as a peer that updates twice before an acknowledgement does. */
    fun forceKeyUpdate(conn: Long): Boolean
}
