@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.tcp.linux.SSL_CTX
import com.ditchoom.tcp.linux.SSL_CTX_free
import com.ditchoom.tcp.linux.SSL_CTX_new
import com.ditchoom.tcp.linux.SSL_CTX_set_max_proto_version
import com.ditchoom.tcp.linux.SSL_CTX_set_min_proto_version
import com.ditchoom.tcp.linux.SSL_CTX_set_verify
import com.ditchoom.tcp.linux.SSL_VERIFY_PEER
import com.ditchoom.tcp.linux.SSL_accept
import com.ditchoom.tcp.linux.SSL_free
import com.ditchoom.tcp.linux.SSL_new
import com.ditchoom.tcp.linux.SSL_read
import com.ditchoom.tcp.linux.SSL_shutdown
import com.ditchoom.tcp.linux.SSL_write
import com.ditchoom.tcp.linux.TLS_server_method
import com.ditchoom.tcp.linux.ssl_peer_certificate_count
import com.ditchoom.tcp.linux.ssl_set_fd_nosignal
import com.ditchoom.transport.tls.TlsVersion
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import platform.posix.AF_INET
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_STREAM
import platform.posix.accept
import platform.posix.bind
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.memset
import platform.posix.shutdown
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar

internal actual suspend fun startAskingTlsServer(version: TlsVersion): AskingTlsServer = BoringSslAskingServer(version)

internal actual val clientCertificateOver: ClientCertificateOver = ClientCertificateOver.Tls12AndTls13

/** One connection at a time. */
private class BoringSslAskingServer(
    version: TlsVersion,
) : AskingTlsServer {
    private val context: CPointer<SSL_CTX> = SSL_CTX_new(TLS_server_method()) ?: error("SSL_CTX_new failed")
    private val listener = socket(AF_INET, SOCK_STREAM, 0).also { check(it >= 0) { "socket() failed" } }
    private val ended = Channel<ClientCertificateSeen>(Channel.UNLIMITED)
    private val serving: Job
    override val port: Int

    init {
        useIdentity(testServerIdentity(), context, null)
        check(SSL_CTX_set_min_proto_version(context, version.wire.convert()) == 1)
        check(SSL_CTX_set_max_proto_version(context, version.wire.convert()) == 1)
        SSL_CTX_set_verify(context, SSL_VERIFY_PEER, staticCFunction { _, _ -> 1 })
        port =
            memScoped {
                val address = alloc<sockaddr_in>()
                memset(address.ptr, 0, sizeOf<sockaddr_in>().convert())
                address.sin_family = AF_INET.convert()
                address.sin_addr.s_addr = 0x0100007Fu // 127.0.0.1, little-endian host
                check(bind(listener, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0) { "bind() failed" }
                check(listen(listener, 16) == 0) { "listen() failed" }
                val length = alloc<socklen_tVar>()
                length.value = sizeOf<sockaddr_in>().convert()
                getsockname(listener, address.ptr.reinterpret(), length.ptr)
                val p = address.sin_port.toInt()
                ((p and 0xFF) shl 8) or ((p shr 8) and 0xFF)
            }
        serving =
            CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                while (true) {
                    val peer = accept(listener, null, null)
                    if (peer < 0) break
                    ended.trySend(serve(peer))
                }
            }
    }

    private fun serve(peer: Int): ClientCertificateSeen {
        val ssl = SSL_new(context) ?: error("SSL_new failed")
        try {
            check(ssl_set_fd_nosignal(ssl, peer) == 1) { "the socket was not attached to TLS" }
            if (SSL_accept(ssl) == 1) {
                memScoped {
                    val chunk = allocArray<ByteVar>(1024)
                    val answer = HandshakeSeen.Full.name
                    while (SSL_read(ssl, chunk, 1024) > 0) SSL_write(ssl, answer.cstr.getPointer(this), answer.length)
                }
                SSL_shutdown(ssl)
            }
            return if (ssl_peer_certificate_count(ssl) > 0) ClientCertificateSeen.Presented else ClientCertificateSeen.None
        } finally {
            SSL_free(ssl)
            platform.posix.close(peer)
        }
    }

    override suspend fun nextEnded(): ClientCertificateSeen = ended.receive()

    override suspend fun close() {
        // The serving thread is gone before the listener's number is: another server may be given it.
        shutdown(listener, SHUT_RDWR)
        serving.join()
        platform.posix.close(listener)
        SSL_CTX_free(context)
    }
}
