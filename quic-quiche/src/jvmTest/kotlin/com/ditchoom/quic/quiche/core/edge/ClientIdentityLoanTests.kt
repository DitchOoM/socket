package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicClientIdentity
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicRefusedException
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.SocketMemoryFailed
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ClientTrust
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** Force both orders of cancellation and importing a client's private key without relying on thread scheduling. */
class ClientIdentityLoanTests {
    @Test
    fun aRefusedKeyCopyReturnsTheChainAndReportsAnOpeningFailure() =
        recordedBlocking {
            val site = FreeCountingFactory.Site.Core
            val memory = FreeCountingFactory(leakedMemory(), setOf(site), FreeCountingFactory.Refusal.At(site, nth = 2))
            val client = QuicClientIdentity.Presents(coreTlsConfig().identity)
            assertFailsWith<SocketMemoryFailed> { ClientIdentityLoan.of(client, memory) }
            assertEquals(1, memory.edgeBuffers().size)
            assertEquals(emptyList(), memory.notFreedOnce())
        }

    @Test
    fun aBackendThatCanOnlyRequestACertificateRefusesRequiredMode() =
        recordedBlocking<Unit> {
            val tls = coreTlsConfig()
            val anchors = ClientTrust.Anchors(assertIs<TlsIdentity.Pem>(tls.identity).chain)
            val api = StubQuicheApi()
            val options = coreTestOptions.forServer()
            val refused =
                assertFailsWith<QuicRefusedException> {
                    configureServer(
                        api,
                        api.configNew(1),
                        tls.withClientAuth(ClientAuth.Required(anchors)),
                        options,
                        leakedMemory(),
                        serverHandshakeRule(options),
                    )
                }
            assertIs<QuicRefusal.Option.ClientAuth.RequiredNotEnforced>(refused.refusal)
        }

    @Test
    fun aLateSetupCannotReadTheCallersKey() =
        recordedBlocking<Unit> {
            val memory = leakedMemory()
            val client = QuicClientIdentity.Presents(coreTlsConfig().identity)
            val loan = assertIs<ClientIdentityLoan.Presenting>(ClientIdentityLoan.of(client, memory))
            val api = StubQuicheApi()
            loan.finish()
            assertFailsWith<QuicRefusedException> { loan.install(api, api.configNew(1), memory) }
        }

    @Test
    fun cancellationDuringImportLeavesWipingToTheLaneEvenOnFailure() =
        recordedBlocking {
            var wipes = 0
            val loan = ClientIdentityLoan.Presenting(coreTlsConfig().identity) { wipes++ }
            val api =
                object : QuicheApi by StubQuicheApi() {
                    override fun configUsePemIdentity(
                        config: QuicheConfig,
                        chainAddr: Long,
                        chainLen: Int,
                        keyAddr: Long,
                        keyLen: Int,
                    ): Int {
                        loan.finish()
                        assertEquals(0, wipes, "the native import still holds the key")
                        return 1
                    }
                }
            assertFailsWith<QuicRefusedException> { loan.install(api, api.configNew(1), leakedMemory()) }
            loan.finish()
            assertEquals(1, wipes)
        }
}
