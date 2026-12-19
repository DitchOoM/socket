@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Sni
import com.ditchoom.address.Port
import com.ditchoom.address.Host
import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.BytesWritten
import com.ditchoom.tcp.internal.seat.Whose
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.CertificateCheck
import com.ditchoom.transport.ClientAuth
import com.ditchoom.transport.ClientCertificateRejectedException
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.HostnameCheck
import com.ditchoom.transport.NoApplicationProtocolException
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PeerCertificates
import com.ditchoom.transport.ProtocolNegotiation
import com.ditchoom.transport.ReadBufferSource
import com.ditchoom.transport.SSLHandshakeFailedException
import com.ditchoom.transport.SSLProtocolException
import com.ditchoom.transport.SSLSocketException
import com.ditchoom.transport.ServerCertificateRejectedException
import com.ditchoom.transport.Tls
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TlsResumption
import com.ditchoom.transport.TlsVersion
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.agreedOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLParameters
import kotlin.time.Duration

/** Which end of a handshake a [JvmTlsHandler] is. */
internal sealed interface TlsSide {
    /** The connecting end, to [host] on [port]: the identity SNI and the certificate check come from. */
    class Client(
        val host: Host,
        val port: Port,
    ) : TlsSide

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
    /** Which end of the handshake this is. A server's [config] names only the protocols it picks from. */
    private val side: TlsSide,
    private val rawRead: suspend (CiphertextRoom, Duration) -> Int,
    private val rawWrite: suspend (BaseJvmBuffer, Duration) -> Int,
    private val bufferFactory: BufferFactory = TransportConfig.Default.bufferFactory,
    /** Where lent reads' plaintext goes ([TlsRecords]): pooled chunks, back in the pool when the read's block is done. */
    private val plaintexts: ReadBufferSource = ReadBufferSource(TransportConfig.Default.withBufferFactory(bufferFactory)),
    /** Room for one read's ciphertext ([TlsRecords]): the transport's read size. */
    private val ciphertextBytes: Int =
        TransportConfig.Default.io.readBufferSize
            .toIntClamped(),
    /** Where the part of a record that has not all arrived waits ([TlsRecords]): small buffers. */
    private val partials: ReadBufferSource = plaintexts,
    /** Where the sessions are: a reconnect resumes through the context the earlier connection used. */
    private val contexts: TlsClientContexts = TlsClientContexts.Process,
    /** Seam for tests: the engine the handshake drives, given the one built from [config]. */
    private val engineFor: (SSLEngine) -> SSLEngine = { it },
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
        // JSSE stamps a session with the JVM's own wall clock, so a resumption is judged against that clock, not a simulation's.
        val began = providerWallMillis()
        engine =
            withContext(Dispatchers.IO) {
                engineFor(
                    when (side) {
                        is TlsSide.Client -> newClientEngine(side)
                        is TlsSide.Server -> newServerEngine(side.tls)
                    },
                ).also { it.beginHandshake() }
            }
        records = TlsRecords(engine, rawRead, rawWrite, bufferFactory, plaintexts, ciphertextBytes, partials)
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
            is TlsSide.Client -> PeerCertificates.NotReported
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
            is TlsSide.Client -> chainRejection(failure, side.host)
            is TlsSide.Server -> clientChainRejection(failure, side.tls.clientTrust)
        }

    /** A client's refused chain, or a required certificate it did not send, as [ClientCertificateRejectedException]; null for any other failure. */
    private suspend fun clientChainRejection(
        failure: Throwable,
        clientTrust: TrustStoreUsed?,
    ): ClientCertificateRejectedException? {
        val causes = generateSequence(failure) { it.cause?.takeIf { next -> next !== it } }.take(MAX_CAUSES)
        if (causes.any { it.message?.contains("Empty client certificate chain", ignoreCase = true) == true }) {
            return ClientCertificateRejectedException(PeerCertificateRejection.NoPeerCertificate, failure)
        }
        return withContext(Dispatchers.IO) {
            JvmChainRejection.of(failure, "the client", clientTrust)?.let { ClientCertificateRejectedException(it, failure) }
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
            // Conscrypt keeps the creation time in whole seconds: a session made in the second this handshake began in reads as
            // made before it, and a resumed one cannot be told from a new one.
            made % 1_000L == 0L && began - made < 1_000L -> TlsResumption.Unreported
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
    private suspend fun chainRejection(
        failure: Throwable,
        host: Host,
    ): ServerCertificateRejectedException? =
        withContext(Dispatchers.IO) {
            JvmChainRejection
                .of(failure, host.toString())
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

    /** A client-mode [SSLEngine] for [side]'s host, with SNI and hostname verification set from [config]. */
    private fun newClientEngine(side: TlsSide.Client): SSLEngine {
        val context = contexts.of(config)
        // The peer host JSSE matches the certificate against (endpoint identification) is the host as a certificate names
        // it: no brackets, no zone (RFC 6874; a zone is local, and no certificate carries one). Whether the host dialled
        // has a zone no interface of this machine bears must not decide the verdict, so JSSE never sees the raw text.
        val engine = context.createSSLEngine(side.host.certificateHost, side.port.number)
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
        val sslParams = engine.sslParameters
        val check = config.certificateCheck
        if (check is CertificateCheck.Required && check.hostname == HostnameCheck.Required) {
            sslParams.endpointIdentificationAlgorithm = "HTTPS"
        }
        when (val sni = side.host.sni) {
            is Sni.Name -> sslParams.serverNames = listOf(SNIHostName(sni.name.ascii))
            Sni.None -> Unit
        }
        standard?.offerIn(sslParams, Array(offer.size) { jsseName(offer[it]) })
        engine.sslParameters = sslParams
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

    /** The connection closed: what the record layer keeps goes back to the pool ([TlsRecords.release]). */
    fun release() {
        if (::records.isInitialized) records.release()
    }

    fun closeOutbound() {
        if (::engine.isInitialized) {
            engine.closeOutbound()
        }
    }

    /** Our goodbye at a close ([TlsRecords.sayGoodbye]). */
    suspend fun sayGoodbye(): GoodbyeOutcome = records.sayGoodbye()

    /** Ends our direction: close_notify after every record already sealed ([TlsRecords.sendCloseNotify]). */
    suspend fun sendCloseNotify(timeout: Duration) = records.sendCloseNotify(timeout)

    private suspend fun doHandshake(timeout: Duration) {
        // One buffer holds the ciphertext of the handshake's reads (a record at a time, what a read brings past it kept for
        // the next), from the pool and only while it holds bytes: a connection waiting for the peer's next flight holds none.
        val inbound = HandshakeInbound(plaintexts, engine.session.packetBufferSize)
        try {
            val emptyBuffer = emptyPlainText()
            while (engine.handshakeStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) {
                when (engine.handshakeStatus) {
                    SSLEngineResult.HandshakeStatus.NEED_WRAP -> records.sendHandshake(timeout)
                    SSLEngineResult.HandshakeStatus.NEED_TASK ->
                        // Every task the engine has ready, in one hop to Dispatchers.IO rather than one hop each.
                        withContext(Dispatchers.IO) {
                            while (true) (engine.delegatedTask ?: break).run()
                        }
                    else -> { // UNWRAP + UNWRAP AGAIN
                        if (!inbound.hasRemaining()) {
                            inbound.release()
                            rawRead(inbound, timeout)
                            inbound.readable()
                        }
                        val result = engine.unwrap(inbound.buffer().byteBuffer, emptyBuffer.byteBuffer)
                        when (checkNotNull(result.status)) {
                            SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                                // Part of a record: the rest of it after what is kept.
                                inbound.buffer().compact()
                                rawRead(inbound, timeout)
                                inbound.readable()
                            }
                            SSLEngineResult.Status.BUFFER_OVERFLOW ->
                                throw IllegalStateException("Unwrap Buffer Overflow")
                            SSLEngineResult.Status.CLOSED ->
                                throw IllegalStateException("SSLEngineResult Status Closed")
                            SSLEngineResult.Status.OK -> Unit
                        }
                    }
                }
            }
            // Records the server wrote right after its Finished (a TLS 1.3 NewSessionTicket, or data) can share the
            // handshake's last read; they are the next records to open, so the read path starts with them.
            if (inbound.hasRemaining()) records.readAhead(inbound.buffer())
        } finally {
            inbound.release()
        }
    }

    /**
     * The handshake's ciphertext buffer: taken from [source] when a read has bytes for it ([room]), given back when every
     * byte in it was opened or the handshake ends.
     */
    private class HandshakeInbound(
        private val source: ReadBufferSource,
        private val size: Int,
    ) : CiphertextRoom {
        private var lease: PlatformBuffer? = null

        /** The buffer; an empty one while no read has asked for room (a read that gave no bytes). */
        fun buffer(): BaseJvmBuffer = lease?.let { it.unwrapFully() as BaseJvmBuffer } ?: emptyPlainText()

        fun hasRemaining(): Boolean = buffer().hasRemaining()

        /** In read mode after the read that filled it, whether or not that read failed. */
        fun readable() {
            if (lease != null) buffer().resetForRead()
        }

        override fun room(): BaseJvmBuffer {
            // After a partial record the buffer is the one already holding it, compacted into write mode.
            if (lease == null) {
                lease = source.takeRaw(size.bytes)
                buffer().resetForWrite()
            }
            return buffer()
        }

        fun release() {
            lease?.let { source.giveBackRaw(it) }
            lease = null
        }
    }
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
                // null from Android's engine too (the JDK answers ""): the offer went out and the server picked none.
                getProtocol.invoke(engine) as String? ?: ""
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
