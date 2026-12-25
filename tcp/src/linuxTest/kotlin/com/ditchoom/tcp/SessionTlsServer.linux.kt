@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.tcp.linux.SSL_CTX
import com.ditchoom.tcp.linux.SSL_CTX_free
import com.ditchoom.tcp.linux.SSL_CTX_new
import com.ditchoom.tcp.linux.SSL_CTX_set_alpn_select_cb
import com.ditchoom.tcp.linux.SSL_CTX_set_max_proto_version
import com.ditchoom.tcp.linux.SSL_CTX_set_min_proto_version
import com.ditchoom.tcp.linux.SSL_CTX_use_PrivateKey_file
import com.ditchoom.tcp.linux.SSL_CTX_use_certificate_file
import com.ditchoom.tcp.linux.SSL_FILETYPE_PEM
import com.ditchoom.tcp.linux.SSL_accept
import com.ditchoom.tcp.linux.SSL_free
import com.ditchoom.tcp.linux.SSL_new
import com.ditchoom.tcp.linux.SSL_read
import com.ditchoom.tcp.linux.SSL_session_reused
import com.ditchoom.tcp.linux.SSL_shutdown
import com.ditchoom.tcp.linux.SSL_write
import com.ditchoom.tcp.linux.TLS_server_method
import com.ditchoom.tcp.linux.ssl_set_fd_nosignal
import com.ditchoom.transport.tls.TlsVersion
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import platform.posix.AF_INET
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_REUSEADDR
import platform.posix.accept
import platform.posix.bind
import platform.posix.getpid
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.memset
import platform.posix.remove
import platform.posix.setsockopt
import platform.posix.shutdown
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import kotlin.random.Random

internal actual suspend fun startSessionTlsServer(
    version: TlsVersion,
    alpn: List<String>,
): SessionTlsServer = OpenSslSessionServer(version, alpn)

internal actual fun reconnectsOver(version: TlsVersion): Reconnects = Reconnects.Resumed

/** One server context behind two listeners. */
private class OpenSslSessionServer(
    version: TlsVersion,
    alpn: List<String>,
) : SessionTlsServer {
    private val stem = "/tmp/session-tls-server-${getpid()}-${Random.nextLong().toULong()}"
    private val context: CPointer<SSL_CTX> = SSL_CTX_new(TLS_server_method()) ?: error("SSL_CTX_new failed")
    private val supported = if (alpn.isEmpty()) null else wireList(alpn)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val listeners = ArrayList<Int>()
    override val port: Int
    override val otherPort: Int

    init {
        writeFile("$stem.crt", AlpnTestCertificate.CERT_PEM)
        writeFile("$stem.key", AlpnTestCertificate.KEY_PEM)
        check(SSL_CTX_use_certificate_file(context, "$stem.crt", SSL_FILETYPE_PEM) == 1) { "certificate not loaded" }
        check(SSL_CTX_use_PrivateKey_file(context, "$stem.key", SSL_FILETYPE_PEM) == 1) { "key not loaded" }
        check(SSL_CTX_set_min_proto_version(context, version.wire.convert()) == 1)
        check(SSL_CTX_set_max_proto_version(context, version.wire.convert()) == 1)
        if (supported != null) SSL_CTX_set_alpn_select_cb(context, staticCFunction(::selectAlpn), supported)
        port = listen()
        otherPort = listen()
    }

    private fun listen(): Int =
        memScoped {
            val listener = socket(AF_INET, SOCK_STREAM, 0).also { check(it >= 0) { "socket() failed" } }
            // Where this side closes a connection first, its port waits out the connection's end; Linux lets another listener take the port
            // meanwhile only when both asked for it.
            val on = alloc<IntVar>()
            on.value = 1
            check(setsockopt(listener, SOL_SOCKET, SO_REUSEADDR, on.ptr, sizeOf<IntVar>().convert()) == 0) { "SO_REUSEADDR failed" }
            val address = alloc<sockaddr_in>()
            memset(address.ptr, 0, sizeOf<sockaddr_in>().convert())
            address.sin_family = AF_INET.convert()
            address.sin_addr.s_addr = 0x0100007Fu // 127.0.0.1, little-endian host
            check(bind(listener, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0) { "bind() failed" }
            check(listen(listener, 16) == 0) { "listen() failed" }
            val length = alloc<socklen_tVar>()
            length.value = sizeOf<sockaddr_in>().convert()
            getsockname(listener, address.ptr.reinterpret(), length.ptr)
            listeners += listener
            scope.launch {
                while (true) {
                    val peer = accept(listener, null, null)
                    if (peer < 0) break
                    scope.launch { answer(peer) }
                }
            }
            val p = address.sin_port.toInt()
            ((p and 0xFF) shl 8) or ((p shr 8) and 0xFF)
        }

    private fun answer(peer: Int) {
        val ssl = SSL_new(context) ?: error("SSL_new failed")
        try {
            check(ssl_set_fd_nosignal(ssl, peer) == 1) { "the socket was not attached to TLS" }
            if (SSL_accept(ssl) != 1) return
            val saw = if (SSL_session_reused(ssl) == 1) HandshakeSeen.Resumed else HandshakeSeen.Full
            memScoped {
                val chunk = allocArray<ByteVar>(1024)
                while (SSL_read(ssl, chunk, 1024) > 0) SSL_write(ssl, saw.name.cstr.getPointer(this), saw.name.length)
            }
            SSL_shutdown(ssl)
        } finally {
            SSL_free(ssl)
            platform.posix.close(peer)
        }
    }

    override suspend fun close() {
        listeners.forEach { shutdown(it, SHUT_RDWR) }
        // Every client is closed by now, so each thread ends by itself: the context outlives them all, and so do the listeners'
        // numbers, which a thread still on its way into accept() would otherwise take up again as another server's.
        val threads = scope.coroutineContext.job.children
        threads.forEach { it.join() }
        listeners.forEach { platform.posix.close(it) }
        SSL_CTX_free(context)
        supported?.let { nativeHeap.free(it.rawValue) }
        remove("$stem.crt")
        remove("$stem.key")
    }
}

/** OpenSSL checks the certificate against the name as given. */
internal actual fun underscoreNameCheckedBy(): UnderscoreName = UnderscoreName.CheckedAsAnyOther
