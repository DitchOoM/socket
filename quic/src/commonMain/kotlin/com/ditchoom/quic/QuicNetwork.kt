package com.ditchoom.quic

import com.ditchoom.network.StandbyLink
import com.ditchoom.outcome.Value

/**
 * Whether a connection can change the network it runs on, and what only such a connection can do: [QuicConnection.network]. Only a client
 * moves a connection (RFC 9000, section 9), and only one that the library's own socket carries, so a server's connection, a client on a
 * socket or a link of the caller's, and one whose options forbid it answer [Stays], and have no call to change a standby link that would be
 * refused.
 *
 * ```kotlin skip="the connection and the UI are the app's own"
 * when (val network = connection.network) {
 *     is QuicNetwork.Moves -> network.changeStandbyLink(StandbyLink.KeepReady)
 *     is QuicNetwork.Stays -> ui.say("this connection stays on its network: ${network.why}")
 * }
 * ```
 *
 * What the handshake settled about moving ([QuicHandshakeFacts.migration]) is one of the reasons a connection stays; the others are what
 * this end is.
 */
sealed interface QuicNetwork {
    /**
     * The connection can change network, and with it the standby link it keeps beside the default one. Its [changeStandbyLink] exists
     * only here: a connection that stays has none to call. An engine makes it with [change], what a change of the standby link asks of
     * the connection; so does a fake connection in a test.
     */
    @Value
    class Moves(
        private val change: (StandbyLink) -> StandbyLinkChange,
    ) : QuicNetwork {
        /**
         * Changes the connection's [StandbyLink] while it runs: never suspends or blocks, and is safe from a main thread.
         * The connection takes the change up on its own thread; of several, the last asked wins. Any link but
         * [StandbyLink.KeepReady] releases the standby link and gives up a move onto it that is not carrying yet; a connection the standby link
         * carries stays on it until its way back to the default link validates. Answers at once, as [StandbyLinkChange] says.
         */
        fun changeStandbyLink(link: StandbyLink): StandbyLinkChange = change(link)

        override fun toString(): String = "Moves"
    }

    /** The connection stays on the network it began on, because [why]: it is a good connection, and waits on its socket when its network goes. */
    @Value
    class Stays(
        val why: QuicStaysBecause,
    ) : QuicNetwork
}

/**
 * Why a connection stays on the network it began on ([QuicNetwork.Stays]), in the order it is decided: what this end is, what it rides on,
 * what it chose, what its engine and the peer allow ([QuicMigration.CannotMove]), and what the device offers.
 */
sealed interface QuicStaysBecause {
    /** This end is a server: a server's address does not change during a connection (RFC 9000, section 9). */
    data object ServerSide : QuicStaysBecause

    /**
     * The connection rides a socket or a link that is the caller's (a lent UDP channel, a `DatagramLink` handed to the connect): the library
     * does not own it, so it cannot open another beside it, and its owner follows the network.
     */
    data object CallersSocket : QuicStaysBecause

    /** The config's network monitor cannot tell one network from another (`NetworkMonitor.AlwaysAvailable`): nothing reports a change to move for. */
    data object NoNetworkMonitor : QuicStaysBecause

    /** This device offers no network beside its default one to hold as a standby link. */
    data object NoStandbyLink : QuicStaysBecause
}
