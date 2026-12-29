package com.ditchoom.network.internal

import com.ditchoom.network.NetworkKind

/**
 * What kind of network the interface [name] is, as the system tells it: a JVM on Linux reads `/sys/class/net/<name>/` as native Linux
 * does ([com.ditchoom.network.linuxLinkKindOf] is the one parser). A system that tells nothing (no such files, unreadable, not Linux,
 * Android, which asks its connectivity service instead) answers [NetworkKind.Other], which a choice of networks by kind reads as untold.
 */
internal expect fun interfaceKindOf(name: String): NetworkKind
