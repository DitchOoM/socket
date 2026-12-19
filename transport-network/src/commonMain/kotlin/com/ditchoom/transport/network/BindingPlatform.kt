package com.ditchoom.transport.network

import com.ditchoom.transport.InternalSocketApi

/** How this platform pins a socket to a network, which decides what a network identity converts to. */
@InternalSocketApi
enum class BindingPlatform {
    /** By `Network.getNetworkHandle()`: a link's handle is that token. */
    Android,

    /** By interface index, or by required interface type. */
    Apple,

    /** By interface index. */
    Posix,

    /** Pins no socket. */
    None,
}

/** The platform this code runs on. */
@InternalSocketApi
expect val bindingPlatform: BindingPlatform
