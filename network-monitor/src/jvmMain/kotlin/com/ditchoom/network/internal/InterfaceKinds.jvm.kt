package com.ditchoom.network.internal

import com.ditchoom.network.NetworkKind
import com.ditchoom.network.arphrdTypeOf
import com.ditchoom.network.linuxLinkKindOf
import java.io.File

internal actual fun interfaceKindOf(name: String): NetworkKind = interfaceKindIn(File("/sys/class/net"), name)

/**
 * The kind of [name] from the directory [sysClassNet] holds for it (`/sys/class/net`, or a copy of its layout in a test), read with
 * `java.io.File`. A directory that is not there, or a `type` file that cannot be read, is a fact not told: [NetworkKind.Other].
 */
internal fun interfaceKindIn(
    sysClassNet: File,
    name: String,
): NetworkKind {
    val base = File(sysClassNet, name)
    return try {
        if (!base.isDirectory) {
            NetworkKind.Other(name)
        } else {
            linuxLinkKindOf(
                iface = name,
                hasWireless = File(base, "wireless").exists() || File(base, "phy80211").exists(),
                hasTunFlags = File(base, "tun_flags").exists(),
                arphrdType = arphrdTypeOf(runCatching { File(base, "type").readText() }.getOrDefault("")),
            )
        }
    } catch (_: SecurityException) {
        NetworkKind.Other(name)
    }
}
