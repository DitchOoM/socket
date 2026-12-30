package com.ditchoom.network

import com.ditchoom.network.internal.blockingWork
import kotlinx.coroutines.withContext

/**
 * The names of those of [among] that carry traffic of this host alone: a bridge of containers or virtual machines (`docker0`), the end of a
 * container's cable on this side (`veth…`). The kernel calls them Ethernet, and an address of theirs reaches nothing else, so a choice by kind
 * must not find a network in one that is not the default. Linux tells by what an interface is made of ([leadsOffThisHost]); elsewhere none is told.
 */
@InternalNetworkApi
suspend fun switchesOfThisHost(among: List<NetworkInterfaceInfo>): Set<String> =
    withContext(blockingWork) {
        among.filter { it.kind == NetworkKind.Ethernet && !leadsOffThisHost(it.name, ::interfaceEntries) }.map { it.name }.toSet()
    }

/** The names in `/sys/class/net/<iface>/`; none where the system has no such directory or does not show it. */
internal expect fun interfaceEntries(iface: String): List<String>

/**
 * Whether [iface] is a device (`device`), or is made of one that is, through bridges, bonds and VLANs (each part is a `lower_<name>` entry):
 * `br0` over `eth0` leads to the network `eth0` is on. An interface of which [entries] tells nothing is not told to be this host's alone.
 */
internal fun leadsOffThisHost(
    iface: String,
    entries: (String) -> List<String>,
    layers: Int = MOST_LAYERS,
): Boolean {
    val here = entries(iface)
    return here.isEmpty() ||
        layers == 0 ||
        "device" in here ||
        here.any { it.startsWith(LOWER) && leadsOffThisHost(it.removePrefix(LOWER), entries, layers - 1) }
}

private const val LOWER = "lower_"

/** The kernel stacks interfaces eight deep at most (`MAX_NEST_DEV`). */
private const val MOST_LAYERS = 8
