package com.ditchoom.network

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpKind
import com.ditchoom.address.Zone
import com.ditchoom.address.kind
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Cross-platform invariants for [listNetworkInterfaces] — runs on every target (including Apple
 * via build-apple CI, which is the only validation the blind `appleNativeImpl` `getifaddrs` actual
 * gets). Host-independent: browser/Wasm return an empty list by design, so we assert the *shape* of
 * whatever is returned rather than requiring any particular interface to exist.
 */
class NetworkInterfaceEnumerationTest {
    @Test
    fun enumerationReturnsWellFormedEntries() =
        runTest {
            val interfaces = listNetworkInterfaces()
            for (nif in interfaces) {
                assertTrue(nif.name.isNotEmpty(), "every interface must have a name")
                // A link-local address names no host without its link, so an app can dial the one it finds here.
                for (address in nif.addresses) {
                    if (address is IpAddress.V6 && address.kind == IpKind.LinkLocal) {
                        assertNotEquals(Zone.None, address.zone, "$address of ${nif.name}")
                    }
                }
            }
        }

    @Test
    fun loopbackIsPresentAndSelfConsistentWhereInterfacesAreEnumerable() =
        runTest {
            val interfaces = listNetworkInterfaces()
            // On platforms that enumerate at all (everything but the browser/Wasm), the loopback interface
            // always exists — a good end-to-end signal the native scan actually parsed something.
            if (interfaces.isNotEmpty()) {
                val loopback = interfaces.firstOrNull { it.state == InterfaceState.Up.Loopback }
                assertTrue(loopback != null, "an enumerable host must expose a loopback interface")
                assertTrue(
                    loopback.addresses.any { it.kind == IpKind.Loopback },
                    "loopback must carry a loopback address, had: ${loopback.addresses}",
                )
            }
        }
}
