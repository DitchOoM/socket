package com.ditchoom.transport

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.outcome.FailureKind
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** That a failure says "offline" exactly where this device has no network, whatever words its system has for it. */
class ThisDevicesNetworkTests {
    private val dialed = Dialed.Target(Dial("example.test", 443))
    private val name = Host("example.test") as Host.Name
    private val none = AskedOn.DefaultNetwork(emptySet())
    private val some = AskedOn.DefaultNetwork(setOf(IpAddress("192.0.2.7")))

    private suspend fun told(
        failure: TransportFailure,
        network: AskedOn,
    ): TransportFailure =
        assertFailsWith<TransportException> { asThisDeviceSays({ network }) { throw TransportException(failure) } }.failure

    private suspend fun foundOut(
        failure: TransportFailure,
        network: AskedOn,
    ): TransportFailure =
        assertFailsWith<TransportException> { lookedUpAsThisDeviceSays({ network }) { throw TransportException(failure) } }.failure

    @Test
    fun anAddressWithoutAWayIsNoOfflineDevice() =
        runTest {
            val unreachable = TransportFailure.Connect.NetworkUnreachable(dialed)
            val onlyThisOne = told(unreachable, some)
            assertEquals(TransportFailure.Connect.HostUnreachable(dialed), onlyThisOne, "an IPv6-only name on an IPv4 network")
            assertEquals<FailureKind>(FailureKind.noConnection, onlyThisOne.kind)
            assertEquals(unreachable, told(unreachable, none))
            assertEquals<FailureKind>(FailureKind.offline, unreachable.kind)
            assertEquals(unreachable, told(unreachable, AskedOn.Unseen), "a device that does not say is taken at its error's word")
        }

    @Test
    fun aLookupThatFailedWithoutANetworkSaysSo() =
        runTest {
            for (why in listOf(ResolveFailure.Unexplained, ResolveFailure.TimedOut, ResolveFailure.Os(8))) {
                val failed = TransportFailure.UnknownHost.ResolveFailed(name, why)
                assertEquals(TransportFailure.UnknownHost.ResolveFailed(name, ResolveFailure.NoNetwork), foundOut(failed, none), "$why")
                assertEquals(failed, foundOut(failed, some), "$why")
                assertEquals(failed, foundOut(failed, AskedOn.Unseen), "$why")
            }
            for (why in listOf(ResolveFailure.NotFound, ResolveFailure.NotAsked, ResolveFailure.Unsupported)) {
                val failed = TransportFailure.UnknownHost.ResolveFailed(name, why)
                assertEquals(failed, foundOut(failed, none), "$why says more than the network")
            }
        }

    @Test
    fun everyOtherFailurePassesAndTheDeviceIsNotAsked() =
        runTest {
            val refused = TransportException(TransportFailure.Connect.Refused(dialed))
            val thrown =
                assertFailsWith<TransportException> {
                    asThisDeviceSays({ error("asked") }) { throw refused }
                }
            assertSame(refused, thrown)
            assertSame(refused, assertFailsWith<TransportException> { lookedUpAsThisDeviceSays({ error("asked") }) { throw refused } })
            assertEquals("up", asThisDeviceSays({ error("asked") }) { "up" })
        }
}
