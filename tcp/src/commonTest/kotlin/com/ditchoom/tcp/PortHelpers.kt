@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.fail

/**
 * A port a live listener holds is never bound again, however each bind names its address: [firstHost] binds an ephemeral
 * port, and [secondHost] must then be refused that exact port while the first listener is still open. Closing the first and
 * rebinding its number would race every other process's outgoing connections for it.
 */
internal suspend fun assertSecondBindRefused(
    firstHost: String?,
    secondHost: String?,
) {
    val first = TcpListener.bind(bindAt(firstHost, LocalPort.Ephemeral), ServerTls.Plaintext).orReturn { fail("not bound: $it") }
    try {
        var ran = false
        val why =
            bindTcp(
                bindAt(secondHost, LocalPort.At(first.port)),
                ServerTls.Plaintext,
            ) { ran = true }.fold({ fail("bound twice") }, { it })
        assertFalse(ran)
        assertEquals(LocalPort.At(first.port), assertIs<NotBound.PortTaken.AddressInUse>(why).at.port)
    } finally {
        first.stopAccepting()
    }
}

/** Every address when [host] is null, otherwise that one. */
private fun bindAt(
    host: String?,
    port: LocalPort,
): BindTo = if (host == null) BindTo.anyAddress(port) else BindTo.at(IpAddress(host), port)
