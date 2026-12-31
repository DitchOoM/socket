@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.linux.SSL_CTX_free
import com.ditchoom.tcp.linux.SSL_CTX_new
import com.ditchoom.tcp.linux.SSL_CTX_use_PrivateKey_file
import com.ditchoom.tcp.linux.SSL_CTX_use_certificate_file
import com.ditchoom.tcp.linux.SSL_FILETYPE_PEM
import com.ditchoom.tcp.linux.SSL_accept
import com.ditchoom.tcp.linux.SSL_free
import com.ditchoom.tcp.linux.SSL_new
import com.ditchoom.tcp.linux.TLS_server_method
import com.ditchoom.tcp.linux.ssl_set_fd_nosignal
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import platform.posix.AF_INET
import platform.posix.SIGPIPE
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_LINGER
import platform.posix.accept
import platform.posix.bind
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getpid
import platform.posix.getsockname
import platform.posix.linger
import platform.posix.listen
import platform.posix.memset
import platform.posix.remove
import platform.posix.setsockopt
import platform.posix.signal
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.time.Duration.Companion.seconds

/** SIGPIPEs this process received while [LinuxTlsPeerResetTests] counted them. */
private val sigpipes = AtomicInt(0)

/**
 * A TLS connection whose peer reset it must not raise SIGPIPE: Kotlin/Native leaves the signal at its default, which
 * ends the process, where the JVM ignores it. Once a read has taken the reset, the socket's next write is EPIPE.
 */
class LinuxTlsPeerResetTests {
    @Test
    fun writingAndClosingATlsSocketWhosePeerResetRaisesNoSigpipe() =
        runTestNoTimeSkipping {
            val previous = signal(SIGPIPE, staticCFunction { _: Int -> sigpipes.incrementAndGet().let {} })
            sigpipes.value = 0
            try {
                val server = ResettingTlsServer()
                try {
                    val reset = async(Dispatchers.IO) { server.acceptHandshakeAndReset() }
                    connectTcp(
                        Dial("127.0.0.1", server.port),
                        TlsConfig.Insecure,
                        config = (TransportConfig.Default.leaked().withConnectTimeout(10.seconds)),
                    ) {
                        val it = this
                        reset.await()
                        assertFails { it.readString(deadline = 5.seconds) }
                        assertFails { it.write { writeText("after the reset") }.orThrow() }
                    }.orReturn { error("no connection: $it") }
                } finally {
                    server.close()
                }
                assertEquals(0, sigpipes.value, "SIGPIPEs raised by writes to a reset TLS connection")
            } finally {
                signal(SIGPIPE, previous)
            }
        }

    /**
     * No write fails first: the goodbye is the first thing written after the reset. The peer closes, the client's next
     * record meets the closed socket and is answered with a reset, and the close comes once that reset is here.
     */
    @Test
    fun theGoodbyeToAPeerThatHasGoneRaisesNoSigpipe() =
        runTestNoTimeSkipping {
            val previous = signal(SIGPIPE, staticCFunction { _: Int -> sigpipes.incrementAndGet().let {} })
            sigpipes.value = 0
            try {
                val server = ResettingTlsServer()
                try {
                    val closed = async(Dispatchers.IO) { server.acceptHandshakeAndClose() }
                    connectTcp(
                        Dial("127.0.0.1", server.port),
                        TlsConfig.Insecure,
                        config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                    ) {
                        closed.await()
                        val socket = socketConnectedTo(server.port)
                        write { writeText("answered with a reset") }.orThrow()
                        awaitReset(socket)
                    }.orReturn { error("no connection: $it") }
                } finally {
                    server.close()
                }
                assertEquals(0, sigpipes.value, "SIGPIPEs raised by the goodbye to a peer that has gone")
            } finally {
                signal(SIGPIPE, previous)
            }
        }
}

/** One TLS handshake in this process, then a reset (SO_LINGER 0) or a plain close in place of any byte. */
private class ResettingTlsServer {
    private val stem = "/tmp/reset-tls-server-${getpid()}"
    private val context = SSL_CTX_new(TLS_server_method()) ?: error("SSL_CTX_new failed")
    private val listener = socket(AF_INET, SOCK_STREAM, 0).also { check(it >= 0) { "socket() failed" } }
    val port: Int

    init {
        writeFile("$stem.crt", AlpnTestCertificate.CERT_PEM)
        writeFile("$stem.key", AlpnTestCertificate.KEY_PEM)
        check(SSL_CTX_use_certificate_file(context, "$stem.crt", SSL_FILETYPE_PEM) == 1) { "certificate not loaded" }
        check(SSL_CTX_use_PrivateKey_file(context, "$stem.key", SSL_FILETYPE_PEM) == 1) { "key not loaded" }
        port =
            memScoped {
                val address = alloc<sockaddr_in>()
                memset(address.ptr, 0, sizeOf<sockaddr_in>().convert())
                address.sin_family = AF_INET.convert()
                address.sin_addr.s_addr = 0x0100007Fu // 127.0.0.1, little-endian host
                check(bind(listener, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0) { "bind() failed" }
                check(listen(listener, 1) == 0) { "listen() failed" }
                val length = alloc<socklen_tVar>()
                length.value = sizeOf<sockaddr_in>().convert()
                getsockname(listener, address.ptr.reinterpret(), length.ptr)
                val p = address.sin_port.toInt()
                ((p and 0xFF) shl 8) or ((p shr 8) and 0xFF)
            }
    }

    /** Blocks this thread for one client: completes its handshake, then closes with a reset. */
    fun acceptHandshakeAndReset() = acceptHandshake(reset = true)

    /** Blocks this thread for one client: completes its handshake, then closes (a FIN, no close_notify). */
    fun acceptHandshakeAndClose() = acceptHandshake(reset = false)

    private fun acceptHandshake(reset: Boolean) {
        val peer = accept(listener, null, null)
        check(peer >= 0) { "accept() failed" }
        val ssl = SSL_new(context) ?: error("SSL_new failed")
        try {
            check(ssl_set_fd_nosignal(ssl, peer) == 1) { "the socket was not attached to TLS" }
            check(SSL_accept(ssl) == 1) { "the handshake failed" }
        } finally {
            SSL_free(ssl)
            if (reset) {
                memScoped {
                    val abort = alloc<linger>()
                    abort.l_onoff = 1
                    abort.l_linger = 0
                    setsockopt(peer, SOL_SOCKET, SO_LINGER, abort.ptr, sizeOf<linger>().convert())
                }
            }
            platform.posix.close(peer)
        }
    }

    fun close() {
        platform.posix.close(listener)
        SSL_CTX_free(context)
        remove("$stem.crt")
        remove("$stem.key")
    }

    private fun writeFile(
        path: String,
        text: String,
    ) {
        val file = fopen(path, "w") ?: error("cannot write $path")
        fputs(text, file)
        fclose(file)
    }
}
