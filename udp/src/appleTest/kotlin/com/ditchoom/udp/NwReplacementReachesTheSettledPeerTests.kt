@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.udp.nw.nw_udp_cancel
import com.ditchoom.udp.nw.nw_udp_create
import com.ditchoom.udp.nw.nw_udp_create_from
import com.ditchoom.udp.nw.nw_udp_create_in_place_of
import com.ditchoom.udp.nw.nw_udp_set_state_handler
import com.ditchoom.udp.nw.nw_udp_start
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Network.nw_connection_copy_endpoint
import platform.Network.nw_connection_copy_parameters
import platform.Network.nw_endpoint_copy_address_string
import platform.Network.nw_endpoint_get_type
import platform.Network.nw_endpoint_type_address
import platform.Network.nw_endpoint_type_host
import platform.Network.nw_parameters_copy_local_endpoint
import platform.posix.free
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A connection made by name is replaced by one that reaches the address the first settled on. Asking the name
 * again may answer with another address while the peer, which heard the first, answers from that one.
 */
class NwReplacementReachesTheSettledPeerTests {
    @Test
    fun aReplacementOfAConnectionMadeByNameReachesTheAddressItSettledOn() =
        runBlocking {
            val first = nw_udp_create("localhost", "9") ?: error("no connection was made")
            val ready = CompletableDeferred<Unit>()
            nw_udp_set_state_handler(first) { code, _, _, _, _, _, _ -> if (code == STATE_READY) ready.complete(Unit) }
            nw_udp_start(first)
            try {
                withTimeout(10.seconds) { ready.await() }
                assertEquals(
                    nw_endpoint_type_host,
                    nw_endpoint_get_type(nw_connection_copy_endpoint(first)),
                    "the first one is made by name",
                )
                val replacement = nw_udp_create_in_place_of(first, keep_port = false) ?: error("no replacement was made")
                assertEquals(
                    nw_endpoint_type_address,
                    nw_endpoint_get_type(nw_connection_copy_endpoint(replacement)),
                    "the replacement names the address, not the name",
                )
                nw_udp_cancel(replacement)
            } finally {
                nw_udp_cancel(first)
            }
        }

    /** A connection asked to leave from one address is replaced by one that leaves from it too, on its port or on any. */
    @Test
    fun aReplacementLeavesFromTheAddressTheFirstWasAskedToLeaveFrom() =
        runBlocking {
            val first = nw_udp_create_from("fe80::1%lo0", "::1", "9", false, 0) ?: error("no connection was made")
            val ready = CompletableDeferred<Unit>()
            nw_udp_set_state_handler(first) { code, _, _, _, _, _, _ -> if (code == STATE_READY) ready.complete(Unit) }
            nw_udp_start(first)
            try {
                withTimeout(10.seconds) { ready.await() }
                for (keepPort in listOf(true, false)) {
                    val replacement = nw_udp_create_in_place_of(first, keepPort) ?: error("no replacement was made")
                    val from = nw_parameters_copy_local_endpoint(nw_connection_copy_parameters(replacement))
                    val shown = nw_endpoint_copy_address_string(from) ?: error("the replacement names no address")
                    assertEquals("fe80::1%lo0", shown.toKString(), "its port kept: $keepPort")
                    free(shown)
                    nw_udp_cancel(replacement)
                }
            } finally {
                nw_udp_cancel(first)
            }
        }

    private companion object {
        /** `nw_connection_state_ready`. */
        const val STATE_READY = 3
    }
}
