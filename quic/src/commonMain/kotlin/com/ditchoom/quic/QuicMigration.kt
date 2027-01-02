package com.ditchoom.quic

/**
 * Whether a connection can move to another network, as its handshake settled it: [QuicHandshakeFacts.migration]. It is a fact and never a
 * connect failure: a connection that cannot move is a good connection, and it waits on the socket it has when its network goes.
 *
 * It says whether moving is *possible*, and why not when it is not. It does not say that something will start a move: that is
 * [ClientMigration.WhenPossible], and it needs a network monitor that can tell one network from another (`TransportConfig.withNetworkMonitor`).
 *
 * Only a client moves a connection (RFC 9000, section 9). On a server's side the same words are true of the client that connected:
 * [Possible] means the server lets it move and its engine can follow, and no case is made up for a server that moves.
 * The cases are in the order they are decided: what this side chose first, then what the engine can, then what the peer allows.
 */
sealed interface QuicMigration {
    /** Nothing stops a move: this side has not switched it off, its engine can do it, and the peer has not forbidden it. */
    data object Possible : QuicMigration

    /**
     * Moving is not possible on this connection, for one of the three reasons a handshake settles: this end chose [SwitchedOff], its engine is
     * [EngineCannot], or the peer [PeerForbids] it. It is also why a connection that cannot move answers [QuicNetwork.Stays], as one of
     * the [QuicStaysBecause] reasons.
     */
    sealed interface CannotMove :
        QuicMigration,
        QuicStaysBecause

    /**
     * The peer sent the transport parameter `disable_active_migration` (RFC 9000, section 18.2), so this connection stays on the address it
     * began with. On a client the peer is a server that chose [ServerMigration.Forbidden], or that sits behind a load balancer that routes by
     * address; on a server it is a client that will not move. The connection goes on and waits on its socket when its network goes.
     */
    data object PeerForbids : CannotMove

    /**
     * The engine cannot move a connection or follow a client that moved ([QuicEngine.migration] is [MigrationSupport.Unavailable]), for
     * example an engine with no path validation. The connection goes on and waits on its socket when its network goes.
     */
    data object EngineCannot : CannotMove

    /** This side chose it: a client with [ClientMigration.Never], a server with [ServerMigration.Forbidden]. */
    data object SwitchedOff : CannotMove
}

/**
 * Whether an engine can move a connection to another path and follow a peer that moved: read from [QuicEngine.migration], as
 * [com.ditchoom.quic.trust.PeerCertificateSupport] says whether it can mint a certificate. An engine that says [Unavailable] is still a
 * working engine: its connections read [QuicMigration.EngineCannot].
 */
sealed interface MigrationSupport {
    /** The engine validates a new path and moves the connection onto it. */
    data object Available : MigrationSupport

    /** The engine keeps a connection on the path it began with. */
    data object Unavailable : MigrationSupport
}

/** What this end chose about moving, before any handshake: a client's [ClientMigration] or a server's [ServerMigration] reduced to the one question. */
@InternalQuicApi
sealed interface OwnMigration {
    /** Moving is not switched off here. */
    data object Willing : OwnMigration

    /** Moving is switched off here ([ClientMigration.Never], [ServerMigration.Forbidden]). */
    data object SwitchedOff : OwnMigration
}

/** What the peer said of moving in its transport parameters: whether it sent `disable_active_migration`. */
@InternalQuicApi
sealed interface PeerMigration {
    /** The peer did not forbid it (it sent no `disable_active_migration`, or has not said yet: RFC 9000 allows it by default). */
    data object Allows : PeerMigration

    /** The peer sent `disable_active_migration`. */
    data object Forbids : PeerMigration
}

/** What [this] end chose about moving. */
@InternalQuicApi
fun QuicOptions.ownMigration(): OwnMigration =
    when (this) {
        is QuicClientOptions ->
            when (migration) {
                ClientMigration.WhenPossible -> OwnMigration.Willing
                ClientMigration.Never -> OwnMigration.SwitchedOff
            }
        is QuicServerOptions ->
            when (migration) {
                ServerMigration.Allowed -> OwnMigration.Willing
                ServerMigration.Forbidden -> OwnMigration.SwitchedOff
            }
    }

/**
 * The fact a handshake settles about moving, for an engine to put in [QuicHandshakeFacts]: what this end chose, what its engine declared,
 * what the peer said. Decided in that order, so the answer names the first thing the application could change.
 */
@InternalQuicApi
fun quicMigrationOf(
    own: OwnMigration,
    engine: MigrationSupport,
    peer: PeerMigration,
): QuicMigration =
    when (own) {
        OwnMigration.SwitchedOff -> QuicMigration.SwitchedOff
        OwnMigration.Willing ->
            when (engine) {
                MigrationSupport.Unavailable -> QuicMigration.EngineCannot
                MigrationSupport.Available ->
                    when (peer) {
                        PeerMigration.Forbids -> QuicMigration.PeerForbids
                        PeerMigration.Allows -> QuicMigration.Possible
                    }
            }
    }
