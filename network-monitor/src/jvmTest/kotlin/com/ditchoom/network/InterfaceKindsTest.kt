package com.ditchoom.network

import com.ditchoom.network.internal.interfaceKindIn
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** A JVM on Linux reads the kind of an interface from `/sys/class/net` as native Linux does; what it cannot read is untold. */
class InterfaceKindsTest {
    private fun sys(build: File.() -> Unit): File = Files.createTempDirectory("sys-class-net").toFile().also { it.build() }

    private fun File.iface(
        name: String,
        vararg entries: Pair<String, String?>,
    ) {
        val dir = File(this, name).also { it.mkdirs() }
        for ((entry, text) in entries) if (text == null) File(dir, entry).mkdirs() else File(dir, entry).writeText(text)
    }

    @Test
    fun theKernelsFactsGiveTheKind() {
        val root =
            sys {
                iface("wlan0", "wireless" to null, "type" to "1\n")
                iface("wlp3s0", "phy80211" to null, "type" to "1\n")
                iface("tun0", "tun_flags" to "0x1002\n", "type" to "65534\n")
                iface("wwan0", "type" to "1\n")
                iface("eth0", "type" to "1\n")
                iface("lo", "type" to "772\n")
            }
        try {
            assertEquals(NetworkKind.Wifi, interfaceKindIn(root, "wlan0"))
            assertEquals(NetworkKind.Wifi, interfaceKindIn(root, "wlp3s0"))
            assertEquals(NetworkKind.Vpn(), interfaceKindIn(root, "tun0"))
            assertEquals(NetworkKind.Cellular, interfaceKindIn(root, "wwan0"))
            assertEquals(NetworkKind.Ethernet, interfaceKindIn(root, "eth0"))
            assertEquals(NetworkKind.Other("lo"), interfaceKindIn(root, "lo"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun anInterfaceTheSystemTellsNothingOfIsUntold() {
        val root =
            sys {
                iface("eth9") // no type file
            }
        try {
            assertEquals(NetworkKind.Other("eth9"), interfaceKindIn(root, "eth9"), "a type that is not there")
            assertEquals(NetworkKind.Other("gone0"), interfaceKindIn(root, "gone0"), "an interface the system has no directory for")
            assertEquals(NetworkKind.Other("en0"), interfaceKindIn(File(root, "no-such-sys"), "en0"), "a system without /sys/class/net")
        } finally {
            root.deleteRecursively()
        }
    }
}
