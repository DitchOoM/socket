package com.ditchoom.address

/**
 * Whether a connection may use a network beside the VPN while the device has one: mobile data for a connection that stopped answering, or the
 * Wi-Fi below the VPN. [AllowedNetworks] says which networks a connection may use; this says whether one of them may be used around the VPN.
 *
 * It is asked only where a socket is put on a network of our choice. A socket the system routes is in the VPN when the system says so.
 *
 * Every protocol has a default of its own, and an app's choice in its config stands above it. QUIC never goes around a VPN by itself.
 */
public sealed interface AroundVpn {
    /** What the connection sends stays in the VPN while there is one. A network that may be a VPN, for all the system says, counts as one. */
    public data object Never : AroundVpn

    /**
     * A socket may be put on a network beside the VPN. The peer, and whoever watches that network, then sees the device's own address there.
     * A VPN that blocks what goes around it still does.
     */
    public data object Allowed : AroundVpn
}
