package com.ditchoom.quic.quiche

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.writeText
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.encodeAlpnList
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.EncodedSockAddr
import java.net.InetSocketAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The `socket-handshake-pto-ceiling` quiche patch, against the real library on quiche's own virtual clock: the initial
 * RTT sets the first PTO, a ceiling caps every PTO interval and re-arms the timer when it is set, a growing one grows
 * with each expiry, and removing it gives quiche's own PTO back. No socket and no peer: a client's first flight arms
 * the timer.
 */
class HandshakePtoCeilingQuicheTests {
    private val ms = 1_000_000L
    private val api = loadQuicheApi()
    private val factory = leakedMemory()

    /** What a flight took from the pool, and the connections it made: given back when the test is over. */
    private val buffers = ArrayList<com.ditchoom.buffer.PlatformBuffer>()
    private val addresses = ArrayList<EncodedSockAddr>()
    private val conns = ArrayList<QuicheConn>()

    /** A client connection whose first flight left at virtual time [T0], with quiche's PTO armed. */
    private fun firstFlight(initialRttNanos: Long?): QuicheConn {
        val config = api.configNew(1)
        val alpn = encodeAlpnList(listOf(ApplicationProtocol("test")), factory).also { buffers += it }
        api.configSetApplicationProtos(config, alpn.nativeMemoryAccess!!.nativeAddress, alpn.remaining())
        api.configSetMaxIdleTimeout(config, 30_000L)
        if (initialRttNanos != null) api.configSetInitialRtt(config, initialRttNanos)
        val name =
            factory.allocate(10.bytes).apply {
                writeText("localhost")
                writeByte(0)
                resetForRead()
                buffers += this
            }
        val scid = testScid(factory, Random(7)).also { buffers += it }
        val peer = InetSocketAddress("127.0.0.1", 4433).toNativeSockAddr(factory).also { addresses += it }
        val local = InetSocketAddress("127.0.0.1", 55555).toNativeSockAddr(factory).also { addresses += it }
        api.setThreadVirtualTimeNanos(T0)
        val conn =
            api.connect(
                name.nativeMemoryAccess!!.nativeAddress,
                9,
                scid.nativeMemoryAccess!!.nativeAddress,
                QUIC_ISSUED_CONN_ID_LEN,
                local.address,
                local.length,
                peer.address,
                peer.length,
                config,
            )
        conns += conn
        api.configFree(config)
        val out = factory.allocate(1350.bytes)
        buffers += out
        val sendInfo = api.sendInfoNew()
        while (api.connSend(conn, out.nativeMemoryAccess!!.nativeAddress, 1350, sendInfo) > 0) Unit
        api.sendInfoFree(sendInfo)
        return conn
    }

    private fun waitNanos(conn: QuicheConn): Long = api.connTimeoutNanos(conn)

    private fun run(test: () -> Unit) {
        try {
            test()
        } finally {
            api.clearThreadVirtualTime()
            conns.forEach { api.connFree(it) }
            addresses.forEach { it.free() }
            buffers.forEach { it.freeNativeMemory() }
            conns.clear()
            addresses.clear()
            buffers.clear()
        }
    }

    @Test
    fun theInitialRttSetsTheFirstPto() =
        run {
            assertEquals(999 * ms, waitNanos(firstFlight(initialRttNanos = null)), "RFC 9002: 333 ms + 4 × 166.5 ms")
            assertEquals(240 * ms, waitNanos(firstFlight(initialRttNanos = 80 * ms)), "80 ms + 4 × 40 ms")
        }

    @Test
    fun aCeilingCapsThePtoAtOnceAndRemovingItGivesQuichesOwnBack() =
        run {
            val conn = firstFlight(initialRttNanos = null)
            api.connSetHandshakePtoCeiling(conn, PtoCeiling.At(50 * ms))
            assertEquals(50 * ms, waitNanos(conn), "setting the ceiling re-arms the armed PTO")
            api.connSetHandshakePtoCeiling(conn, PtoCeiling.None)
            assertEquals(999 * ms, waitNanos(conn))
        }

    /** quiche doubles its PTO per expiry; the ceiling holds every backed-off interval while unconfirmed. */
    @Test
    fun aBackedOffPtoIsHeldToTheCeiling() =
        run {
            val conn = firstFlight(initialRttNanos = null)
            api.connSetHandshakePtoCeiling(conn, PtoCeiling.At(100 * ms))
            var now = T0
            repeat(3) {
                now += waitNanos(conn)
                api.setThreadVirtualTimeNanos(now)
                api.connOnTimeout(conn)
                val out = factory.allocate(1350.bytes).also { buffers += it }
                val sendInfo = api.sendInfoNew()
                var probes = 0
                while (api.connSend(conn, out.nativeMemoryAccess!!.nativeAddress, 1350, sendInfo) > 0) probes++
                api.sendInfoFree(sendInfo)
                assertTrue(probes > 0, "the PTO sent a probe")
                assertTrue(waitNanos(conn) <= 100 * ms, "expiry ${it + 1}: ${waitNanos(conn)} ns, over the ceiling")
            }
        }

    /**
     * A growing ceiling grows by its factor with each PTO expiry, under quiche's own 2× backoff of 999 ms. No probe is
     * sent, so each PTO stays armed from the first flight.
     */
    @Test
    fun aGrowingCeilingGrowsWithEachExpiry() =
        run {
            val conn = firstFlight(initialRttNanos = null)
            api.connSetHandshakePtoCeiling(conn, PtoCeiling.Growing(100 * ms, 3, 3_600_000 * ms))
            assertEquals(100 * ms, waitNanos(conn))
            var now = T0
            val waits =
                List(2) {
                    now += waitNanos(conn)
                    api.setThreadVirtualTimeNanos(now)
                    api.connOnTimeout(conn)
                    now - T0 + waitNanos(conn)
                }
            assertEquals(listOf(300 * ms, 900 * ms), waits, "the PTO's deadline after each expiry, from the first flight")
        }

    private companion object {
        const val T0 = 100_000_000_000L
    }
}
