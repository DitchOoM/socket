@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Edge case F8 (os-edge-case-catalogue 18): a host started without IPv6 (`ipv6.disable=1`, some containers) has no IPv6 sockets, and a
 * listener on every address must then be the IPv4 one, not a failure. On a host with both families the same test proves that the
 * listener on every address takes an IPv4 client, which a missing fallback would not break.
 */
class EveryAddressListenerTests {
    @Test
    fun aListenerOnEveryAddressTakesAnIpv4Client() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = TcpListener.bind(BindTo.Ephemeral, ServerTls.Plaintext).orReturn { fail("not bound on every address: $it") }
            try {
                val accepted = CompletableDeferred<Unit>()
                val serving = launch { server.serve { accepted.complete(Unit) } }
                try {
                    val client =
                        TcpConnection
                            .connect(
                                Dial("127.0.0.1", server.port.number),
                                ClientTls.Plaintext,
                            ).orReturn { fail("no connection: $it") }
                    try {
                        withTimeout(10.seconds) { accepted.await() }
                    } finally {
                        client.closeInBackground()
                    }
                } finally {
                    serving.cancel()
                }
            } finally {
                server.stopAccepting()
            }
        }
}
