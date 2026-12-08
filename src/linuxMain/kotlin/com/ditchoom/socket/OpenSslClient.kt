package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.socket.linux.*
import kotlinx.cinterop.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.TimeSource

/** What OpenSSL waits for before it can go on. */
internal enum class TlsWant { Readable, Writable }

/** How a wait for the socket ended; one a close ended throws instead. */
internal enum class TlsWaited { Ready, TimedOut }

/** How a TLS client waits for its socket: an io_uring poll, or a seat on an owned loop. */
internal fun interface TlsWaits {
    /** Suspends until the socket is ready for [want] or [within] passed; throws [SocketClosedException] once it is closed. */
    suspend fun await(
        lane: SocketDescriptor.Lane,
        want: TlsWant,
        within: Duration,
    ): TlsWaited
}

/**
 * An OpenSSL client on a non-blocking socket whose descriptor its caller holds open across every call here: the
 * handshake, one read or write at a time each way, the close_notify. [free] once nobody is inside.
 */
@OptIn(ExperimentalForeignApi::class, InternalSocketApi::class)
internal class OpenSslClient(
    private val config: TlsConfig,
    private val waits: TlsWaits,
) {
    private var sslCtx: CPointer<SSL_CTX>? = null
    private var ssl: CPointer<SSL>? = null

    /**
     * One OpenSSL call at a time, with the look at why it did not finish: the connection is one state, and a read and a
     * write in it at once report each other's outcome. Held for a call that never blocks, never for a wait.
     */
    private val turn = Mutex()

    /** The CA certificates the context trusts, as [loadTrust] found them; reported when a chain is refused. */
    private var trustStore: TrustStoreUsed = TrustStoreUsed.NotReported

    /** The client's handshake on the connected, non-blocking [fd]; throws typed when it fails or [timeout] passes. */
    suspend fun handshake(
        fd: Int,
        hostname: String,
        timeout: Duration,
    ): TlsHandshake {
        // Initialize OpenSSL (1.1.0+ auto-initializes, but explicit init is safe)
        OPENSSL_init_ssl(0u, null)

        // Create SSL context
        val method = TLS_client_method() ?: throw SSLProtocolException("Failed to get TLS method")
        sslCtx = SSL_CTX_new(method) ?: throw SSLProtocolException("Failed to create SSL context")

        trustStore = loadTrust(sslCtx)

        // Configure certificate verification based on TlsConfig
        // Enable peer verification by default, disable only if TlsConfig specifies insecure mode
        val verifyCertificates = config.verifyCertificates && !config.allowSelfSigned
        ssl_ctx_set_verify_peer(sslCtx, if (verifyCertificates) 1 else 0)

        // Create SSL connection
        ssl = SSL_new(sslCtx) ?: throw SSLProtocolException("Failed to create SSL object")

        // Set hostname for SNI
        ssl_set_hostname(ssl, hostname)

        // Enforce SAN/hostname matching when verifyHostname is on. Without this,
        // SSL_VERIFY_PEER only checks the chain — a trusted cert with a SAN
        // that doesn't cover the connected host still completes the handshake,
        // which JVM, Apple, and JS all reject by default. The C wrapper picks
        // between X509_VERIFY_PARAM_set1_host (DNS) and …set1_ip_asc (IP) by
        // probing with inet_pton; see LinuxSockets.def.
        if (config.verifyHostname) {
            if (ssl_set_verify_host(ssl, hostname) != 1) {
                throw SSLProtocolException(
                    "Failed to configure hostname verification for '$hostname'",
                )
            }
        }

        val offer = config.applicationProtocols
        if (offer.isNotEmpty() && setAlpnOffer(offer) != 0) {
            throw SSLProtocolException("Failed to configure the ALPN offer $offer")
        }

        // Attach socket to SSL: its writes send with MSG_NOSIGNAL, so a reset peer is an error, not SIGPIPE.
        if (ssl_set_fd_nosignal(ssl, fd) != 1) throw SSLProtocolException("Failed to attach the socket to TLS")

        performTlsHandshake(hostname, timeout)
        return TlsHandshake(alpnSettled(), TlsVersion.ofWire(SSL_version(ssl)))
    }

    /** Offers [offer] in ALPN's wire form: each name's UTF-8 octets after one length octet. 0 on success. */
    private fun setAlpnOffer(offer: List<ApplicationProtocol>): Int =
        memScoped {
            var total = 0
            for (protocol in offer) total += 1 + protocol.octets
            val wire = allocArray<UByteVar>(total)
            var at = 0
            for (protocol in offer) {
                wire[at++] = protocol.octets.toUByte()
                memcpy(wire + at, protocol.name.cstr.getPointer(this), protocol.octets.convert())
                at += protocol.octets
            }
            SSL_set_alpn_protos(ssl, wire, total.convert())
        }

    /** The answer to the offer: the protocol the server picked, which OpenSSL has checked was offered. */
    private fun alpnSettled(): ProtocolNegotiation =
        memScoped {
            val picked = alloc<CPointerVar<UByteVar>>()
            val length = alloc<UIntVar>()
            SSL_get0_alpn_selected(ssl, picked.ptr, length.ptr)
            val octets = length.value.toInt()
            val name = picked.value
            if (octets == 0 || name == null) {
                config.noneAgreed()
            } else {
                val terminated = allocArray<ByteVar>(octets + 1)
                memcpy(terminated, name, octets.convert())
                terminated[octets] = 0
                config.agreedOn(terminated.toKString())
            }
        }

    /**
     * Loops on SSL_connect(), waiting for the socket on WANT_READ/WANT_WRITE.
     */
    private suspend fun performTlsHandshake(
        hostname: String,
        timeout: Duration,
    ) {
        val mark = TimeSource.Monotonic.markNow()

        while (true) {
            val result = SSL_connect(ssl)
            if (result == 1) {
                // Handshake complete
                return
            }

            val error = SSL_get_error(ssl, result)
            when (error) {
                SSL_ERROR_WANT_READ, SSL_ERROR_WANT_WRITE ->
                    when (waits.await(SocketDescriptor.Lane.Read, wantOf(error), timeout - mark.elapsedNow())) {
                        TlsWaited.Ready -> Unit
                        TlsWaited.TimedOut -> throw SSLHandshakeFailedException(Exception("TLS handshake timed out"))
                    }
                else -> {
                    if (ssl_peer_refused_alpn() != 0) {
                        val detail = getOpenSSLError()
                        throw NoApplicationProtocolException(config.applicationProtocols, Exception(detail))
                    }
                    val verify = SSL_get_verify_result(ssl)
                    if (verify != X509_V_OK.convert<Long>()) {
                        val rejection =
                            ServerCertificateRejection.ChainNotVerified(
                                serverName = hostname,
                                verdict = verdictOf(verify),
                                trustStore = trustStore,
                                chain = presentedChain(ssl),
                            )
                        throw ServerCertificateRejectedException(rejection)
                    }
                    val errorStr = getOpenSSLError()
                    throw SSLHandshakeFailedException(Exception("SSL handshake failed: $errorStr (error=$error)"))
                }
            }
        }
    }

    private fun wantOf(error: Int): TlsWant = if (error == SSL_ERROR_WANT_WRITE) TlsWant.Writable else TlsWant.Readable

    /** Decrypted bytes into [ptr], never none but at the peer's close_notify: 0. */
    suspend fun read(
        ptr: CPointer<ByteVar>,
        size: Int,
        timeout: Duration,
    ): Int {
        val mark = TimeSource.Monotonic.markNow()
        while (true) {
            val want =
                turn.withLock {
                    val result = SSL_read(ssl, ptr, size)
                    if (result > 0) return result
                    val failure = errno
                    when (SSL_get_error(ssl, result)) {
                        SSL_ERROR_WANT_READ -> TlsWant.Readable
                        SSL_ERROR_WANT_WRITE -> TlsWant.Writable
                        // The peer's close_notify ends reads only: this side may still write, until it closes.
                        SSL_ERROR_ZERO_RETURN -> return 0
                        // The socket itself: its end with no close_notify before it (a read of 0), or its error.
                        SSL_ERROR_SYSCALL ->
                            throw if (result == 0) SocketClosedException.EndUnconfirmed() else mapErrnoToException(failure, "recv")
                        else -> throw SSLProtocolException("SSL read error: ${getOpenSSLError()}")
                    }
                }
            when (waits.await(SocketDescriptor.Lane.Read, want, timeout - mark.elapsedNow())) {
                TlsWaited.Ready -> Unit
                TlsWaited.TimedOut -> throw SocketTimeoutException(TimeoutContext.Read(timeout), LocalStall.Unsupported)
            }
        }
    }

    /** Writes [buffer]'s remaining bytes, or some, and moves its position past them: how many. */
    suspend fun write(
        buffer: ReadBuffer,
        timeout: Duration,
    ): Int {
        val remaining = buffer.remaining()
        if (remaining == 0) return 0
        val native = buffer.nativeMemoryAccess
        val managed = buffer.managedMemoryAccess
        val sent =
            when {
                native != null -> write((native.nativeAddress + buffer.position()).toCPointer()!!, remaining, timeout)
                managed != null ->
                    managed.backingArray.usePinned {
                        write(it.addressOf(managed.arrayOffset + buffer.position()), remaining, timeout)
                    }
                else -> writeStaged(buffer, remaining, timeout)
            }
        buffer.position(buffer.position() + sent)
        return sent
    }

    /** A slice or composite buffer: staged, read by index, so its position moves once and only past bytes sent. */
    private suspend fun writeStaged(
        buffer: ReadBuffer,
        remaining: Int,
        timeout: Duration,
    ): Int {
        val scratch = BufferFactory.deterministic().allocate(remaining)
        try {
            val start = buffer.position()
            val address = scratch.nativeMemoryAccess!!.nativeAddress
            for (i in 0 until remaining) UnsafeMemory.putByte(address + i, buffer[start + i])
            return write(address.toCPointer()!!, remaining, timeout)
        } finally {
            scratch.freeNativeMemory()
        }
    }

    private suspend fun write(
        ptr: CPointer<ByteVar>,
        size: Int,
        timeout: Duration,
    ): Int {
        val mark = TimeSource.Monotonic.markNow()
        while (true) {
            val want =
                turn.withLock {
                    val result = SSL_write(ssl, ptr, size)
                    if (result > 0) return result
                    wantOr(result, "write")
                }
            when (waits.await(SocketDescriptor.Lane.Write, want, timeout - mark.elapsedNow())) {
                TlsWaited.Ready -> Unit
                TlsWaited.TimedOut -> throw SocketTimeoutException(TimeoutContext.Write(timeout), LocalStall.Unsupported)
            }
        }
    }

    /** Sends close_notify, waiting for the socket to take it; the peer's own is not awaited (reads see it). */
    suspend fun sendCloseNotify() {
        while (true) {
            val want =
                turn.withLock {
                    val result = SSL_shutdown(ssl)
                    if (result >= 0) return
                    wantOr(result, "shutdown")
                }
            waits.await(SocketDescriptor.Lane.Write, want, Duration.INFINITE)
        }
    }

    /** What a [call] that answered [result] waits for, or its failure. On the thread that called: OpenSSL keeps errors per thread. */
    private fun wantOr(
        result: Int,
        call: String,
    ): TlsWant =
        when (SSL_get_error(ssl, result)) {
            SSL_ERROR_WANT_READ -> TlsWant.Readable
            SSL_ERROR_WANT_WRITE -> TlsWant.Writable
            else -> throw SSLProtocolException("SSL $call error: ${getOpenSSLError()}")
        }

    /** Once, while the descriptor is open and nobody is inside: a last close_notify, unwaited, then the memory. */
    fun free() {
        ssl?.let {
            SSL_shutdown(it)
            SSL_free(it)
            ssl = null
        }
        sslCtx?.let {
            SSL_CTX_free(it)
            sslCtx = null
        }
    }
}
