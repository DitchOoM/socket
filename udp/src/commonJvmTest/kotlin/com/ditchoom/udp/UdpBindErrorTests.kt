package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.runBlocking
import java.net.BindException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A refused bind says why, as a value: "that port is taken" and "that address is not this host's" are
 * the two a caller binding many addresses must tell apart — one is worth another draw, the other never
 * is — and the JDK raises the same `BindException` for both.
 */
@OptIn(ExperimentalDatagramApi::class)
class UdpBindErrorTests {
    private val opened = mutableListOf<Datagrams>()

    @AfterTest
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
    }

    @Test
    fun aBindOnAHeldPortReportsAddressInUse() =
        runBlocking {
            val holder = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)).also { opened += it }
            val port = holder.localAddress.port.number

            val refused =
                runCatching {
                    UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.At(Port(port)))).also { opened += it }
                }.exceptionOrNull()

            val bindFailure = assertIs<UdpBindException>(refused, "a refused bind must be typed; got $refused")
            assertEquals(UdpBindError.AddressInUse(hostErrno(linux = 98, darwin = 48, windows = 10048)), bindFailure.error)
            assertEquals(BindTo.at(IpAddress("127.0.0.1"), LocalPort.At(Port(port))), bindFailure.at)
        }

    @Test
    fun aBindToAnAddressThisHostDoesNotHaveReportsLocalAddressUnavailable() =
        runBlocking {
            // 192.0.2.0/24 is TEST-NET-1 (RFC 5737): never assigned to a host.
            val refused =
                runCatching {
                    UdpSocket
                        .bind(
                            BindTo.at(IpAddress("192.0.2.1"), LocalPort.Ephemeral),
                        ).also { opened += it }
                }.exceptionOrNull()

            val bindFailure = assertIs<UdpBindException>(refused, "a refused bind must be typed; got $refused")
            assertEquals(UdpBindError.LocalAddressUnavailable(hostErrno(linux = 99, darwin = 49, windows = 10049)), bindFailure.error)
        }

    /**
     * A refused connect names the errno the host's kernel returned, as [UdpConnectError]'s number: the
     * JDK hands over only its phrase, and the phrase renders exactly one errno.
     */
    @Test
    fun aRefusedConnectCarriesTheHostsErrno() =
        runBlocking {
            val held = UdpSocket.connect(Dial("127.0.0.1", DISCARD_PORT), BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            try {
                val port = held.localAddress.fold(known = { it.port.number }, unknown = { error("the held socket reports no local port") })
                val refused =
                    runCatching {
                        UdpSocket
                            .connect(
                                Dial("127.0.0.1", DISCARD_PORT),
                                BindTo.at(IpAddress("127.0.0.1"), LocalPort.At(Port(port))),
                            ).also {
                                it.close()
                            }
                    }.exceptionOrNull()
                val failure = assertIs<UdpConnectException>(refused, "a refused connect must be typed; got $refused")
                assertEquals(UdpConnectError.AddressInUse(hostErrno(linux = 98, darwin = 48, windows = 10048)), failure.error)
            } finally {
                held.close()
            }
        }

    /**
     * The JDK files `EADDRNOTAVAIL` under `BindException` too (`Net.c`), with Darwin's phrase "Can't
     * assign requested address" and glibc's "Cannot assign requested address" — measured on JDK 21,
     * macOS. The type alone says nothing; the phrase decides.
     */
    @Test
    fun aConnectsBindExceptionForAnUnavailableAddressIsNotAddressInUse() {
        assertEquals(
            UdpConnectError.LocalAddressUnavailable(49),
            jvmConnectErrorOf(BindException("Can't assign requested address"), HostErrnos.Darwin),
        )
        assertEquals(
            UdpConnectError.LocalAddressUnavailable(99),
            jvmConnectErrorOf(BindException("Cannot assign requested address"), HostErrnos.Linux),
        )
        assertEquals(UdpConnectError.AddressInUse(98), jvmConnectErrorOf(BindException("Address already in use"), HostErrnos.Linux))
    }

    private companion object {
        /** RFC 863 discard: a connected UDP socket sends nothing, so the port is only named. */
        const val DISCARD_PORT = 9

        /** The number this host's kernel gives one errno. */
        fun hostErrno(
            linux: Int,
            darwin: Int,
            windows: Int,
        ): Int {
            val os = System.getProperty("os.name").orEmpty()
            return when {
                os.startsWith("Windows") -> windows
                os.startsWith("Mac") -> darwin
                else -> linux
            }
        }
    }
}
