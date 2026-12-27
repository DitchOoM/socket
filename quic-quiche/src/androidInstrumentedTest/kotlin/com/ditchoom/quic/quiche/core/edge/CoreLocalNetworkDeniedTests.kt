package com.ditchoom.quic.quiche.core.edge

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.network.AndroidLocalNetworkAccess
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.androidLocalNetworkAccess
import com.ditchoom.quic.QuicAccessDenial
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.NetworkAccess
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * On Android 17+ an app without `ACCESS_LOCAL_NETWORK` connecting to the local network through the core fails at once,
 * naming the permission. This test app declares the permission and nothing grants it at runtime, so on API 37+ it is
 * denied; a device that granted it skips.
 */
@RunWith(AndroidJUnit4::class)
class CoreLocalNetworkDeniedTests {
    @Test
    fun aCoreConnectToTheLocalNetworkFailsAtOnceNamingThePermission() {
        assumeTrue("local-network protection starts at API 37", Build.VERSION.SDK_INT >= AndroidLocalNetworkAccess.ENFORCED_FROM_API)
        assumeTrue(
            "ACCESS_LOCAL_NETWORK is granted on this device",
            NetworkMonitor.androidLocalNetworkAccess() == AndroidLocalNetworkAccess.Denied,
        )
        val neighbours = onLinkNeighbours()
        assumeTrue("no IPv4 network with an on-link neighbour address", neighbours.isNotEmpty())

        val (failure, took) =
            measureTimedValue {
                assertFailsWith<QuicCloseException> {
                    recordedBlocking { connectCore(realClock, PORT, host = neighbours.first(), loops = realClock.loops) }
                }
            }

        val end = assertIs<QuicConnectionEnd.Refused.BySystem.NoPermission>(failure.end)
        assertSame(QuicAccessDenial.AndroidPermissionNotHeld, end.denial)
        assertEquals(NetworkAccess.LocalNetwork, end.denial.access)
        assertTrue(AndroidLocalNetworkAccess.PERMISSION in failure.message.orEmpty(), "message was: ${failure.message}")
        assertTrue(took < 2.seconds, "the denial took $took, so the connect waited instead of failing on the refused send")
    }

    /** One other address in each attached IPv4 subnet: local network by any definition of it. */
    private fun onLinkNeighbours(): List<String> =
        NetworkInterface
            .getNetworkInterfaces()
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.interfaceAddresses }
            .filter { it.address is Inet4Address && it.networkPrefixLength in 8..30 }
            .map { own ->
                val bytes = own.address.address
                bytes[3] = (bytes[3].toInt() xor 1).toByte()
                InetAddress.getByAddress(bytes).hostAddress.orEmpty()
            }.toList()

    private companion object {
        const val PORT = 4433
    }
}
