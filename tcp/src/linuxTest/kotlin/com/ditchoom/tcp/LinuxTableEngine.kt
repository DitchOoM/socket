@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.tcp.linux.SSL_CTX
import com.ditchoom.tcp.linux.SSL_CTX_free
import com.ditchoom.tcp.linux.SSL_CTX_new
import com.ditchoom.tcp.linux.SSL_CTX_set_max_proto_version
import com.ditchoom.tcp.linux.SSL_CTX_set_min_proto_version
import com.ditchoom.tcp.linux.SSL_CTX_set_session_id_context
import com.ditchoom.tcp.linux.SSL_CTX_set_verify
import com.ditchoom.tcp.linux.SSL_VERIFY_PEER
import com.ditchoom.tcp.linux.SSL_accept
import com.ditchoom.tcp.linux.SSL_free
import com.ditchoom.tcp.linux.SSL_new
import com.ditchoom.tcp.linux.SSL_read
import com.ditchoom.tcp.linux.SSL_session_reused
import com.ditchoom.tcp.linux.SSL_write
import com.ditchoom.tcp.linux.TLS_server_method
import com.ditchoom.tcp.linux.ssl_peer_certificate_count
import com.ditchoom.tcp.linux.ssl_set_fd_nosignal
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TlsVersion
import com.ditchoom.trusttable.TABLE_HOST
import com.ditchoom.trusttable.TableAnswer
import com.ditchoom.trusttable.TableIdentity
import com.ditchoom.trusttable.TrustTableEngine
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.UByteVar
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
import kotlinx.coroutines.SupervisorJob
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
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

internal fun LinuxEngine.client(
    config: TcpConfig,
    contexts: LinuxTlsContexts,
): TcpClientConnection =
    when (this) {
        LinuxEngine.Epoll -> EpollTcpClientConnection(config, NetworkBinding.DefaultRoute, contexts)
        LinuxEngine.Ring -> LinuxTcpConnection(config, contexts)
    }

internal fun pemIdentity(
    chain: String,
    key: String,
): TlsIdentity =
    TlsIdentity.Pem(
        BufferFactory.Default.wrap(chain.encodeToByteArray()),
        BufferFactory.Default.wrap(key.encodeToByteArray()),
    )

/**
 * BoringSSL's server on a loopback port, one connection at a time: it sends all of a chain, linked or not, resumes sessions, asks for a client
 * certificate and accepts any, and answers a byte with `r` on a resumed connection and `f` on another.
 */
internal class ChainServer(
    identity: TlsIdentity,
    version: TlsVersion,
) {
    val clientCertificatesSeen = AtomicInt(0)
    private val context: CPointer<SSL_CTX> = SSL_CTX_new(TLS_server_method()) ?: error("SSL_CTX_new failed")
    private val listener = socket(AF_INET, SOCK_STREAM, 0).also { check(it >= 0) { "socket() failed" } }
    val port: Int

    init {
        useIdentity(identity, context, null)
        check(SSL_CTX_set_min_proto_version(context, version.wire.convert()) == 1)
        check(SSL_CTX_set_max_proto_version(context, version.wire.convert()) == 1)
        SSL_CTX_set_verify(context, SSL_VERIFY_PEER, staticCFunction { _, _ -> 1 })
        port =
            memScoped {
                check(SSL_CTX_set_session_id_context(context, "table".cstr.getPointer(this).reinterpret<UByteVar>(), 5.convert()) == 1)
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
    }

    private val serving =
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            while (true) {
                val peer = accept(listener, null, null)
                if (peer < 0) break
                serve(peer)
            }
        }

    private fun serve(peer: Int) {
        val ssl = SSL_new(context) ?: error("SSL_new failed")
        try {
            check(ssl_set_fd_nosignal(ssl, peer) == 1) { "the socket was not attached to TLS" }
            val shaken = SSL_accept(ssl) == 1
            if (ssl_peer_certificate_count(ssl) > 0) clientCertificatesSeen.incrementAndFetch().let { }
            if (!shaken) return
            memScoped {
                val chunk = allocArray<ByteVar>(16)
                if (SSL_read(ssl, chunk, 16) > 0) SSL_write(ssl, (if (SSL_session_reused(ssl) == 1) "r" else "f").cstr.getPointer(this), 1)
                // Until the client has left, so that nothing it sent is met by a reset.
                while (SSL_read(ssl, chunk, 16) > 0) Unit
            }
        } finally {
            SSL_free(ssl)
            platform.posix.close(peer)
        }
    }

    suspend fun close() {
        shutdown(listener, SHUT_RDWR)
        serving.join()
        platform.posix.close(listener)
        SSL_CTX_free(context)
    }
}

/** A byte each way, so that the ticket of TLS 1.3 has come and the server is past the client's certificate. */
internal suspend fun TcpClientConnection.exchange(
    host: String,
    port: Int,
): HandshakeSeen =
    try {
        open(loopbackDialAs(host, port))
        write { writeText("h") }.orThrow()
        if (readString(deadline = 10.seconds) == "r") HandshakeSeen.Resumed else HandshakeSeen.Full
    } finally {
        close()
    }

/** TLS over TCP on native Linux in the table of server checks: the client of one [engine] against a [ChainServer]. */
internal class LinuxTableEngine(
    private val engine: LinuxEngine,
    private val version: TlsVersion,
    private val presentsAClientCertificate: Boolean = false,
    private val contexts: LinuxTlsContexts = LinuxTlsContexts(),
) : TrustTableEngine {
    val opened = AtomicInt(0)
    val clientCertificatesSeen = AtomicInt(0)

    override suspend fun serving(
        identity: TableIdentity,
        block: suspend (port: Int) -> Unit,
    ) {
        val server = ChainServer(pemIdentity(identity.chainPem, identity.keyPem), version)
        try {
            block(server.port)
        } finally {
            server.close()
            clientCertificatesSeen.addAndFetch(server.clientCertificatesSeen.load()).let { }
        }
    }

    override suspend fun dial(
        port: Int,
        check: CertificateCheck,
    ): TableAnswer {
        val tls = TlsConfig.Default.withCertificateCheck(check)
        val config = anyNameIsLoopback(if (presentsAClientCertificate) tls.withClientIdentity(testServerIdentity()) else tls)
        return try {
            engine.client(config, contexts).exchange(TABLE_HOST, port).let { }
            opened.incrementAndFetch().let { }
            TableAnswer.Opens
        } catch (e: TransportException) {
            val why = NotOpened(e.failure as TransportFailure, Dialed.Target(Dial(TABLE_HOST, port)))
            if (why is Untrusted) TableAnswer.of(why.why) else fail("$check: $why")
        }
    }
}
