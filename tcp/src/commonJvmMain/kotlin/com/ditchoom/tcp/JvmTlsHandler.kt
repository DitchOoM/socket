package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.BytesWritten
import com.ditchoom.tcp.internal.seat.Whose
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.CertificateCheck
import com.ditchoom.transport.ClientAuth
import com.ditchoom.transport.ClientCertificateRejectedException
import com.ditchoom.transport.HostnameCheck
import com.ditchoom.transport.NoApplicationProtocolException
import com.ditchoom.transport.PeerCertificates
import com.ditchoom.transport.ProtocolNegotiation
import com.ditchoom.transport.ReadBufferSource
import com.ditchoom.transport.SSLHandshakeFailedException
import com.ditchoom.transport.SSLProtocolException
import com.ditchoom.transport.SSLSocketException
import com.ditchoom.transport.ServerCertificateRejectedException
import com.ditchoom.transport.ServerCertificateRejection
import com.ditchoom.transport.Tls
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TlsResumption
import com.ditchoom.transport.TlsVersion
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.agreedOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.ByteBuffer
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLParameters
import kotlin.time.Duration

/** Which end of a handshake a [JvmTlsHandler] is. */
internal sealed interface TlsSide {
    data object Client : TlsSide

    /** The accepting end of a server bound with [tls]. */
    class Server(
        val tls: JvmServerTls,
    ) : TlsSide
}

