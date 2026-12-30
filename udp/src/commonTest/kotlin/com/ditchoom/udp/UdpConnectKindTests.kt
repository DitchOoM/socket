package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.io.datagram.ERRNO_NOT_SURFACED
import com.ditchoom.outcome.FailureKind
import com.ditchoom.transport.DeviceNetwork
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a refused connect of datagrams is to the caller where the system's number alone does not say it. */
@OptIn(InternalSocketApi::class)
class UdpConnectKindTests {
    private val any = BindTo.Ephemeral

    /** ENETUNREACH is what an IPv6-only address gets on an IPv4 network too, and Node gives no number at all. */
    @Test
    fun offlineIsWhatTheDeviceSaysAndNotTheNumber() =
        runTest {
            val unreachable =
                listOf(51, 65, 101, 113, 10051, ERRNO_NOT_SURFACED).map { UdpConnectError.Unreachable(it) } +
                    UdpConnectError.PlatformError(1, 51)
            for (error in unreachable) {
                assertEquals<FailureKind>(FailureKind.noConnection, error.kindFrom(any) { DeviceNetwork.Some }, "$error")
                assertEquals<FailureKind>(FailureKind.offline, error.kindFrom(any) { DeviceNetwork.None }, "$error")
                assertEquals(error.kind, error.kindFrom(any) { DeviceNetwork.Unsaid }, "$error")
            }
        }

    @Test
    fun noLocalAddressIsAWrongCallOnlyWhereTheCallNamedOne() =
        runTest {
            val error = UdpConnectError.LocalAddressUnavailable(49)
            assertEquals<FailureKind>(FailureKind.busy, error.kindFrom(any) { error("asked") }, "every port was taken")
            val named = BindTo.at(IpAddress("192.0.2.7"), LocalPort.Ephemeral)
            assertEquals<FailureKind>(FailureKind.wrongCall, error.kindFrom(named) { error("asked") })
        }

    @Test
    fun theDeviceIsNotAskedOfAnyOtherError() =
        runTest {
            for (error in listOf(UdpConnectError.NotPermitted(1), UdpConnectError.SocketUnavailable(24), UdpConnectError.OsError(5))) {
                assertEquals(error.kind, error.kindFrom(any) { error("asked") }, "$error")
            }
        }
}
