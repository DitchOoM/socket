@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.io.DescriptorErrno
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ERRNO_NOT_SURFACED
import com.ditchoom.io.descriptorErrnoOf
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.UserAction
import com.ditchoom.transport.DeviceNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TransportFailure.Connect
import com.ditchoom.transport.TransportFailure.Listen
import com.ditchoom.transport.TransportFailure.Resource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * What each refusal of a UDP engine is to an app: the [TransportFailure] TCP and QUIC answer for the same thing, with the platform's number or
 * exception in it. The kinds are written out: they are the ones each refusal had when UDP had failures of its own (until alpha19).
 */
class UdpFailureTableTests {
    private val dialed = Dialed.Target(Dial("192.0.2.1", 9))
    private val named = BindTo.at(IpAddress("192.0.2.7"), LocalPort.At(Port(5353)))
    private val port = named.port
    private val thrown = IllegalStateException("odd")

    private fun errno(number: Int) = PlatformDetail.Code(PlatformCode.Errno(number))

    private class Row<E>(
        val error: E,
        val kindUntilAlpha19: FailureKind,
        val now: TransportFailure,
    )

    private val binds =
        listOf(
            Row(UdpBindError.AddressInUse(98), FailureKind.busy, Listen.AddressInUse(port, errno(98))),
            Row(UdpBindError.AddressInUse(ERRNO_NOT_SURFACED), FailureKind.busy, Listen.AddressInUse(port)),
            Row(UdpBindError.LocalAddressUnavailable(99), FailureKind.wrongCall, Listen.AddressNotLocal(errno(99))),
            Row(UdpBindError.NotPermitted(13), FailureKind.declined, Listen.PermissionDenied(port, errno(13))),
            Row(UdpBindError.SocketUnavailable(12), FailureKind.busy, Resource.OutOfMemory(errno(12))),
            Row(UdpBindError.SocketUnavailable(55), FailureKind.busy, Resource.OutOfMemory(errno(55))),
            Row(UdpBindError.SocketUnavailable(9), FailureKind.busy, Resource.NoSocket(errno(9))),
            Row(UdpBindError.SocketUnavailable(ERRNO_NOT_SURFACED), FailureKind.busy, Resource.NoSocket()),
            Row(UdpBindError.OsError(5), FailureKind.unexpected, IoFault.Unmapped(SocketOperation.Listen, PlatformCode.Errno(5))),
            Row(
                UdpBindError.Transport(thrown),
                FailureKind.unexpected,
                IoFault.Unmapped(SocketOperation.Listen, PlatformCode.Jdk("IllegalStateException"), PlatformDetail.Thrown(thrown)),
            ),
        )

    private val connects =
        listOf(
            Row(UdpConnectError.AddressInUse(98), FailureKind.busy, Listen.AddressInUse(port, errno(98))),
            Row(UdpConnectError.LocalAddressUnavailable(99), FailureKind.wrongCall, Listen.AddressNotLocal(errno(99))),
            Row(UdpConnectError.Unreachable(101), FailureKind.offline, Connect.NetworkUnreachable(dialed, errno(101))),
            Row(UdpConnectError.Unreachable(65), FailureKind.noConnection, Connect.HostUnreachable(dialed, errno(65))),
            Row(UdpConnectError.Unreachable(ERRNO_NOT_SURFACED), FailureKind.noConnection, Connect.HostUnreachable(dialed)),
            Row(
                UdpConnectError.Denied(DeniedAccess.LocalNetwork),
                FailureKind.needsUser(UserAction.AllowLocalNetwork),
                Connect.AccessDenied(dialed, NetworkAccess.LocalNetwork),
            ),
            Row(
                UdpConnectError.Denied(DeniedAccess.CellularData),
                FailureKind.needsUser(UserAction.AllowCellular),
                Connect.AccessDenied(dialed, NetworkAccess.CellularData),
            ),
            Row(
                UdpConnectError.Denied(DeniedAccess.WifiData),
                FailureKind.needsUser(UserAction.AllowWifi),
                Connect.AccessDenied(dialed, NetworkAccess.WifiData),
            ),
            Row(
                UdpConnectError.NotPermitted(1),
                FailureKind.needsUser(UserAction.ChangeSystemPolicy),
                Connect.AccessDenied(dialed, NetworkAccess.SystemPolicy, errno(1)),
            ),
            Row(UdpConnectError.SocketUnavailable(12), FailureKind.busy, Connect.OutOfMemory(dialed, errno(12))),
            Row(UdpConnectError.SocketUnavailable(ERRNO_NOT_SURFACED), FailureKind.busy, Resource.NoSocket()),
            Row(UdpConnectError.OsError(5), FailureKind.unexpected, IoFault.Unmapped(SocketOperation.Connect, PlatformCode.Errno(5))),
            Row(
                UdpConnectError.PlatformError(1, 50),
                FailureKind.offline,
                Connect.NetworkUnreachable(dialed, PlatformDetail.Code(PlatformCode.Nw(1, 50))),
            ),
            Row(
                UdpConnectError.PlatformError(2, 50),
                FailureKind.unexpected,
                IoFault.Unmapped(SocketOperation.Connect, PlatformCode.Nw(2, 50)),
            ),
            Row(
                UdpConnectError.Transport(thrown),
                FailureKind.unexpected,
                IoFault.Unmapped(SocketOperation.Connect, PlatformCode.Jdk("IllegalStateException"), PlatformDetail.Thrown(thrown)),
            ),
        )

