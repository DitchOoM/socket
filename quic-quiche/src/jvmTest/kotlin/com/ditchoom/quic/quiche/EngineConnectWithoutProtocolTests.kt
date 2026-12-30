@file:OptIn(InternalSocketApi::class, com.ditchoom.quic.InternalQuicApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.address.Dial
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** An engine connect whose options offer no application protocol is refused as such, not closed by quiche with InternalError. */
class EngineConnectWithoutProtocolTests {
    @Test
    fun noApplicationProtocolIsATypedRefusal() =
        recordedBlocking {
            val answer = Quiche.connect(Dial("127.0.0.1", 9), QuicClientOptions.Default, TransportConfig.Default, 2.seconds)
            assertEquals(QuicRefusal.Option.NoApplicationProtocol, assertIs<QuicConnect.Refused>(answer).refusal)
        }
}
