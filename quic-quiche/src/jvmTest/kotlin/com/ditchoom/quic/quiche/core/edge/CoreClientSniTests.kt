package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * What a client puts on the wire as the server name. RFC 6066 section 3 allows a DNS host name only, so an IP literal,
 * bracketed or not, is sent as no server_name extension at all, and a host name as itself. The test is the server's
 * side of it: it opens the client's first Initial with the keys RFC 9001 section 5.2 derives from the connection id
 * (they are public), reads the ClientHello and returns the name in its server_name extension.
 *
 * JVM only, for the one API the common test source sets lack: AES-GCM and HKDF to open an Initial.
 */
class CoreClientSniTests {
    @Test
    fun anIpv4LiteralIsSentAsNoServerName() = assertNameSent(peer = "127.0.0.1", identity = Host("127.0.0.1"), expected = null)

    @Test
    fun anIpv6LiteralIsSentAsNoServerName() = assertNameSent(peer = "::1", identity = Host("::1"), expected = null)

    @Test
    fun aBracketedIpv6LiteralIsSentAsNoServerName() = assertNameSent(peer = "::1", identity = Host("[::1]"), expected = null)

    /** A zone is given typed (no host text holds one), and names an interface of this host: nothing a server is told. */
    @Test
    fun anIpv6LiteralWithAZoneIsSentAsNoServerName() {
        assertNameSent(peer = "::1", identity = Host.Literal(IpAddress("::1%lo0")), expected = null)
        assertNameSent(peer = "::1", identity = Host.Literal(IpAddress("::1%1")), expected = null)
    }

    @Test
    fun aHostNameIsSentAsTheServerName() = assertNameSent(peer = "127.0.0.1", identity = Host("localhost"), expected = "localhost")

    private fun assertNameSent(
        peer: String,
        identity: Host,
        expected: String?,
    ) = recordedBlocking {
        assumeNativeStack()
        val loops = LoopSet(1, clock = realClock, stack = testNetStack as NetStack.Native)
        val first = CompletableDeferred<ByteArray>()
        val failure = CompletableDeferred<Throwable>()
        try {
            DatagramSocket(0, InetAddress.getByName(peer)).use { silent ->
                silent.soTimeout = 500
                val reader =
                    thread(isDaemon = true, name = "sni-test-reader") {
                        val packet = DatagramPacket(ByteArray(2048), 2048)
                        repeat(10) {
                            try {
                                silent.receive(packet)
                                first.complete(packet.data.copyOf(packet.length))
                                return@thread
                            } catch (_: SocketTimeoutException) {
                                // The client has not sent yet.
                            } catch (_: java.io.IOException) {
                                return@thread
                            }
                        }
                    }
                // The silent peer never answers, and its first datagram is the subject: the connect is left as that
                // datagram arrives, not waited out to its deadline.
                coroutineScope {
                    val connecting =
                        launch(Dispatchers.IO) {
                            try {
                                coreConnect(
                                    mismatch = MismatchResponse.Fail,
                                    host = Host(peer),
                                    port = silent.localPort,
                                    identity = identity,
                                    options = coreTestOptions,
                                    factory = leakedMemory(),
                                    api = platformQuicheApi(),
                                    deadline = ConnectDeadline.after(2.seconds, realClock.clocks),
                                    readPolicy = Deadline.Within(1.seconds),
                                    writePolicy = Deadline.Within(1.seconds),
                                    wrapIo = { it },
                                    loops = loops,
                                    flight = TEST_FLIGHT,
                                )
                                Unit
                            } catch (e: Exception) {
                                // Expected at its deadline, as nobody answers; without a datagram before it, it is the reason, and told below.
                                failure.complete(e)
                            }
                        }
                    withTimeoutOrNull(6.seconds) { first.await() }
                    connecting.cancelAndJoin()
                }
                reader.join(6000)
            }
        } finally {
            loops.close()
        }
        val datagram =
            if (first.isCompleted) {
                first.await()
            } else {
                fail(
                    "the client sent no datagram: ${if (failure.isCompleted) failure.await() else "it is still connecting"}",
                )
            }
        assertEquals(expected, serverNameOfInitial(datagram), "the server_name in the ClientHello for $identity")
        if (expected == null) assertNull(serverNameOfInitial(datagram))
    }

    private fun varint(
        b: ByteArray,
        at: Int,
    ): Pair<Long, Int> {
        val len = 1 shl (b[at].toInt() and 0xff shr 6)
        var v = (b[at].toInt() and 0x3f).toLong()
        for (i in 1 until len) v = (v shl 8) or (b[at + i].toLong() and 0xff)
        return v to len
    }

