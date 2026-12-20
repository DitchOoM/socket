package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.IdentityFile
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A server whose certificate chain or private key cannot be used is not bound: the serve is refused where the files are named,
 * with the path and why, and never listens to close every handshake with an internal error.
 */
class CoreServerIdentityTests {
    private val good = platformTlsConfig()

    private suspend fun refusal(tls: QuicTlsConfig): QuicRefusal {
        val serve =
            serveQuicOnCore(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), tls, QuicOptions.Default, memory = leakedMemory()) { }
        return assertIs<QuicServe.Refused>(serve, "a serve with an unusable identity is refused, not bound").refusal
    }

    @Test
    fun aMissingChainIsNamedByItsPath() =
        recordedBlocking {
            val missing = "/nonexistent-identity/chain.pem"
            assertEquals<QuicRefusal>(
                QuicRefusal.Identity.NotFound(IdentityFile.CertificateChain, missing),
                refusal(QuicTlsConfig.of(missing, good.privKeyPath)),
            )
        }

    @Test
    fun aMissingKeyIsNamedByItsPath() =
        recordedBlocking {
            val missing = "/nonexistent-identity/key.pem"
            assertEquals<QuicRefusal>(
                QuicRefusal.Identity.NotFound(IdentityFile.PrivateKey, missing),
                refusal(QuicTlsConfig.of(good.certChainPath, missing)),
            )
        }

    @Test
    fun aDirectoryInPlaceOfTheChainIsUnreadable() =
        recordedBlocking {
            val directory = good.certChainPath.substringBeforeLast('/', ".").ifEmpty { "/" }
            assertEquals<QuicRefusal>(
                QuicRefusal.Identity.Unreadable(IdentityFile.CertificateChain, directory),
                refusal(QuicTlsConfig.of(directory, good.privKeyPath)),
            )
        }

    @Test
    fun aKeyFileInPlaceOfTheChainIsNotPem() =
        recordedBlocking {
            assertEquals<QuicRefusal>(
                QuicRefusal.Identity.NotPem(IdentityFile.CertificateChain, good.privKeyPath),
                refusal(QuicTlsConfig.of(good.privKeyPath, good.privKeyPath)),
            )
        }

    @Test
    fun aChainFileInPlaceOfTheKeyIsNotPem() =
        recordedBlocking {
            assertEquals<QuicRefusal>(
                QuicRefusal.Identity.NotPem(IdentityFile.PrivateKey, good.certChainPath),
                refusal(QuicTlsConfig.of(good.certChainPath, good.certChainPath)),
            )
        }
}
