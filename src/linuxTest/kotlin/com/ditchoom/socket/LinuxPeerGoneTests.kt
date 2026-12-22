@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.socket

import com.ditchoom.data.writeString
import com.ditchoom.socket.linux.SSL_CTX_free
import com.ditchoom.socket.linux.SSL_CTX_new
import com.ditchoom.socket.linux.SSL_CTX_use_PrivateKey_file
import com.ditchoom.socket.linux.SSL_CTX_use_certificate_file
import com.ditchoom.socket.linux.SSL_FILETYPE_PEM
import com.ditchoom.socket.linux.SSL_accept
import com.ditchoom.socket.linux.SSL_free
import com.ditchoom.socket.linux.SSL_new
import com.ditchoom.socket.linux.SSL_set_fd
import com.ditchoom.socket.linux.TLS_server_method
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import platform.posix.AF_INET
import platform.posix.EAGAIN
import platform.posix.MSG_DONTWAIT
import platform.posix.MSG_PEEK
import platform.posix.SIGPIPE
import platform.posix.SOCK_STREAM
import platform.posix.accept
import platform.posix.bind
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getpid
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.memset
import platform.posix.recv
import platform.posix.remove
import platform.posix.send
import platform.posix.signal
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** SIGPIPEs this process received while [LinuxPeerGoneTests] counted them. */
private val sigpipes = AtomicInt(0)

/**
 * A write to a peer that has gone fails the write. It raises no SIGPIPE, whose default ends the process.
 *
 * Each case forces the same order: the peer closes, the client's first bytes after that meet a closed socket, which
 * marks the connection broken (on loopback before that write returns), and only then comes the write under test.
 */
class LinuxPeerGoneTests {
    @Test
    fun aTlsAlertToAPeerThatHasGone() =
        countingSigpipes { peer ->
            val closedFirst = async(Dispatchers.IO) { peer.answerPlainlyAndClose() }
            assertFailsWith<SocketException> {
                ClientSocket.connect(peer.port, hostname = "127.0.0.1", config = tls) {}
            }
            assertTrue(closedFirst.await(), "the client's first byte came before the close: the order was not forced")
        }

    @Test
    fun aTlsWriteToAPeerThatHasGone() =
        countingSigpipes { peer ->
            val closed = async(Dispatchers.IO) { peer.acceptAndClose(handshake = true) }
            ClientSocket.connect(peer.port, hostname = "127.0.0.1", config = tls) {
                closed.await()
                it.writeString("marks the connection broken")
                assertFailsWith<SocketException> { it.writeString("the write under test") }
            }
        }

    /** No write fails first: the close_notify is the first thing written to the broken connection. */
    @Test
    fun closingTlsToAPeerThatHasGone() =
        countingSigpipes { peer ->
            val closed = async(Dispatchers.IO) { peer.acceptAndClose(handshake = true) }
            ClientSocket.connect(peer.port, hostname = "127.0.0.1", config = tls) {
                closed.await()
                it.writeString("marks the connection broken")
            }
        }

    @Test
    fun aPlainWriteToAPeerThatHasGone() =
        countingSigpipes { peer ->
            val closed = async(Dispatchers.IO) { peer.acceptAndClose(handshake = false) }
            ClientSocket.connect(peer.port, hostname = "127.0.0.1", config = TransportConfig(connectTimeout = 10.seconds)) {
                closed.await()
                it.writeString("marks the connection broken")
                assertFailsWith<SocketException> { it.writeString("the write under test") }
            }
        }

    private val tls = TransportConfig.tlsInsecure().copy(connectTimeout = 10.seconds)

    private fun countingSigpipes(body: suspend CoroutineScope.(LeavingPeer) -> Unit) =
        runTestNoTimeSkipping {
            val previous = signal(SIGPIPE, staticCFunction { _: Int -> sigpipes.incrementAndGet().let {} })
            sigpipes.value = 0
            val peer = LeavingPeer()
            try {
                body(peer)
                assertEquals(0, sigpipes.value, "SIGPIPEs raised by writes to a peer that has gone")
            } finally {
                peer.close()
                signal(SIGPIPE, previous)
            }
        }
}

/** A listener on 127.0.0.1 whose one connection it closes itself. The accepting calls block their thread. */
private class LeavingPeer {
    private val stem = "/tmp/leaving-peer-${getpid()}"
    private val context = SSL_CTX_new(TLS_server_method()) ?: error("SSL_CTX_new failed")
    private val listener = socket(AF_INET, SOCK_STREAM, 0).also { check(it >= 0) { "socket() failed: errno $errno" } }
    val port: Int

    init {
        writeFile("$stem.crt", LoopbackTestCertificate.CERT_PEM)
        writeFile("$stem.key", LoopbackTestCertificate.KEY_PEM)
        check(SSL_CTX_use_certificate_file(context, "$stem.crt", SSL_FILETYPE_PEM) == 1) { "certificate not loaded" }
        check(SSL_CTX_use_PrivateKey_file(context, "$stem.key", SSL_FILETYPE_PEM) == 1) { "key not loaded" }
        port =
            memScoped {
                val address = alloc<sockaddr_in>()
                memset(address.ptr, 0, sizeOf<sockaddr_in>().convert())
                address.sin_family = AF_INET.convert()
                address.sin_addr.s_addr = 0x0100007Fu // 127.0.0.1, little-endian host
                check(bind(listener, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0) { "bind(): errno $errno" }
                check(listen(listener, 1) == 0) { "listen(): errno $errno" }
                val length = alloc<socklen_tVar>()
                length.value = sizeOf<sockaddr_in>().convert()
                check(getsockname(listener, address.ptr.reinterpret(), length.ptr) == 0) { "getsockname(): errno $errno" }
                val inNetworkOrder = address.sin_port.toInt()
                ((inNetworkOrder and 0xFF) shl 8) or (inNetworkOrder shr 8)
            }
    }

    /** Answers with bytes that are no TLS. True when nothing had arrived from the client before the close. */
    fun answerPlainlyAndClose(): Boolean {
        val peer = acceptOne()
        val answer = "NOT A TLS RESPONSE\r\n".encodeToByteArray()
        answer.usePinned { send(peer, it.addressOf(0), answer.size.convert(), 0) }
        val nothingYet =
            memScoped { recv(peer, allocArray<ByteVar>(1), 1u, MSG_PEEK or MSG_DONTWAIT) < 0 && errno == EAGAIN }
        platform.posix.close(peer)
        return nothingYet
    }

    /** Completes the TLS [handshake] if there is one, then closes without a close_notify. */
    fun acceptAndClose(handshake: Boolean) {
        val peer = acceptOne()
        try {
            if (handshake) {
                val ssl = SSL_new(context) ?: error("SSL_new failed")
                try {
                    SSL_set_fd(ssl, peer)
                    check(SSL_accept(ssl) == 1) { "the handshake failed" }
                } finally {
                    SSL_free(ssl)
                }
            }
        } finally {
            platform.posix.close(peer)
        }
    }

    fun close() {
        platform.posix.close(listener)
        SSL_CTX_free(context)
        remove("$stem.crt")
        remove("$stem.key")
    }

    private fun acceptOne(): Int = accept(listener, null, null).also { check(it >= 0) { "accept(): errno $errno" } }

    private fun writeFile(
        path: String,
        text: String,
    ) {
        val file = fopen(path, "w") ?: error("cannot write $path")
        fputs(text, file)
        fclose(file)
    }
}
