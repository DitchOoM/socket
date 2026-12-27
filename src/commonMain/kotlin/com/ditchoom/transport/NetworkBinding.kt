package com.ditchoom.transport

import com.ditchoom.sansio.EngineApi

/**
 * Which network a socket rides, whatever the operating system's default route is at the moment. One type for every
 * platform; what a platform needs to honour it is in the leaf:
 * - [Interface]: an interface by its operating-system index (Linux `SO_BINDTODEVICE`, Darwin `IP_BOUND_IF`, a required
 *   Network.framework interface).
 * - [Kind]: any interface of a kind (Network.framework's required interface type).
 * - [Handle]: an Android network by its `Network.getNetworkHandle()`.
 *
 * A binding the platform cannot honour fails the socket's open, typed; it never falls back to the default route. A
 * binding is a value: it is made from a network identity by `NetworkId.binding()` (in `transport.network`), and held
 * for as long as the socket should stay on that network.
 */
@EngineApi
sealed interface NetworkBinding {
    /** No binding: the operating system's default route. */
    data object DefaultRoute : NetworkBinding

    /** The interface the operating system numbers [index]. */
    class Interface(
        val index: Int,
    ) : NetworkBinding {
        override fun equals(other: Any?): Boolean = other is Interface && index == other.index

        override fun hashCode(): Int = index

        override fun toString(): String = "NetworkBinding.Interface($index)"
    }

    /** Any interface of [kind]. */
    class Kind(
        val kind: InterfaceKind,
    ) : NetworkBinding {
        override fun equals(other: Any?): Boolean = other is Kind && kind == other.kind

        override fun hashCode(): Int = kind.hashCode()

        override fun toString(): String = "NetworkBinding.Kind($kind)"
    }

    /** The Android network `Network.getNetworkHandle()` returned [value]. */
    class Handle(
        val value: Long,
    ) : NetworkBinding {
        override fun equals(other: Any?): Boolean = other is Handle && value == other.value

        override fun hashCode(): Int = value.hashCode()

        override fun toString(): String = "NetworkBinding.Handle($value)"
    }
}

/** The kinds of interface a [NetworkBinding.Kind] names. */
@EngineApi
enum class InterfaceKind { Wifi, Cellular, Wired }
