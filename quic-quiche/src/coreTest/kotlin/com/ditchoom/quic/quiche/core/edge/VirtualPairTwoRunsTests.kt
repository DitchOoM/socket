package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class VirtualPairTwoRunsTests {
    /** On a connection with nothing to do, the outer run would go straight to its own limit. */
    @Test
    fun aRunInsideARunEndsAtItsOwnTime() =
        VirtualPair.with(
            QuicClientOptions.Default
                .withApplicationProtocols(
                    listOf(ApplicationProtocol("test")),
                ).withCertificateCheck(QuicCertificateCheck.Skipped),
        ) { pair ->
            pair.accept()
            pair.runFor(1.seconds)
            val from = pair.now()
            var innerEnded = 0L
            launch {
                pair.runFor(200.milliseconds)
                innerEnded = pair.now()
            }
            pair.runUntil(within = 10.seconds) { innerEnded != 0L }
            assertEquals(200.milliseconds.inWholeNanoseconds, innerEnded - from)
        }
}
