package com.ditchoom.quic

/**
 * Whether a client moves its connection to another network when its own goes (RFC 9000, section 9). Only a client moves: a
 * server's address does not change during a connection, except at the one move its `preferred_address` asks for (section 9.6).
 * A server has its own two words, [ServerMigration]. There is no call that moves a connection by hand.
 *
 * **Where** it may move is the config's choice (`withNetworks`): a connection moves only onto a network it may use.
 * What the connection did about moving is told by [QuicHandshakeFacts.migration].
 */
sealed interface ClientMigration {
    /**
     * Moves the connection to the new network when the network it is on goes or changes, and moving is possible. This is the default, because
     * surviving a network change is the reason to run QUIC over TCP. It is "when possible" because the client alone cannot promise it.
     *
     * The connection watches the config's network monitor (`TransportConfig.withNetworkMonitor`) for a change of network. Moving needs
     * three things besides the client's will: **the server has not forbidden it** (it sent `disable_active_migration`, RFC 9000, section 18.2),
     * **the engine can do it** ([QuicEngine.migration]), and **the monitor can tell one network from another**. [QuicHandshakeFacts.migration]
     * tells which of the first two held.
     *
     * When the network goes and moving is not possible, **the connection does not end because of it.** A report that the network
     * changed is a hint: the connection keeps the socket it has, probes it at once, and waits. If the old address still works, the peer
     * answers and nothing changed. If it does not, the idle timeout ends the connection as `Network.LocalAddressGone` ([IdleTimeout.Never]: it
     * waits until it is closed). Streams stay open meanwhile, writes fill their windows and then wait, and reads wait. A socket that fails
     * for good ends a connection that cannot move ([QuicMigration.PeerForbids], [QuicMigration.EngineCannot]) at once, because there is no way
     * to give it another one; a connection that can move gets another socket at once, again at growing intervals and at each network change,
     * and the observer is told [PathMoveStep.SocketLost].
     *
     * Where the monitor cannot identify the link ([com.ditchoom.network.NetworkMonitor.AlwaysAvailable]: the browser, Android without
     * the permission to read the network state) nothing reports a change, so a change of network starts no move; only the loss of the
     * socket does. [QuicMigration.Possible] still says that the connection *can* move there. Pass a monitor that can tell
     * (`TransportConfig.withNetworkMonitor`) if it has to follow the network.
     *
     * Takes **no damping parameter**, deliberately. A move runs until the new path has validated and the active path has switched (or
     * failed), so a second one cannot start while one is in flight, and the rate is bounded by path validation rather than by a guessed
     * constant. The monitor's `StateFlow` conflates meanwhile, so flaps are dropped and the next move goes to whichever link is current then.
     */
    data object WhenPossible : ClientMigration

    /**
     * The connection stays on the path it has: this client never starts a move, and nothing watches the network on the connection's behalf.
     * When the network goes the connection waits as [WhenPossible] does when moving is not possible.
     *
     * **On the wire** it sends nothing: the transport parameter `disable_active_migration` (RFC 9000, section 18.2) is not sent. That
     * parameter tells the receiver not to use a new local address, and a server never does (section 9: servers do not migrate; a server
     * moves only to its `preferred_address`, which the parameter does not forbid). So from a client it would forbid nothing, and a peer
     * that read it more strictly than the RFC would be hurt for no gain. [ServerMigration.Forbidden] sends it, because for a server it
     * is the one way to tell a client not to move.
     */
    data object Never : ClientMigration
}
