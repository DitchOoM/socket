package com.ditchoom.socket

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadBuffer.Companion.EMPTY_BUFFER
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.unwrapFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Standalone TLS handler using SSLEngine, designed for composition rather than decoration.
 *
 * Takes lambda read/write functions to access the raw TCP socket, enabling:
 * - Independent testing of TLS handshake/wrap/unwrap
 * - No decorator pattern — handler is a field inside the socket base class
 * - Clean lifecycle: created in open() after TCP connect, not at allocate() time
 */
internal class JvmTlsHandler(
    private val config: TlsConfig,
    private val hostname: String?,
    private val port: Int,
    private val rawRead: suspend (BaseJvmBuffer, Duration) -> Int,
    private val rawWrite: suspend (BaseJvmBuffer, Duration) -> Int,
    private val bufferFactory: BufferFactory = BufferFactory.Default,
) {
    private lateinit var engine: SSLEngine

    /** The chain the server presented, kept for a refusal's report; null when the config skips verification. */
    private var recorder: RecordingTrustManager? = null

    /** How [engine]'s offer went out; [EngineAlpn.Absent] when nothing was offered. */
    private var alpnPath: EngineAlpn = EngineAlpn.Absent
    private var overflowEncryptedReadBuffer: BaseJvmBuffer? = null
    val closeTimeout = 1.seconds

    /** What [handshake] settled; read only after it returned. */
    lateinit var settled: TlsHandshake
        private set

    suspend fun handshake(timeout: Duration) {
        // On Dispatchers.IO, never the caller's thread (which may be a UI thread): the first
        // SSLContext.init in a process reads the platform trust store from disk (default trust
        // managers), the entropy source is read to seed the engine's SecureRandom, and beginHandshake
        // builds the ClientHello (random, session id, key share).
        engine =
            withContext(Dispatchers.IO) {
                newClientEngine().also { it.beginHandshake() }
            }
        try {
            doHandshake(timeout)
        } catch (e: javax.net.ssl.SSLHandshakeException) {
            throw alpnRefusal(e) ?: chainRejection(e) ?: SSLHandshakeFailedException(e.message ?: "TLS handshake failed", e)
        } catch (e: javax.net.ssl.SSLException) {
            throw alpnRefusal(e) ?: SSLProtocolException(e.message ?: "TLS error during handshake", e)
        } catch (e: SSLHandshakeFailedException) {
            throw alpnRefusal(e) ?: chainRejection(e) ?: e
        }
        settled = TlsHandshake(negotiation(), jsseVersion(engine.session.protocol))
    }

    /**
     * [failure] as the server's `no_application_protocol` alert (RFC 7301 §3.2), or null when it is another
     * failure. JSSE and Conscrypt type no alert, so the alert's name in their message is what tells it apart.
     */
    private fun alpnRefusal(failure: Throwable): NoApplicationProtocolException? {
        var cause: Throwable? = failure
        while (cause != null) {
            if (cause.message?.contains("no_application_protocol", ignoreCase = true) == true) {
                return NoApplicationProtocolException(config.applicationProtocols, failure)
            }
            cause = cause.cause
        }
        return null
    }

    /** [failure] as a refused certificate chain, or null when it is another failure. Reads the trust store file, so it runs where blocking is allowed. */
    private suspend fun chainRejection(failure: Throwable): ServerCertificateRejectedException? =
        withContext(Dispatchers.IO) {
            JvmChainRejection
                .of(failure, hostname ?: "the peer", recorder?.presented ?: PresentedChain.NotReported)
                ?.let(::ServerCertificateRejectedException)
        }

    private fun negotiation(): ProtocolNegotiation =
        when {
            config.applicationProtocols.isEmpty() -> ProtocolNegotiation.NotOffered
            else ->
                when (val picked = alpnPath.picked(engine)) {
                    // The offer never reached the wire, so the server could not answer it.
                    null -> ProtocolNegotiation.UnsupportedByPlatform
                    // Conscrypt and JSSE both give "" or null for a server that picked none.
                    "" -> ProtocolNegotiation.NotNegotiated
                    else -> config.agreedOn(picked, ::jsseName)
                }
        }

    /** A client-mode [SSLEngine] for [hostname], with SNI and hostname verification set from [config]. */
    private fun newClientEngine(): SSLEngine {
        val context =
            try {
                SSLContext.getInstance("TLSv1.3")
            } catch (e: NoSuchAlgorithmException) {
                SSLContext.getInstance("TLSv1.2")
            }

        recorder = if (config.isInsecure()) null else RecordingTrustManager.systemDefault()
        val trustManagers: Array<TrustManager>? =
            if (config.isInsecure()) {
                arrayOf(InsecureTrustManager())
            } else {
                recorder?.let { arrayOf(it) }
            }

        context.init(null, trustManagers, seededRandom())
        val engine = context.createSSLEngine(hostname, port)
        engine.useClientMode = true

        // SNI + hostname verification must be configured through a single
        // SSLParameters round-trip. Assigning `engine.sslParameters = sslParams`
        // with `serverNames = null` wipes the implicit SNI that
        // createSSLEngine(host, port) sets, which caused handshakes against
        // SNI-strict hosts (example.com, cloudflare.com) to fail. RFC 6066
        // §3 forbids SNI values that look like IP literals, so guard on that
        // when populating serverNames.
        val offer = config.applicationProtocols
        val standardOffer = offer.isNotEmpty() && engineAlpn === EngineAlpn.Standard
        if (hostname != null || standardOffer) {
            val sslParams = engine.sslParameters
            if (hostname != null) {
                if (config.verifyHostname) {
                    sslParams.endpointIdentificationAlgorithm = "HTTPS"
                }
                if (!hostname.isIpLiteral()) {
                    sslParams.serverNames = listOf(SNIHostName(hostname))
                }
            }
            if (standardOffer) {
                sslParams.applicationProtocols = Array(offer.size) { jsseName(offer[it]) }
            }
            engine.sslParameters = sslParams
        }
        alpnPath =
            when {
                offer.isEmpty() -> EngineAlpn.Absent
                engineAlpn is EngineAlpn.Hidden -> engineAlpn.offer(engine, Array(offer.size) { jsseName(offer[it]) })
                else -> engineAlpn
            }
        return engine
    }

    /**
     * The engine's randomness, seeded here (on Dispatchers.IO) and never reading the entropy source
     * again. The engine draws from it on the caller's thread too: a TLS 1.3 NewSessionTicket the
     * server sends after the handshake is consumed in [unwrap] and draws a session id, and a TLS 1.2
     * CBC record sealed in [wrap] draws its IV. With `context.init(…, null)` the engine would use the
     * platform default, which on Linux and macOS is NativePRNG: it re-reads /dev/urandom whenever its
     * small buffer is spent or more than 100 ms old, so those draws were file reads on the caller's
     * thread. The JDK's DRBG (NIST SP 800-90A Hash_DRBG) reads its seed once, when it is first used,
     * and is then pure computation. Android has no "DRBG"; its default (Conscrypt, BoringSSL's
     * RAND_bytes) does no file I/O, so it is used there as is.
     */
    private fun seededRandom(): SecureRandom {
        val random =
            try {
                SecureRandom.getInstance("DRBG")
            } catch (e: NoSuchAlgorithmException) {
                SecureRandom()
            }
        // The first draw instantiates (seeds) a DRBG; make it here, on Dispatchers.IO.
        random.nextLong()
        return random
    }

    /**
     * Encrypts every remaining byte of [plainText] and sends the resulting TLS records, returning the
     * PLAINTEXT bytes consumed — the count the `ByteSink.write` contract reports, since callers resume
     * from the cursor advance. The ciphertext each record adds is drained to the wire by [sendRecord]
     * and never surfaces in the count. A record that produces no ciphertext means the engine cannot
     * make progress, so the write returns the partial count for the caller to resume or report.
     */
    suspend fun wrap(
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): BytesWritten {
        var plaintextConsumed = 0
        while (plainText.hasRemaining()) {
            val record = sendRecord(plainText, timeout)
            plaintextConsumed += record.plaintextConsumed.count
            if (record.ciphertextSent.count == 0) break
        }
        return BytesWritten(plaintextConsumed)
    }

    /**
     * Seals at most one TLS record from [plainText] (none for a handshake message) and writes all of
     * its ciphertext through [rawWrite].
     */
    private suspend fun sendRecord(
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): SentRecord {
        val encrypted = allocateBuffer(engine.session.packetBufferSize)
        try {
            val result =
                try {
                    engine.wrap(plainText.byteBuffer, encrypted.byteBuffer)
                } catch (e: javax.net.ssl.SSLHandshakeException) {
                    throw SSLHandshakeFailedException(e.message ?: "TLS handshake failed", e)
                } catch (e: javax.net.ssl.SSLException) {
                    throw SSLProtocolException(e.message ?: "TLS wrap error", e)
                }
            when (checkNotNull(result.status)) {
                SSLEngineResult.Status.BUFFER_UNDERFLOW ->
                    throw IllegalStateException("SSL Engine Buffer Underflow - wrap")
                SSLEngineResult.Status.BUFFER_OVERFLOW ->
                    throw IllegalStateException("SSL Engine Buffer Overflow - wrap")
                SSLEngineResult.Status.CLOSED,
                SSLEngineResult.Status.OK,
                -> Unit
            }
            encrypted.resetForRead()
            while (encrypted.hasRemaining()) {
                rawWrite(encrypted, timeout)
            }
            return SentRecord(
                plaintextConsumed = BytesWritten(result.bytesConsumed()),
                ciphertextSent = BytesWritten(result.bytesProduced()),
            )
        } finally {
            encrypted.freeIfNeeded()
        }
    }

    suspend fun unwrap(timeout: Duration): ReadBuffer {
        val plainTextReadBuffer = allocateBuffer(engine.session.applicationBufferSize)
        // Loop until we produce application data. TLS 1.3 may send post-handshake
        // messages (e.g. NewSessionTicket) that unwrap to 0 application bytes.
        // We must retry rather than returning empty, which callers treat as EOF.
        while (true) {
            val encryptedReadBuffer =
                overflowEncryptedReadBuffer
                    ?: allocateBuffer(engine.session.packetBufferSize).also {
                        val bytesRead = rawRead(it, timeout)
                        if (bytesRead < 1) {
                            return EMPTY_BUFFER
                        }
                        it.resetForRead()
                    }
            while (encryptedReadBuffer.hasRemaining()) {
                val result =
                    try {
                        engine.unwrap(encryptedReadBuffer.byteBuffer, plainTextReadBuffer.byteBuffer)
                    } catch (e: javax.net.ssl.SSLHandshakeException) {
                        throw SSLHandshakeFailedException(e.message ?: "TLS handshake failed", e)
                    } catch (e: javax.net.ssl.SSLException) {
                        throw SSLProtocolException(e.message ?: "TLS unwrap error", e)
                    }
                when (checkNotNull(result.status)) {
                    SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                        overflowEncryptedReadBuffer = encryptedReadBuffer
                        return slicePlainText(plainTextReadBuffer)
                    }
                    SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                        encryptedReadBuffer.byteBuffer.compactCompat()
                        rawRead(encryptedReadBuffer, timeout)
                        encryptedReadBuffer.resetForRead()
                        overflowEncryptedReadBuffer = encryptedReadBuffer
                    }
                    SSLEngineResult.Status.OK -> {
                        overflowEncryptedReadBuffer = null
                    }
                    SSLEngineResult.Status.CLOSED -> {
                        overflowEncryptedReadBuffer = null
                        return slicePlainText(plainTextReadBuffer)
                    }
                }
            }
            // If we produced application data, return it
            if (plainTextReadBuffer.position() > 0) {
                return slicePlainText(plainTextReadBuffer)
            }
            // No application data produced (e.g. TLS 1.3 NewSessionTicket) — read more
        }
    }

    fun closeOutbound() {
        if (::engine.isInitialized) {
            engine.closeOutbound()
        }
    }

    /** Ends our direction: seals close_notify and sends it through `rawWrite`. [unwrap] goes on until the peer's. */
    suspend fun sendCloseNotify(timeout: Duration) {
        engine.closeOutbound()
        val empty = EMPTY_BUFFER.unwrapFully() as BaseJvmBuffer
        while (!engine.isOutboundDone) {
            if (sendRecord(empty, timeout).ciphertextSent.count == 0) break
        }
    }

    private suspend fun doHandshake(timeout: Duration) {
        var cachedBuffer: BaseJvmBuffer? = null
        val emptyBuffer = EMPTY_BUFFER.unwrapFully() as BaseJvmBuffer
        while (engine.handshakeStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> sendRecord(emptyBuffer, timeout)
                SSLEngineResult.HandshakeStatus.NEED_TASK ->
                    withContext(Dispatchers.IO) { engine.delegatedTask.run() }
                else -> { // UNWRAP + UNWRAP AGAIN
                    val dataRead =
                        if (cachedBuffer != null) {
                            cachedBuffer
                        } else {
                            val plainTextReadBuffer =
                                allocateBuffer(engine.session.applicationBufferSize)
                            rawRead(plainTextReadBuffer, timeout)
                            plainTextReadBuffer.resetForRead()
                            plainTextReadBuffer
                        }
                    val result = engine.unwrap(dataRead.byteBuffer, emptyBuffer.byteBuffer)
                    cachedBuffer =
                        if (dataRead.byteBuffer.hasRemaining()) {
                            dataRead
                        } else {
                            null
                        }
                    when (checkNotNull(result.status)) {
                        SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                            cachedBuffer ?: continue
                            cachedBuffer.byteBuffer.compactCompat()
                            rawRead(cachedBuffer, timeout)
                            cachedBuffer.resetForRead()
                        }
                        SSLEngineResult.Status.BUFFER_OVERFLOW ->
                            throw IllegalStateException("Unwrap Buffer Overflow")
                        SSLEngineResult.Status.CLOSED ->
                            throw IllegalStateException("SSLEngineResult Status Closed")
                        SSLEngineResult.Status.OK -> continue
                    }
                }
            }
        }
    }

    /** One TLS record: the caller's bytes it sealed, and the encrypted bytes it put on the wire. */
    private class SentRecord(
        val plaintextConsumed: BytesWritten,
        val ciphertextSent: BytesWritten,
    )

    private fun allocateBuffer(size: Int): BaseJvmBuffer = bufferFactory.allocate(size).unwrapFully() as BaseJvmBuffer

    private fun slicePlainText(plainText: BaseJvmBuffer): PlatformBuffer {
        plainText.resetForRead()
        return plainText.slice()
    }

    private fun String.isIpLiteral(): Boolean {
        if (startsWith('[') && endsWith(']')) return true // bracketed IPv6
        if (contains(':')) return true // unbracketed IPv6
        return split('.').let { parts ->
            parts.size == 4 && parts.all { p -> p.length in 1..3 && p.all(Char::isDigit) }
        }
    }

    /**
     * Trust manager that accepts all certificates.
     * WARNING: Only use for development and testing.
     */
    private class InsecureTrustManager : X509TrustManager {
        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
        ) {}

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
        ) {}

        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }
}

