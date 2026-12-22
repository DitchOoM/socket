@file:OptIn(InternalSocketApi::class, ExperimentalDatagramApi::class, com.ditchoom.quic.InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Dial
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.AttemptHint
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/**
 * An attempt of an address race that dials a closed UDP port hears the network's port-unreachable as the race's hint
 * ([AttemptHint]): the race starts its next address on it (that is [com.ditchoom.transport.ConnectRaceTests], under virtual time).
 * Here the engine's side: the hint arrives while the handshake is still going, and the handshake is not ended by it. The wait for the
 * hint is bounded only so a failure is a failure and not a hang; no assertion is about how long it took.
 */
class ClosedPortHintReachesTheRaceTests {
    @Test
    fun aConnectToAClosedPortTellsItsRaceThePortIsUnreachable() =
        recordedBlocking {
            val closed = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val hurried = CompletableDeferred<Unit>()
            val heard =
                withContext(AttemptHint(hurried)) {
                    val dialling =
                        launch { Quiche.connect(Dial("127.0.0.1", closed), coreTestOptions, TransportConfig.Default, 60.seconds) }
                    try {
                        withTimeoutOrNull(HANG_GUARD) { hurried.await() }
                    } finally {
                        dialling.cancel()
                    }
                }
            assertNotNull(heard, "the closed port's ICMP answer never reached the attempt's hint")
        }

    private companion object {
        val HANG_GUARD = 30.seconds
    }
}