    private fun hkdfExpandLabel(
        secret: ByteArray,
        label: String,
        length: Int,
    ): ByteArray {
        val full = "tls13 $label".toByteArray()
        val info = byteArrayOf((length shr 8).toByte(), length.toByte(), full.size.toByte()) + full + byteArrayOf(0)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }
        return mac.doFinal(info + byteArrayOf(1)).copyOf(length)
    }

    /** The server_name of the ClientHello in a client's first Initial datagram, or null when it carries none. */
    private fun serverNameOfInitial(d: ByteArray): String? {
        if (d[0].toInt() and 0xf0 != 0xc0) fail("not an Initial: ${d[0]}")
        var p = 5
        val dcidLen = d[p++].toInt() and 0xff
        val dcid = d.copyOfRange(p, p + dcidLen)
        p += dcidLen
        p += 1 + (d[p].toInt() and 0xff)
        val (tokenLen, tokenVarint) = varint(d, p)
        p += tokenVarint + tokenLen.toInt()
        val (length, lengthVarint) = varint(d, p)
        p += lengthVarint
        val pnOffset = p
        val salt = "38762cf7f55934b34d179ae6a4c80cadccbb7f0a".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val extract = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(salt, "HmacSHA256")) }
        val initial = extract.doFinal(dcid)
        val client = hkdfExpandLabel(initial, "client in", 32)
        val key = hkdfExpandLabel(client, "quic key", 16)
        val iv = hkdfExpandLabel(client, "quic iv", 12)
        val hp = hkdfExpandLabel(client, "quic hp", 16)
        val mask =
            Cipher.getInstance("AES/ECB/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(hp, "AES"))
                doFinal(d, pnOffset + 4, 16)
            }
        val first = (d[0].toInt() xor (mask[0].toInt() and 0x0f)) and 0xff
        val pnLen = (first and 3) + 1
        val header = d.copyOfRange(0, pnOffset + pnLen)
        header[0] = first.toByte()
        var pn = 0L
        for (i in 0 until pnLen) {
            header[pnOffset + i] = (header[pnOffset + i].toInt() xor mask[1 + i].toInt()).toByte()
            pn = (pn shl 8) or (header[pnOffset + i].toLong() and 0xff)
        }
        val nonce = iv.copyOf()
        for (i in 0 until 8) nonce[11 - i] = (nonce[11 - i].toInt() xor ((pn shr (8 * i)) and 0xff).toInt()).toByte()
        val plain =
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(header)
                doFinal(d, pnOffset + pnLen, length.toInt() - pnLen)
            }
        // The first CRYPTO frame carries the ClientHello from offset 0; PADDING and PING may precede it.
        var f = 0
        while (plain[f].toInt() != 0x06) f++
        f++
        val (offset, offsetBytes) = varint(plain, f)
        f += offsetBytes
        check(offset == 0L) { "the first CRYPTO frame starts at $offset" }
        val (cryptoLen, cryptoBytes) = varint(plain, f)
        f += cryptoBytes
        val hello = plain.copyOfRange(f, f + cryptoLen.toInt())
        check(hello[0].toInt() == 1) { "not a ClientHello: ${hello[0]}" }
        val helloLen = ((hello[1].toInt() and 0xff) shl 16) or ((hello[2].toInt() and 0xff) shl 8) or (hello[3].toInt() and 0xff)
        check(hello.size >= 4 + helloLen) { "the ClientHello is split over packets; read every CRYPTO frame" }
        var h = 4 + 2 + 32
        h += 1 + (hello[h].toInt() and 0xff)
        h += 2 + (((hello[h].toInt() and 0xff) shl 8) or (hello[h + 1].toInt() and 0xff))
        h += 1 + (hello[h].toInt() and 0xff)
        val extEnd = h + 2 + (((hello[h].toInt() and 0xff) shl 8) or (hello[h + 1].toInt() and 0xff))
        h += 2
        while (h < extEnd) {
            val type = ((hello[h].toInt() and 0xff) shl 8) or (hello[h + 1].toInt() and 0xff)
            val len = ((hello[h + 2].toInt() and 0xff) shl 8) or (hello[h + 3].toInt() and 0xff)
            if (type == 0) {
                // server_name_list: list length (2), name type (1), name length (2), name.
                val nameLen = ((hello[h + 7].toInt() and 0xff) shl 8) or (hello[h + 8].toInt() and 0xff)
                return String(hello, h + 9, nameLen, Charsets.US_ASCII)
            }
            h += 4 + len
        }
        return null
    }
}
