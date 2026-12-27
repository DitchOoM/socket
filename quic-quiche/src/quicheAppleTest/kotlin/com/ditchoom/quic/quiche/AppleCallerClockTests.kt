@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    com.ditchoom.transport.ExperimentalDatagramApi::class,
)

package com.ditchoom.quic.quiche

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.encodeAlpnList
import com.ditchoom.quic.quiche.cinterop.quiche.QUICHE_PROTOCOL_VERSION
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_free
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_new
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_application_protos
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_max_idle_timeout
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_connect
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.UdpSocket
import com.ditchoom.udp.appleSockAddrLayout
import com.ditchoom.udp.encodeToNative
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.rawValue
import kotlinx.cinterop.toCPointer
import platform.posix.sockaddr
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * Apple (macOS / iOS-sim) mirror of `LinuxCallerClockTests`: proof that the caller-clock source patch
 * (RFC_UNIFIED_NETWORK_TEST_HARNESS.md §6.1) makes the Apple-built libquiche.a's **internal** clock
 * caller-driven. The Kotlin seam compiles on every target, but only linuxX64 exercised the actual
 * patched native library until now; this validates the Apple `.a` — a distinct cargo build (BSD/Darwin
 * sockaddr layout, different target triple) against the patched source.
 *
 * Same shape and discriminating assertion as the linux test: talk to the real cinterop
 * [CinteropQuicheApi] against the self-built patched libquiche, arm quiche's timers with one `send()`,
 * then advance the connection's own clock purely via [QuicheApi.setThreadVirtualTimeNanos] and assert
 * [connTimeout] **shrinks** (would stay ~constant on an unpatched lib whose clock is real `Instant::now()`),
 * then idle-times-out on the virtual clock alone — no real sleep, no socket I/O, no live peer.
 */
class AppleCallerClockTests {
    private val bufferFactory = BufferFactory.deterministic()

    @Test
    fun virtualTimeDrivesQuicheInternalClock() =
        recordedBlocking {
            val api = CinteropQuicheApi
            val codec = SocketAddressCodec(appleSockAddrLayout)
            // Numeric literals → no DNS; no socket is opened, the sockaddrs only seed quiche's path state.
            val peer = UdpSocket.resolve(Host("127.0.0.1"), Port(4433)).getOrElse { error("$it") }
            val local = UdpSocket.resolve(Host("127.0.0.1"), Port(55555)).getOrElse { error("$it") }
            val peerSA = codec.encodeToNative(peer, bufferFactory)
            val localSA = codec.encodeToNative(local, bufferFactory)
            val scid = testScid(bufferFactory, Random(42))
            val scidPtr = scid.nativeMemoryAccess!!.nativeAddress.toCPointer<UByteVar>()!!
            val alpn = encodeAlpnList(listOf(ApplicationProtocol("test")), bufferFactory)
            val alpnPtr = alpn.nativeMemoryAccess!!.nativeAddress.toCPointer<UByteVar>()!!

            val config = quiche_config_new(QUICHE_PROTOCOL_VERSION.convert()) ?: error("quiche_config_new failed")
            quiche_config_set_application_protos(config, alpnPtr, alpn.remaining().convert())
            quiche_config_set_max_idle_timeout(config, 1000.convert()) // 1s idle
            alpn.freeNativeMemory()

            // Pin quiche's clock BEFORE connect so the connection's internal "start" instant is virtual t0.
            val t0 = 100_000_000_000L // 100s from libquiche's fixed anchor (absolute value is irrelevant)
            api.setThreadVirtualTimeNanos(t0)
            val connPtr =
                quiche_connect(
                    "localhost",
                    scidPtr,
                    QUIC_ISSUED_CONN_ID_LEN.convert(),
                    localSA.address.toCPointer<sockaddr>(),
                    localSA.length.convert(),
                    peerSA.address.toCPointer<sockaddr>(),
                    peerSA.length.convert(),
                    config,
                ) ?: error("quiche_connect failed")
            quiche_config_free(config)
            val conn = QuicheConn(connPtr.rawValue.toLong())
            val sendInfo = api.sendInfoNew()
            try {
                // Flush the Initial (ClientHello) at virtual t0 → quiche arms its loss/idle timers off t0.
                val sent =
                    memScoped {
                        val out = allocArray<ByteVar>(1350)
                        api.connSend(conn, out.rawValue.toLong(), 1350, sendInfo)
                    }
                assertTrue(sent > 0, "expected quiche to flush an Initial packet, got $sent")

                val d0 = api.connTimeout(conn)
                assertNotNull(d0, "quiche should have an armed timer after the first send")
                assertTrue(d0 > Duration.ZERO, "the timer should be in the future at t0, was $d0")
                assertFalse(api.connIsTimedOut(conn), "must not be timed out at t0")

                // Advance quiche's clock halfway to that deadline. If the clock is caller-driven, the
                // reported time-to-timer shrinks by ~half; on an unpatched libquiche it would not move.
                api.setThreadVirtualTimeNanos(t0 + d0.inWholeNanoseconds / 2)
                val d1 = api.connTimeout(conn)
                assertNotNull(d1)
                assertTrue(
                    d1 < d0,
                    "connTimeout must shrink as virtual time advances (d0=$d0 d1=$d1) — quiche's clock is not caller-driven",
                )

                // Advance well past the idle deadline: the timer is due (zero remaining) and driving
                // on_timeout makes quiche idle-time-out — a full recovery/idle event on virtual time alone.
                api.setThreadVirtualTimeNanos(t0 + d0.inWholeNanoseconds + 30_000_000_000L)
                assertEquals(Duration.ZERO, api.connTimeout(conn), "past the deadline → zero time-to-timer")
                api.connOnTimeout(conn)
                assertTrue(
                    api.connIsTimedOut(conn),
                    "quiche must report the idle timeout driven purely by the injected virtual clock (no real sleep)",
                )
            } finally {
                api.clearThreadVirtualTime()
                api.sendInfoFree(sendInfo)
                api.connFree(conn)
                peerSA.free()
                localSA.free()
                scid.freeNativeMemory()
            }
        }
}