/**
 * In-place compaction equivalent to [java.nio.ByteBuffer.compact], implemented so it never routes
 * through the platform's `DirectByteBuffer.compact()`.
 *
 * The TLS handshake/unwrap buffers come from the caller's BufferFactory. The library default is
 * `BufferFactory.deterministic()`, which on Android has no `Unsafe.invokeCleaner` and so falls back
 * to `Unsafe.allocateMemory`, handing back an **array-less** native `DirectByteBuffer` (`hb == null`).
 * Android's libcore `DirectByteBuffer.compact()` reaches a `System.arraycopy` against that null
 * heap-backing array and throws `NullPointerException: src == null`. (Plain `allocateDirect` buffers
 * are array-backed on ART and compact fine — only the deterministic/unsafe path trips; on HotSpot
 * every direct buffer compacts via native `Unsafe.copyMemory`, so the JVM never sees this.) Because
 * TLS records routinely span multiple socket reads, the SSLEngine returns BUFFER_UNDERFLOW and we
 * compact — so the stock call crashes every WSS handshake/read on Android while working on the JVM.
 *
 * The move is a single bulk `put(duplicate())`: the duplicate is a view over the unread region
 * `[position, limit)` and `clear()` repositions the receiver at the front, so `put` copies the
 * remaining bytes down to `[0, remaining)` via the buffer's native-address path (`memmove` on
 * direct buffers), never the heap-array `System.arraycopy`. The destination region strictly
 * precedes the source region, so even a plain forward copy can never clobber an unread byte.
 */
