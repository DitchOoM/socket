package com.ditchoom.quic

/**
 * Whether a server lets its clients move to another network (RFC 9000, section 9). A server never moves its own connection: only
 * clients migrate, and a server's address does not change except at its `preferred_address`. A client has its own two words,
 * [ClientMigration].
 */
sealed interface ServerMigration {
    /**
     * A client may move its connection to another address, and the server follows it after path validation. This is the default.
     * Nothing is sent: `disable_active_migration` is absent.
     */
    data object Allowed : ServerMigration

    /**
     * A client must not move. The server sends the transport parameter `disable_active_migration` (RFC 9000, section 18.2), which tells
     * the client not to use a new local address on this connection. Use it behind a load balancer that routes by address and port alone
     * (section 5.2.3), where a connection that arrives from another address would reach the wrong server.
     *
     * A client that obeys keeps waiting on the socket it has when its network goes ([QuicMigration.PeerForbids] on its side).
     */
    data object Forbidden : ServerMigration
}
