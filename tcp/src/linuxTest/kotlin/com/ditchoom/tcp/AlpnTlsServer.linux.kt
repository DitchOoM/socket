@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.tcp.linux.OPENSSL_NPN_NEGOTIATED
import com.ditchoom.tcp.linux.SSL
import com.ditchoom.tcp.linux.SSL_CTX
import com.ditchoom.tcp.linux.SSL_CTX_free
import com.ditchoom.tcp.linux.SSL_CTX_new
import com.ditchoom.tcp.linux.SSL_CTX_set_alpn_select_cb
import com.ditchoom.tcp.linux.SSL_CTX_use_PrivateKey_file
import com.ditchoom.tcp.linux.SSL_CTX_use_certificate_file
import com.ditchoom.tcp.linux.SSL_ERROR_ZERO_RETURN
import com.ditchoom.tcp.linux.SSL_FILETYPE_PEM
import com.ditchoom.tcp.linux.SSL_TLSEXT_ERR_ALERT_FATAL
import com.ditchoom.tcp.linux.SSL_TLSEXT_ERR_OK
import com.ditchoom.tcp.linux.SSL_accept
import com.ditchoom.tcp.linux.SSL_free
import com.ditchoom.tcp.linux.SSL_get_error
import com.ditchoom.tcp.linux.SSL_new
import com.ditchoom.tcp.linux.SSL_read
import com.ditchoom.tcp.linux.SSL_select_next_proto
import com.ditchoom.tcp.linux.SSL_shutdown
import com.ditchoom.tcp.linux.SSL_write
import com.ditchoom.tcp.linux.TLS_server_method
import com.ditchoom.tcp.linux.ssl_set_fd_nosignal
import com.ditchoom.transport.ApplicationProtocol
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import platform.posix.AF_INET
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_STREAM
import platform.posix.accept
import platform.posix.bind
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getpid
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.memcpy
import platform.posix.memset
import platform.posix.remove
import platform.posix.shutdown
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import kotlin.random.Random

/** An OpenSSL server in this process; its ALPN callback answers an offer it shares nothing with by `no_application_protocol`. */
internal actual suspend fun startAlpnTlsServer(
    alpn: ServerAlpn,
    ends: ServerEnds,
): AlpnTlsServer = OpenSslAlpnServer(alpn, ends)

private class OpenSslAlpnServer(
    alpn: ServerAlpn,
    private val ends: ServerEnds,
) : AlpnTlsServer {
    private val stem = "/tmp/alpn-tls-server-${getpid()}-${Random.nextLong().toULong()}"
    private val context: CPointer<SSL_CTX> = SSL_CTX_new(TLS_server_method()) ?: error("SSL_CTX_new failed")

    /** The server's protocols in ALPN wire form, after two octets holding its length; the callback's argument. */
    private val supported = (alpn as? ServerAlpn.Supports)?.let { wireList(it.protocols) }
    private val listener = socket(AF_INET, SOCK_STREAM, 0).also { check(it >= 0) { "socket() failed" } }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val accepting: Job
    override val port: Int

    init {
        writeFile("$stem.crt", AlpnTestCertificate.CERT_PEM)
        writeFile("$stem.key", AlpnTestCertificate.KEY_PEM)
        check(SSL_CTX_use_certificate_file(context, "$stem.crt", SSL_FILETYPE_PEM) == 1) { "certificate not loaded" }
        check(SSL_CTX_use_PrivateKey_file(context, "$stem.key", SSL_FILETYPE_PEM) == 1) { "key not loaded" }
        if (supported != null) SSL_CTX_set_alpn_select_cb(context, staticCFunction(::selectAlpn), supported)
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
        accepting =
            scope.launch {
                while (true) {
                    val peer = accept(listener, null, null)
                    if (peer < 0) break
                    scope.launch { echo(peer) }
                }
            }
    }

    private fun echo(peer: Int) {
        val ssl = SSL_new(context)
        if (ssl == null) {
            platform.posix.close(peer)
            return
        }
        try {
            check(ssl_set_fd_nosignal(ssl, peer) == 1) { "the socket was not attached to TLS" }
            if (SSL_accept(ssl) != 1) return
            memScoped {
                val chunk = allocArray<ByteVar>(1024)
                while (true) {
                    val read = SSL_read(ssl, chunk, 1024)
                    if (read <= 0) {
                        if (SSL_get_error(ssl, read) == SSL_ERROR_ZERO_RETURN) {
                            SSL_write(ssl, TLS_SERVER_TRAILER.cstr.getPointer(this), TLS_SERVER_TRAILER.length)
                        }
                        break
                    }
                    if (SSL_write(ssl, chunk, read) <= 0) break
                    if (ends == ServerEnds.AfterTheFirstEcho) break
                }
            }
            SSL_shutdown(ssl)
        } finally {
            SSL_free(ssl)
            platform.posix.close(peer)
        }
    }

    override suspend fun close() {
        // The accepting thread is gone before the listener's number is: a thread still on its way into accept() would take it up
        // again as the next server's listener, and that server's client would wait on a peer nobody serves.
        shutdown(listener, SHUT_RDWR)
        accepting.join()
        platform.posix.close(listener)
        scope.cancel()
        SSL_CTX_free(context)
        supported?.let { nativeHeap.free(it.rawValue) }
        remove("$stem.crt")
        remove("$stem.key")
    }
}

internal fun writeFile(
    path: String,
    text: String,
) {
    val file = fopen(path, "w") ?: error("cannot write $path")
    fputs(text, file)
    fclose(file)
}

/** [protocols] as an ALPN list (each name's octets after one length octet), after its own length in two octets. */
internal fun wireList(protocols: List<String>): CPointer<UByteVar> {
    val octets = protocols.sumOf { 1 + ApplicationProtocol(it).octets }
    val wire = nativeHeap.allocArray<UByteVar>(2 + octets)
    wire[0] = (octets shr 8).toUByte()
    wire[1] = octets.toUByte()
    var at = 2
    memScoped {
        for (name in protocols) {
            val length = ApplicationProtocol(name).octets
            wire[at++] = length.toUByte()
            memcpy(wire + at, name.cstr.getPointer(this), length.convert())
            at += length
        }
    }
    return wire
}

/** Picks the first of the server's protocols the client offered; none in common is the fatal alert. */
internal fun selectAlpn(
    @Suppress("UNUSED_PARAMETER") ssl: CPointer<SSL>?,
    out: CPointer<CPointerVar<UByteVar>>?,
    outLength: CPointer<UByteVar>?,
    offered: CPointer<UByteVar>?,
    offeredLength: UInt,
    argument: COpaquePointer?,
): Int {
    val supported = argument!!.reinterpret<UByteVar>()
    val octets = (supported[0].toInt() shl 8) or supported[1].toInt()
    val result = SSL_select_next_proto(out, outLength, supported + 2, octets.convert(), offered, offeredLength)
    return if (result == OPENSSL_NPN_NEGOTIATED) SSL_TLSEXT_ERR_OK else SSL_TLSEXT_ERR_ALERT_FATAL
}

internal actual val tlsWriteShutdown: WriteShutdown = WriteShutdown.Sent

internal actual val tlsTruncation: TlsTruncation = TlsTruncation.Reported

internal actual val identitiesArePkcs12Only: Boolean = false

/** Whether closing a server ends the connections it accepted: Node destroys them with the server, every other platform keeps them. */
internal actual val serverCloseEndsAccepted: Boolean = false