internal fun ByteBuffer.compactCompat() {
    val rem = remaining()
    if (position() > 0) {
        val src = duplicate() // shares memory; its [position, limit) is the unread region
        clear() // position = 0, limit = capacity
        put(src) // copies rem bytes into [0, rem); advances position to rem
    } else {
        position(rem)
    }
    limit(capacity())
}

/**
 * How this process's `SSLEngine` offers ALPN, looked up once. Every JDK 9+ and Android from API 29 have
 * the public API. Android 28 has it only in the platform Conscrypt's hidden `Conscrypt` class, reached
 * by reflection as OkHttp does; where that is missing or the hidden-API policy blocks it, nothing is
 * offered and the handshake reports [ProtocolNegotiation.UnsupportedByPlatform].
 */
private sealed interface EngineAlpn {
    /** What the server picked: "" or null for none; null too when no offer went out. */
    fun picked(engine: SSLEngine): String?

    data object Standard : EngineAlpn {
        override fun picked(engine: SSLEngine): String? = engine.applicationProtocol
    }

    /** `com.android.org.conscrypt.Conscrypt`'s static `setApplicationProtocols` / `getApplicationProtocol`. */
    class Hidden(
        private val setProtocols: Method,
        private val getProtocol: Method,
    ) : EngineAlpn {
        /**
         * Offers [names] on [engine]: this path, or [Absent] when the engine is not the platform
         * Conscrypt's (an app-installed provider) and nothing went out.
         */
        fun offer(
            engine: SSLEngine,
            names: Array<String>,
        ): EngineAlpn =
            try {
                setProtocols.invoke(null, engine, names)
                this
            } catch (_: ReflectiveOperationException) {
                Absent
            } catch (_: IllegalArgumentException) {
                Absent
            }

        override fun picked(engine: SSLEngine): String? =
            try {
                getProtocol.invoke(null, engine) as String? ?: ""
            } catch (_: ReflectiveOperationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
    }

    data object Absent : EngineAlpn {
        override fun picked(engine: SSLEngine): String? = null
    }
}

private val engineAlpn: EngineAlpn =
    try {
        SSLEngine::class.java.getMethod("getApplicationProtocol")
        EngineAlpn.Standard
    } catch (_: NoSuchMethodException) {
        hiddenConscryptAlpn() ?: EngineAlpn.Absent
    }

private fun hiddenConscryptAlpn(): EngineAlpn.Hidden? =
    try {
        val conscrypt = Class.forName("com.android.org.conscrypt.Conscrypt")
        EngineAlpn.Hidden(
            conscrypt.getMethod("setApplicationProtocols", SSLEngine::class.java, Array<String>::class.java),
            conscrypt.getMethod("getApplicationProtocol", SSLEngine::class.java),
        )
    } catch (_: ReflectiveOperationException) {
        null // Absent, or hidden by the hidden-API policy (which answers NoSuchMethodException).
    } catch (_: LinkageError) {
        null
    } catch (_: SecurityException) {
        null
    }

/**
 * Whether JSSE turns ALPN names into octets with UTF-8. It uses `jdk.tls.alpnCharset`, ISO-8859-1 unless set
 * (JDK-8254631); Conscrypt takes each char as one octet, the same as ISO-8859-1.
 */
private val jsseAlpnIsUtf8: Boolean =
    System.getProperty("jdk.tls.alpnCharset")?.let { it.equals("UTF-8", ignoreCase = true) || it.equals("UTF8", ignoreCase = true) } == true

/** The string JSSE puts on the wire as [protocol]'s UTF-8 octets. */
internal fun jsseName(protocol: ApplicationProtocol): String = if (jsseAlpnIsUtf8) protocol.name else protocol.octetString()

/** The version JSSE names [protocol] ("TLSv1.3", …). */
private fun jsseVersion(protocol: String): TlsVersion =
    when (protocol) {
        "TLSv1" -> TlsVersion.Tls10
        "TLSv1.1" -> TlsVersion.Tls11
        "TLSv1.2" -> TlsVersion.Tls12
        "TLSv1.3" -> TlsVersion.Tls13
        else -> throw SSLProtocolException("The handshake settled on $protocol, which is not a TLS version")
    }
