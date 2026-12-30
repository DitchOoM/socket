package com.ditchoom.transport.network

import com.ditchoom.address.Host
import com.ditchoom.transport.NetworkLookup
import com.ditchoom.transport.NetworkResolver
import com.ditchoom.transport.Resolution
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/** Every connection on one network asks one resolver, which is what holds the threads of all of them to one limit. */
class LookupsOfNetworksTests {
    private val lookups = LookupsOfNetworks()
    private var made = 0

    private fun on(handle: Long): NetworkLookup =
        lookups.on(handle) {
            made++
            NetworkLookup.On(
                object : NetworkResolver {
                    override suspend fun resolve(name: Host.Name): Resolution = error("nobody asks")
                },
            )
        }

    @Test
    fun connectionsOnOneNetworkShareItsLookupAndTwoNetworksDoNot() {
        val wifi = on(1)
        val mobile = on(2)
        assertNotSame(wifi, mobile)
        repeat(3) {
            assertSame(wifi, on(1))
            assertSame(mobile, on(2))
        }
        assertEquals(2, made)
    }

    @Test
    fun aNetworkNobodyAsksForAnyMoreIsLetGo() {
        val first = on(1)
        for (handle in 2L..5L) on(handle)
        assertNotSame(first, on(1))
        assertEquals(6, made)
    }
}
