package com.ditchoom.quic

/**
 * Marks multipath QUIC (RFC 10069), which is an experiment: a name, a default or what a connection does with its paths may change in any
 * release.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "Multipath QUIC is an experiment and may change in any release.")
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
)
annotation class ExperimentalMultipathApi

/**
 * Whether a connection offers its peer to hold paths on several networks at once (RFC 10069), set with [QuicOptions.withMultipath]. It
 * comes about only if both ends offer it: with any other peer a connection has one path, and moves it, as without.
 *
 * Known limit: a trace of a connection whose ends both offer it cannot be replayed yet. The trace says so itself.
 */
@ExperimentalMultipathApi
sealed interface QuicMultipath {
    /** One path at a time. */
    data object Off : QuicMultipath

    /**
     * One path carries what the connection sends, and the one on the other network stays open beside it, so going there and back costs
     * no new question. Which networks there may be is [QuicClientOptions.standbyLink]'s to say; with
     * [KeepReady][com.ditchoom.network.StandbyLink.KeepReady] the second path is opened before it is needed. Beside the
     * packets that open it, nothing the application sends goes over the path that does not carry.
     *
     * The second path goes only where the connection may go: never on a network the app left out, and not beside a VPN unless the app
     * allowed that. When a VPN comes up, the path that carries goes on where it is, and an open one that does not carry is closed.
     *
     * A peer that allows no more paths once those it allowed at first are used up is still left for another network, as with one path.
     */
    data object OneSpare : QuicMultipath
}
