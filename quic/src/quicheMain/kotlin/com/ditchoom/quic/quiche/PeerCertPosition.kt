package com.ditchoom.quic.quiche

/**
 * Which of the peer's certificates a read takes: the leaf (`quiche_conn_peer_cert`), or
 * one position in the chain the peer sent (`quiche_conn_peer_cert_chain_at`), where 0 is the leaf.
 */
internal sealed interface PeerCertPosition {
    data object Leaf : PeerCertPosition

    data class InChain(
        val index: Int,
    ) : PeerCertPosition
}