    @Test
    fun aRefusedBindIsWhatTcpAnswersAndOfTheKindItWas() {
        for (row in binds) {
            assertEquals(row.now, row.error.asFailure(named), "${row.error}")
            assertEquals(row.kindUntilAlpha19, row.now.kind, "${row.error}")
        }
    }

    @Test
    fun aRefusedOpenIsWhatTcpAnswersAndOfTheKindItWas() =
        runTest {
            for (row in connects) {
                assertEquals(row.now, row.error.asFailure(dialed, named) { DeviceNetwork.Unsaid }, "${row.error}")
                assertEquals(row.kindUntilAlpha19, row.now.kind, "${row.error}")
            }
        }

    /** The number of a full descriptor table is the platform's own (Winsock's is 10024, Node and a browser have none). */
    @Test
    fun aFullDescriptorTableIsNamed() =
        runTest {
            val number = listOf(24, 10024).firstOrNull { descriptorErrnoOf(it) is DescriptorErrno.Exhausted } ?: return@runTest
            val opened = assertIs<Connect.DescriptorsExhausted>(UdpConnectError.SocketUnavailable(number).asFailure(dialed, named))
            val bound = assertIs<Resource.DescriptorsExhausted>(UdpBindError.SocketUnavailable(number).asFailure(named))
            for ((platform, kind) in listOf(opened.platform to opened.kind, bound.platform to bound.kind)) {
                assertEquals(errno(number), platform)
                assertEquals<FailureKind>(FailureKind.busy, kind)
            }
        }

    @Test
    fun whatAnEngineThrewIsKept() {
        val now = assertIs<IoFault.Unmapped>(UdpBindError.Transport(thrown).asFailure(named))
        assertSame(thrown, assertIs<PlatformDetail.Thrown>(now.platform).cause)
        assertEquals(" ($thrown)", now.platform.suffix())
    }

    /** ENETUNREACH is what an IPv6-only address gets on an IPv4 network too, and Node gives no number at all. */
    @Test
    fun offlineIsWhatTheDeviceSaysAndNotTheNumber() =
        runTest {
            val unreachable =
                listOf(51, 65, 101, 113, 10051, ERRNO_NOT_SURFACED).map { UdpConnectError.Unreachable(it) } +
                    UdpConnectError.PlatformError(1, 51)
            for (error in unreachable) {
                assertIs<Connect.HostUnreachable>(error.asFailure(dialed, named) { DeviceNetwork.Some }, "$error")
                assertIs<Connect.NetworkUnreachable>(error.asFailure(dialed, named) { DeviceNetwork.None }, "$error")
            }
        }

    /** A port or an address the system picked is no mistake of the call: every one was taken, and a later try may find one. */
    @Test
    fun aLocalEndIsAtFaultOnlyWhereTheCallNamedIt() =
        runTest {
            for (error in listOf(UdpConnectError.AddressInUse(98), UdpConnectError.LocalAddressUnavailable(99))) {
                val now = error.asFailure(dialed, BindTo.Ephemeral)
                assertIs<Connect.NoLocalPort>(now, "$error")
                assertEquals<FailureKind>(FailureKind.busy, now.kind, "$error")
            }
        }

    @Test
    fun theDeviceIsNotAskedOfAnyOtherError() =
        runTest {
            val others =
                connects.map { it.error }.filterNot {
                    it is UdpConnectError.Unreachable ||
                        it == UdpConnectError.PlatformError(1, 50)
                }
            for (error in others) error.asFailure(dialed, named) { error("asked of $error") }
        }
}
