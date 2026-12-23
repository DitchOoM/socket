@file:OptIn(InternalSocketApi::class, InternalIoApi::class, ExperimentalDatagramApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpKind
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.LinkDialRefused
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.DialAnswer
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.DialRefusal
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** [DialCheck] on `connectUdp`, over this platform's own sockets. */
class DialCheckUdpTests {
    private val config = TransportConfig.Default.withBufferFactory(BufferFactory.deterministic()).leaked()
    private val loopback = IpAddress("127.0.0.1")
    private val refused = IpAddress("192.0.2.1")

    /**
     * The check runs on a real worker, so the wait for it has to be real too: on `runTest`'s own dispatcher the connect timeout would pass
     * in virtual time before the worker got to it.
     */
    private fun onRealTime(block: suspend CoroutineScope.() -> Unit) = runTest { withContext(Dispatchers.Default, block) }

    private fun failureOf(outcome: Outcome<*>): Failure = outcome.fold({ error("connected") }, { it })

    private fun notAllowed(failure: Failure): TransportFailure.Connect.NotAllowed =
        assertIs<TransportFailure.Connect.NotAllowed>(assertIs<Unreachable>(failure).why)

    @Test
    fun aLiteralIsRefusedAndTheObserverIsTold() =
        onRealTime {
            val told = CompletableDeferred<LinkDialRefused>()
            val checked =
                config
                    .withDialCheck(DialCheck.PublicAddressesOnly)
                    .observe(DatagramLayer.Info, Observer { if (it is LinkDialRefused) told.complete(it) })
            val failure = notAllowed(failureOf(connectUdp(Dial("127.0.0.1", 9), config = checked) { }))
            assertEquals(DialRefusal.NotPublic(IpKind.Loopback), failure.why)
            assertEquals(failure, assertIs<Unreachable>(told.await().why).why)
        }

    @Test
    fun aNameWhoseFirstAddressIsRefusedConnectsToTheNext() =
        onRealTime {
            val asked = MutableStateFlow(emptyList<IpAddress>())
            val checked =
                config
                    .withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(refused, loopback)) })
                    .withDialCheck { dial ->
                        asked.update { it + dial.address.ip }
                        if (dial.address.ip == loopback) DialAnswer.Allow else DialAnswer.Refuse(DialRefusal.Stated("no"))
                    }
            val done =
                bindUdp(BindTo.loopback(LocalPort.Ephemeral)) {
                    connectUdp(Dial("peer.example", localAddress.port), config = checked) { peer }
                }
            val peer = done.fold({ inner -> inner.fold({ it }, { error("not connected: $it") }) }, { error("not bound: $it") })
            assertEquals(loopback, peer.ip)
            assertEquals(listOf(refused, loopback), asked.value)
        }

    @Test
    fun everyAddressRefusedIsNotAllowedAndNoSuchNameIsUnknown() =
        onRealTime {
            val checked = config.withDialCheck(DialCheck.PublicAddressesOnly)
            val both = checked.withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(refused, loopback)) })
            assertEquals(loopback, notAllowed(failureOf(connectUdp(Dial("peer.example", 9), config = both) { })).dialed.address.ip)
            val none = checked.withNameResolution(NameResolution.Via { Resolution.NoAddress(it) })
            val unknown = assertIs<Unreachable>(failureOf(connectUdp(Dial("peer.example", 9), config = none) { })).why
            assertIs<TransportFailure.UnknownHost.NoAddress>(unknown)
        }
}
