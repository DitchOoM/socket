@file:OptIn(InternalSocketApi::class, ExperimentalDatagramApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.UdpNotOpened
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** The name of an `openUdp` without a dial check: resolved by the config's own resolver, within its connect timeout, on virtual time. */
class UdpNameTests {
    private val config = TransportConfig.Default.leaked()

    /** Why the connect ended, and when on the virtual clock. The owner's own end hops to real threads, so only the connect is looked at. */
    private suspend fun TestScope.ended(resolution: NameResolution.Via): Pair<UdpNotOpened, Long> =
        connectionScope(config.withConnectTimeout(5.seconds).withNameResolution(resolution)) {
            // The hour is virtual and only names the hang.
            val outcome = withTimeoutOrNull(1.hours) { openUdp(Dial("peer.example", 9)) }
            val at = currentTime
            val failure = assertNotNull(outcome, "the connect waited for its name for an hour").fold({ error("connected") }, { it })
            assertIs<UdpNotOpened>(failure) to at
        }

    private fun unresolved(why: ResolveFailure) =
        NotOpened.NameNotFound.ResolveFailed(Dialed.Target(Dial("peer.example", 9)), Host("peer.example") as Host.Name, why)

    /** Whatever a socket could not be opened for, on the network an app chose, is answered: a bind raises nothing but a cancellation. */
    @Test
    fun aBindOnAChosenNetworkAnswersEveryFailure() {
        for (why in listOf(TransportFailure.Resource.NoSocket(), TransportFailure.Listen.AddressNotLocal())) {
            assertEquals(NotBound(BindTo.Ephemeral, why), config.notBoundOnNetwork(BindTo.Ephemeral, TransportException(why)))
        }
    }

    @Test
    fun aNameWithoutAnAnswerEndsTheConnectAtItsTimeout() =
        runTest {
            assertEquals(unresolved(ResolveFailure.TimedOut) to 5_000L, ended(NameResolution.Via { awaitCancellation() }))
        }

    @Test
    fun aNameWithoutAnAddressIsAFailureAndNoException() =
        runTest {
            val answer = NameResolution.Via { Resolution.Failed(it, ResolveFailure.Unexplained) }
            assertEquals(unresolved(ResolveFailure.Unexplained) to 0L, ended(answer))
        }

    @Test
    fun theConfigsResolverIsAsked() =
        runTest {
            val loopback = IpAddress("127.0.0.1")
            val own = config.withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(loopback)) })
            val peer =
                bindUdp(BindTo.loopback(LocalPort.Ephemeral)) {
                    openUdp(Dial("peer.example", localAddress.port), config = own) { peer }
                }.fold({ inner -> inner.fold({ it }, { error("not connected: $it") }) }, { error("not bound: $it") })
            assertEquals(loopback, peer.ip)
        }

    /** The platform's own resolver: whatever it raises for a name it has no address for, the answer is the failure a TCP connect gives. */
    @Test
    fun aNameThePlatformHasNoAddressForIsTheTypedFailure() =
        runTest {
            // RFC 6761 section 6.4: no resolver has an address for it, with a network or without one.
            val name =
                when (val none = assertIs<NotOpened.NameNotFound>(UdpSocket.resolve(Host("nosuch.invalid"), Port(443)).refusal())) {
                    is NotOpened.NameNotFound.NoAddress -> none.name
                    is NotOpened.NameNotFound.ResolveFailed -> none.name
                    else -> error("not a name that was not found: $none")
                }
            assertEquals(Host("nosuch.invalid"), name)
        }
}