private const val MAX_CAUSES = 16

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
    /** Where lent reads' plaintext goes ([TlsRecords]): pooled chunks, back in the pool when the read's block is done. */
    private val plaintexts: ReadBufferSource = ReadBufferSource(TransportConfig.Default.withBufferFactory(bufferFactory)),
    /** Room for one read's ciphertext ([TlsRecords]): the transport's read size. */
    private val ciphertextBytes: Int =
        TransportConfig.Default.io.readBufferSize
            .toIntClamped(),
    /** Where the sessions are: a reconnect resumes through the context the earlier connection used. */
    private val contexts: TlsClientContexts = TlsClientContexts.Process,
    /** Seam for tests: the engine the handshake drives, given the one built from [config]. */
    private val engineFor: (SSLEngine) -> SSLEngine = { it },
    /** Which end of the handshake this is. A server's [config] names only the protocols it picks from. */
    private val side: TlsSide = TlsSide.Client,
) {
    private lateinit var engine: SSLEngine

    /** Sealing, sending, reading and opening records over [engine]; made with it. */
    private lateinit var records: TlsRecords

    /** How [engine]'s offer went out; [EngineAlpn.Absent] when nothing was offered. */
    private var alpnPath: EngineAlpn = EngineAlpn.Absent

    /** What [handshake] settled: [Tls.None] until it returned. */
    var settled: Tls = Tls.None
        private set

    suspend fun handshake(timeout: Duration) {
        // On Dispatchers.IO, never the caller's thread (which may be a UI thread): the first
        // SSLContext.init in a process reads the platform trust store from disk (default trust
        // managers), the entropy source is read to seed the engine's SecureRandom, and beginHandshake
        // builds the ClientHello (random, session id, key share).
        val began = System.currentTimeMillis()
        engine =
            withContext(Dispatchers.IO) {
                engineFor(
                    when (side) {
                        TlsSide.Client -> newClientEngine()
                        is TlsSide.Server -> newServerEngine(side.tls)
                    },
                ).also { it.beginHandshake() }
            }
        records = TlsRecords(engine, rawRead, rawWrite, bufferFactory, plaintexts, ciphertextBytes)
        try {
            doHandshake(timeout)
        } catch (e: javax.net.ssl.SSLHandshakeException) {
            throw alpnRefusal(e) ?: refusedChain(e) ?: SSLHandshakeFailedException(e.message ?: "TLS handshake failed", e)
        } catch (e: javax.net.ssl.SSLException) {
            throw alpnRefusal(e) ?: refusedChain(e) ?: SSLProtocolException(e.message ?: "TLS error during handshake", e)
        } catch (e: SSLHandshakeFailedException) {
            throw alpnRefusal(e) ?: refusedChain(e) ?: e
        } catch (e: java.security.cert.CertificateException) {
            // Conscrypt lets the trust manager's verdict out of the engine bare, not wrapped in an SSLHandshakeException.
            throw refusedChain(e) ?: e
        } catch (e: java.security.cert.CertPathValidatorException) {
            throw refusedChain(e) ?: e
        }
        val version = jsseVersion(engine.session.protocol)
        settled = Tls.Negotiated(negotiation(), version, resumption(began, version), peerCertificates())
    }

    /** What the peer presented: reported only to a server, which asked for it. */
    private fun peerCertificates(): PeerCertificates =
        when (side) {
            TlsSide.Client -> PeerCertificates.NotReported
            is TlsSide.Server ->
                try {
                    PeerCertificates.Presented(
                        engine.session.peerCertificates.map {
                            @Suppress("NoByteArrayInProd") // the DER JSSE hands out, copied into the caller's buffer
                            val der = it.encoded
                            bufferFactory.wrap(der)
                        },
                    )
                } catch (_: javax.net.ssl.SSLPeerUnverifiedException) {
                    PeerCertificates.Anonymous
                }
        }

    /** A refused chain as this end's typed rejection, or null when [failure] is not one. */
    private suspend fun refusedChain(failure: Throwable): SSLSocketException? =
        when (side) {
            TlsSide.Client -> chainRejection(failure)
            is TlsSide.Server -> clientChainRejection(failure)
        }

    /** A client's refused chain, or a required certificate it did not send, as [ClientCertificateRejectedException]; null for any other failure. */
    private suspend fun clientChainRejection(failure: Throwable): ClientCertificateRejectedException? {
        val causes = generateSequence(failure) { it.cause?.takeIf { next -> next !== it } }.take(MAX_CAUSES)
        if (causes.any { it.message?.contains("Empty client certificate chain", ignoreCase = true) == true }) {
            return ClientCertificateRejectedException(ServerCertificateRejection.NoPeerCertificate, failure)
        }
        return withContext(Dispatchers.IO) {
            JvmChainRejection.of(failure, "the client")?.let { ClientCertificateRejectedException(it, failure) }
        }
    }

    /**
     * Whether the handshake begun at [began] (ms) resumed a session. JSSE and Conscrypt say so nowhere, but a resumed
     * session keeps the creation time of the one it resumes: made before [began] is resumed, after it is new, and in
     * the same millisecond cannot be told. TLS 1.3 resumes only from a ticket; under 1.2 the engine does not say which.
     */
    private fun resumption(
        began: Long,
        version: TlsVersion,
    ): TlsResumption {
        val made = engine.session.creationTime
        return when {
            made > began -> TlsResumption.Full
            made == began -> TlsResumption.Unreported
            version == TlsVersion.Tls13 -> TlsResumption.Ticket
            else -> TlsResumption.Resumed
        }
    }

    /**
     * [failure] as the server's `no_application_protocol` alert (RFC 7301 §3.2), or null when it is another
     * failure. JSSE and Conscrypt type no alert, so the alert's name in their message is what tells it apart.
     */
    private fun alpnRefusal(failure: Throwable): NoApplicationProtocolException? {
        var cause: Throwable? = failure
        while (cause != null) {
            if (cause.message?.contains("no_application_protocol", ignoreCase = true) == true ||
                cause.message?.contains("No available application protocol", ignoreCase = true) == true
            ) {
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
                .of(failure, hostname ?: "the peer")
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
        val context = contexts.of(config)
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
        val standard = (engineAlpn as? EngineAlpn.Standard)?.takeIf { offer.isNotEmpty() }
        if (hostname != null || standard != null) {
            val sslParams = engine.sslParameters
            if (hostname != null) {
                val check = config.certificateCheck
                if (check is CertificateCheck.Required && check.hostname == HostnameCheck.Required) {
                    sslParams.endpointIdentificationAlgorithm = "HTTPS"
                }
                if (!hostname.isIpLiteral()) {
                    sslParams.serverNames = listOf(SNIHostName(hostname))
                }
            }
            standard?.offerIn(sslParams, Array(offer.size) { jsseName(offer[it]) })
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

    /** A server-mode [SSLEngine] over [server]'s context, offering [config]'s protocols and asking for a client certificate as its auth says. */
    private fun newServerEngine(server: JvmServerTls): SSLEngine {
        val engine = server.context.createSSLEngine()
        engine.useClientMode = false
        val picks = config.applicationProtocols
        val standard = (engineAlpn as? EngineAlpn.Standard)?.takeIf { picks.isNotEmpty() }
        if (standard != null) {
            val sslParams = engine.sslParameters
            standard.offerIn(sslParams, Array(picks.size) { jsseName(picks[it]) })
            engine.sslParameters = sslParams
        }
        alpnPath =
            when {
                picks.isEmpty() -> EngineAlpn.Absent
                engineAlpn is EngineAlpn.Hidden -> engineAlpn.offer(engine, Array(picks.size) { jsseName(picks[it]) })
                else -> engineAlpn
            }
        engine.enabledProtocols = server.protocols
        when (server.config.clientAuth) {
            ClientAuth.None -> Unit
            is ClientAuth.Optional -> engine.wantClientAuth = true
            is ClientAuth.Required -> engine.needClientAuth = true
        }
        return engine
    }

    /** Seals [plainText] into records and sends them, one writer at a time ([TlsRecords.wrap]). */
    suspend fun wrap(
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): BytesWritten = records.wrap(plainText, timeout)

    /** The next plaintext: lent to a scoped read ([Whose.Librarys]), then [giveBack]; or the owned read's own ([Whose.Callers]). */
    suspend fun unwrap(
        timeout: Duration,
        whose: Whose,
    ): ReadBuffer = records.unwrap(timeout, whose)

    /** A read's plaintext, done with ([TlsRecords.giveBack]). */
    fun giveBack(bytes: ReadBuffer) = records.giveBack(bytes)

    fun closeOutbound() {
        if (::engine.isInitialized) {
            engine.closeOutbound()
        }
    }

    /** Ends our direction: close_notify after every record already sealed ([TlsRecords.sendCloseNotify]). */
    suspend fun sendCloseNotify(timeout: Duration) = records.sendCloseNotify(timeout)

    private suspend fun doHandshake(timeout: Duration) {
        var cachedBuffer: BaseJvmBuffer? = null
        val emptyBuffer = emptyPlainText()
        while (engine.handshakeStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> records.sendHandshake(timeout)
                SSLEngineResult.HandshakeStatus.NEED_TASK ->
                    withContext(Dispatchers.IO) { engine.delegatedTask.run() }
                else -> { // UNWRAP + UNWRAP AGAIN
                    val dataRead =
                        if (cachedBuffer != null) {
                            cachedBuffer
                        } else {
                            // Ciphertext: sized to hold a whole record, as the read path's buffers are.
                            val encrypted = allocateBuffer(engine.session.packetBufferSize)
                            rawRead(encrypted, timeout)
                            encrypted.resetForRead()
                            encrypted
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
        // Records the server wrote right after its Finished (a TLS 1.3 NewSessionTicket, or data) can share the
        // handshake's last read; they are the next records to open, so the read path starts with them.
        cachedBuffer?.let { records.readAhead(it) }
    }

    private fun allocateBuffer(size: Int): BaseJvmBuffer = bufferFactory.allocate(size.bytes).unwrapFully() as BaseJvmBuffer

    private fun String.isIpLiteral(): Boolean {
        if (startsWith('[') && endsWith(']')) return true // bracketed IPv6
        if (contains(':')) return true // unbracketed IPv6
        return split('.').let { parts ->
            parts.size == 4 && parts.all { p -> p.length in 1..3 && p.all(Char::isDigit) }
        }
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

    /**
     * `SSLParameters.setApplicationProtocols` and `SSLEngine.getApplicationProtocol`, which exist only from Android API 29.
     * They are reached through the [Method]s the probe found, so a platform without them never links a call to them
     * (and Android lint, which cannot read the probe as a guard, has no unguarded call to flag).
     */
    class Standard(
        private val setProtocols: Method,
        private val getProtocol: Method,
    ) : EngineAlpn {
        /** Puts the offer [names] in [params], which the caller then sets on the engine. */
        fun offerIn(
            params: SSLParameters,
            names: Array<String>,
        ) {
            try {
                setProtocols.invoke(params, names)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        override fun picked(engine: SSLEngine): String? =
            try {
                getProtocol.invoke(engine) as String?
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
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
        EngineAlpn.Standard(
            SSLParameters::class.java.getMethod("setApplicationProtocols", Array<String>::class.java),
            SSLEngine::class.java.getMethod("getApplicationProtocol"),
        )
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
