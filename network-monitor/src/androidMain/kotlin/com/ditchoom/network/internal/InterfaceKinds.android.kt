package com.ditchoom.network.internal

import com.ditchoom.network.NetworkKind

/** Android asks its connectivity service for the kind of a network; its interface names are no source of it. */
internal actual fun interfaceKindOf(name: String): NetworkKind = NetworkKind.Other(name)
