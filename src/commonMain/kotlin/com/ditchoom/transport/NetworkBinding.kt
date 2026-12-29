package com.ditchoom.transport

import com.ditchoom.address.InterfaceKind
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.EngineApi

/**
 * The name of a network a socket can be put on, in the words of the platform's call for it. A name puts no socket anywhere: that takes a
 * [NetworkBinding], which [BesideDefault.May] makes of it. `NetworkId.pin()` (in `transport.network`) makes one of a network's identity.
 */
@EngineApi
sealed interface NetworkPin {
    /** The interface the operating system numbers [index] (Linux `SO_BINDTODEVICE`, Darwin `IP_BOUND_IF`). */
    @EngineApi
    @Value
    class Interface(
        val index: Int,
    ) : NetworkPin

    /** Any interface of [kind] (Network.framework's required interface type). */
    @EngineApi
    @Value
    class Kind(
        val kind: InterfaceKind,
    ) : NetworkPin

    /** The Android network `Network.getNetworkHandle()` returned [value]. */
    @EngineApi
    @Value
    class Handle(
        val value: Long,
    ) : NetworkPin
}

/**
 * Which network a socket rides: the one the system routes it by, or one it is put on whatever the default is.
 *
 * A socket that is put on a network goes around a VPN if there is one, so [To] is made in one place only, which asks for the
 * protocol's or the app's word on that ([beside]). Make it as the socket is opened: a VPN may come up after it was made.
 *
 * A binding the platform cannot honour fails the socket's open, typed; it never falls back to the default route.
 */
@EngineApi
sealed interface NetworkBinding {
    /** No binding: the operating system's default route, in a VPN where that is one. */
    data object DefaultRoute : NetworkBinding

    /** On the network [pin] names. */
    @EngineApi
    @Value
    class To internal constructor(
        val pin: NetworkPin,
    ) : NetworkBinding
}
