package com.ditchoom.quic.quiche

/**
 * Result of a `quiche_conn_probe_path` call.
 *
 * Probing a new path **consumes a spare destination connection ID**: quiche's `create_path_on_client`
 * links `lowest_available_dcid_seq()` to the path it creates, so `available_dcids()` drops by one and
 * stays down until the path's id is retired. A path that fails validation keeps its id, and is not
 * evictable (`Path::unused()` requires `active_dcid_seq.is_none()`): each path the driver stops using
 * must have its id retired, or a handful park migration for the rest of the connection with
 * `NoSpareConnectionId`. The driver retires it by the path, not by [Probed.dcidSeq]: a peer's Retire
 * Prior To moves a path onto another id quiche never reports (interop run 47571001464, msquic).
 *
 * Each [QuicheApi] implementation decodes its platform-specific format into this hierarchy, so the
 * caller never deals with raw packed values.
 */
internal sealed interface ProbeOutcome {
    /**
     * quiche armed a PATH_CHALLENGE on the path; [dcidSeq] is the destination CID sequence number it
     * linked to that path for now. A peer's Retire Prior To can move the path onto another, so the driver
     * retires the path's id by the path (`quiche_conn_retire_path_dcid`) the moment it stops being used —
     * whether it validates, fails, or is abandoned on the RFC 9000 §8.2.4 timer.
     */
    data class Probed(
        val dcidSeq: Long,
    ) : ProbeOutcome

    /**
     * quiche refused (`quiche_conn_probe_path` < 0). [code] is the raw quiche error.
     *
     * No CID is owed here: every failure inside `create_path_on_client` returns before
     * `link_dcid_to_path_id`, so a rejected probe consumes nothing.
     *
     * [QUICHE_ERR_INVALID_STATE] is the exception: quiche answers it for a 4-tuple that already names
     * a path with no destination CID. The driver keeps every such 4-tuple's local port bound until
     * quiche evicts the path, so a fresh socket cannot name one.
     */
    data class Rejected(
        val code: Int,
    ) : ProbeOutcome
}

/**
 * `QUICHE_ERR_INVALID_STATE` (quiche.h). Out of `quiche_conn_probe_path` it means the 4-tuple already
 * names a path whose destination connection id is gone — **not** an exhausted pool.
 */
internal const val QUICHE_ERR_INVALID_STATE = -6

/** `QUICHE_ERR_OUT_OF_IDENTIFIERS` (quiche.h): no spare connection id to bind to a new path. */
internal const val QUICHE_ERR_OUT_OF_IDENTIFIERS = -18
