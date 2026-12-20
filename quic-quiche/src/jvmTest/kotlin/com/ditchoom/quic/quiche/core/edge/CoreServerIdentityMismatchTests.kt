package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A key that parses but is not the leaf certificate's key is named as such, with both paths. */
class CoreServerIdentityMismatchTests {
    @Test
    fun aKeyThatIsNotTheChainsKeyIsNamedAsAMismatch() =
        recordedBlocking {
            val chain = coreTlsConfig(TestCertificate.EcdsaP256)
            val other = coreTlsConfig(TestCertificate.Rsa2048)
            val serve =
                serveQuicOnCore(
                    BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                    QuicTlsConfig.of(chain.certChainPath, other.privKeyPath),
                    QuicOptions.Default,
                    memory = leakedMemory(),
                ) { }
            assertEquals<QuicRefusal>(
                QuicRefusal.Identity.KeyDoesNotMatch(chain.certChainPath, other.privKeyPath),
                assertIs<QuicServe.Refused>(serve).refusal,
            )
        }
}
