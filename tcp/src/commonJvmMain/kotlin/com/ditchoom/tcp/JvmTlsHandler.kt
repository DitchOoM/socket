@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.address.Sni
import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.Portion
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TlsSetupStep
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.PeerCertificates
import com.ditchoom.transport.tls.PeerCertificatesHeld
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.RefusedByCheck
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsResumption
import com.ditchoom.transport.tls.TlsVersion
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLException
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
    /** The connection's clock ([TlsRecords]). */
    private val clock: Clock,
    private val bufferFactory: BufferFactory = TcpConfig.Default.bufferFactory,
    /** Where lent reads' plaintext goes ([TlsRecords]): pooled chunks, back in the pool when the read's block is done. */
    private val plaintexts: ReadBufferSource = ReadBufferSource(TcpConfig.Default.withBufferFactory(bufferFactory)),
    /** Room for one read's ciphertext ([TlsRecords]): the transport's read size. */
    private val ciphertextBytes: Int =
        TcpConfig.Default.io.readBufferSize
            .toIntClamped(),
    /** Where the part of a record that has not all arrived waits ([TlsRecords]): small buffers. */
    private val partials: ReadBufferSource = plaintexts,
    /** Where the sessions are: a reconnect resumes through the context the earlier connection used. */
    private val contexts: TlsClientContexts = TlsClientContexts.Process,
    /** Seam for tests: the engine the handshake drives, given the one built from [config]. */
    private val engineFor: (SSLEngine) -> SSLEngine = { it },
    /** How long the answer to the peer's KeyUpdate may take to leave ([TlsRecords]): the connection's write policy. */
    private val answerWithin: Duration,
    /** Ends the connection when a write was cut ([TlsRecords]). */
    private val onCut: () -> Unit = { },
    /** Seam for tests: the seats handshakes take, the process's unless a test brings its own. */
    private val lanes: HandshakeLanes = HandshakeLanes.Process,
) {
    private lateinit var engine: SSLEngine

    /** Sealing, sending, reading and opening records over [engine]; made with it. */
    private lateinit var records: TlsRecords

    /** How [engine]'s offer went out; [EngineAlpn.Absent] when nothing was offered. */
    private var alpnPath: EngineAlpn = EngineAlpn.Absent

    /** What [handshake] settled: [Tls.None] until it returned. */
    var settled: Tls = Tls.None
        private set

    /** Who ends the handshake: the first to say so. */
    private enum class Ending {
        /** Nobody yet. */
        Open,

        /** The handshake itself: settled, or failed with a verdict its caller is told even if the budget rings meanwhile. */
        ByItself,

        /** The caller left (its budget rang, or it was cancelled): what the handshake still comes to is dropped, and it frees what it holds. */
        ByCaller,
    }

    private val ending = AtomicReference(Ending.Open)

    /** Completed as the caller leaves: an alert still waiting at the socket is given up then ([sayWhy]). */
    private val callerGone = CompletableDeferred<Unit>()

    /**
     * Shakes hands, on [handshakeThreads] and never on the caller's thread (which may be a UI thread): the first SSLContext.init in a
     * process reads the platform's trust store from disk, the engine draws its randomness, and a trust check may block for as
     * long as it likes (a revocation lookup), in the JDK's delegated task or inside Conscrypt's unwrap. No cancel ends such a
     * call, so the caller does not wait for it: cancelled, it leaves at once, and the handshake ends by itself when the call returns.
     * [arrival] hears whether the peer said anything.
     */
    suspend fun handshake(
        timeout: Duration,
        arrival: Arrival = Arrival.Unwatched,
    ) {
        // The moment the budget ends, read once: whatever is still sent for a handshake that failed is bound by it.
        val until = clock.now().after(timeout)
        // A seat on this end's lane: waiting for one is the caller's wait, so its budget ends it. A lane whose threads are all held by
        // checks that outlived their callers refuses here, typed.
        val lane =
            when (side) {
                is TlsSide.Client -> lanes.dials
                is TlsSide.Server -> lanes.accepts
            }
        val turns = lane.Turns(lane.admit())

        // The scope is this call's own, so only the cancel below ends it; a handshake cancelled before its first turn made no engine and no
        // records, so its release would find nothing. The seat is given back by the completion, which comes also then.
        @Suppress("LAUNCH_WITHOUT_END")
        val shaking =
            CoroutineScope(currentCoroutineContext().minusKey(Job) + handshakeThreads).async {
                shakeHands(timeout, until, turns, arrival)
            }
        shaking.invokeOnCompletion { turns.threadReturned() }
        try {
            shaking.await()
        } catch (e: CancellationException) {
            if (ending.compareAndSet(Ending.Open, Ending.ByCaller)) {
                shaking.cancel()
                throw e
            }
            // It had ended when the cancel came. A failure is still the answer (a certificate refused is no timeout); it takes no wait on the
            // peer: the alert that tells it why is given up.
            callerGone.complete(Unit)
            withContext(NonCancellable) { shaking.await() }
            throw e
        } finally {
            // The seat is free as the caller leaves; a thread still inside a check it cannot leave is counted apart.
            if (shaking.isCompleted) turns.threadReturned()
            turns.callerLeft()
        }
    }

    /** The handshake, to its end or its failure as the caller is told it. */
    private suspend fun shakeHands(
        timeout: Duration,
        until: Nanos,
        turns: HandshakeLane.Turns,
        arrival: Arrival,
    ) {
        try {
            makeEngine()
        } catch (e: Throwable) {
            // Our own side's (an identity that cannot be read): whatever certificate trouble is behind it, the peer refused nothing.
            throw ended(e) { e }
        }
        try {
            val session = doHandshake(timeout, turns, arrival)
            val version = jsseVersion(engine.session.protocol)
            when (side) {
                is TlsSide.Client -> records.shookHands(checked(side, version))
                is TlsSide.Server -> Unit
            }
            settled = Tls.Negotiated(negotiation(), version, resumption(session, version), PeerCertificatesHeld.of(peerCertificates()))
        } catch (e: Throwable) {
            throw ended(e) { told(e).also { sayWhy(e, until) } }
        }
        if (!ending.compareAndSet(Ending.Open, Ending.ByItself)) release()
    }

    /**
     * What the handshake that failed with [e] throws: [said], unless its caller left first. It has ended before [said] is worked out,
     * which reads the trust store: from here on the failure is the answer, whatever rings meanwhile.
     */
    private inline fun ended(
        e: Throwable,
        said: () -> Throwable,
    ): Throwable {
        if (ending.compareAndSet(Ending.Open, Ending.ByItself)) {
            val told = said()
            // Its caller is still there, so no cancel of the caller's made this one: a trust or key manager of the app's threw it, say. Told as
            // it is, it would end the caller's coroutine without a word.
            return if (told is CancellationException) TransportException(TlsFault.Platform(cancelledByItself(told)), told) else told
        }
        release()
        return e
    }

    private fun cancelledByItself(e: CancellationException) = PlatformDetail.Text("The TLS handshake was cancelled from inside: $e")

    /**
     * Tells the peer why this side ends the handshake: the alert its engine made leaves before the socket closes, so the peer reads a
     * reason and not a cut connection. Once, only while the caller stays, and not past [until], the end of the handshake's budget.
     * Whether it left changes nothing of [e], which is what the caller is told.
     */
    private suspend fun sayWhy(
        e: Throwable,
        until: Nanos,
    ) {
        // Only an engine that failed made an alert, or we did for it ([TlsRecords.refuseTooLong]): one that asks for the same again, or a link that ended, has nothing to say.
        val causes = generateSequence(e) { it.cause?.takeIf { next -> next !== it } }.take(MAX_CAUSES)
        if (!records.speaksForTheEngine &&
            causes.none { it is SSLException || it is CertificateException || it is CertPathValidatorException }
        ) {
            return
        }
        try {
            coroutineScope {
                // Before the limits are watched: an alert the socket takes at once leaves even as the budget ends.
                val sending = launch(start = CoroutineStart.UNDISPATCHED) { records.sendLastAlert() }
                val left = launch { callerGone.await().also { sending.cancel() } }
                val elapsed = launch { clock.sleepUntil(until).also { sending.cancel() } }
                sending.join()
                left.cancel()
                elapsed.cancel()
            }
        } catch (_: Exception) {
            // swallowed-cause-ok: the peer went, or takes nothing more; the failure that ended the handshake is the one told
        }
    }

    /** [e] of a handshake as its caller is told it. */
    private fun told(e: Throwable): Throwable =
        when (e) {
            // The chain first: a refusal of ours is told by what our check threw, whatever alert the words around it name.
            is SSLException -> refusedChain(e) ?: alpnRefusal(e) ?: TransportException(tlsFault(e, TlsIoPhase.Handshake), e)
            is TransportException -> if (e.failure is TransportFailure.Tls) refusedChain(e) ?: alpnRefusal(e) ?: e else e
            // Conscrypt lets the trust manager's verdict out of the engine bare, not wrapped in an SSLHandshakeException.
            is CertificateException, is CertPathValidatorException -> refusedChain(e) ?: e
            else -> e
        }

    private fun makeEngine() {
        engine =
            engineFor(
                when (side) {
                    is TlsSide.Client -> newClientEngine(side)
                    is TlsSide.Server -> newServerEngine(side.tls)
                },
            )
        // Builds the ClientHello (random, session id, key share).
        engine.beginHandshake()
        records =
            TlsRecords(engine, rawRead, rawWrite, clock, bufferFactory, plaintexts, ciphertextBytes, partials, answerWithin, onCut = onCut)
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
    private fun refusedChain(failure: Throwable): TransportException? =
        when (side) {
            is TlsSide.Client -> refusedByCheck(failure) ?: chainRejection(failure, side.host)
            is TlsSide.Server -> clientChainRejection(failure, side.tls.clientTrust)
        }

    /** A client's refused chain, or a required certificate it did not send, as [TransportFailure.Tls.ClientCertificateRejected]; null for any other failure. */
    private fun clientChainRejection(
        failure: Throwable,
        clientTrust: TrustStoreUsed?,
    ): TransportException? {
        val causes = generateSequence(failure) { it.cause?.takeIf { next -> next !== it } }.take(MAX_CAUSES)
        if (causes.any { it.message?.contains("Empty client certificate chain", ignoreCase = true) == true }) {
            return TransportException(
                TransportFailure.Tls.ClientCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
                failure,
            )
        }
        return JvmChainRejection.of(failure, "the client", clientTrust)?.let {
            TransportException(TransportFailure.Tls.ClientCertificateRejected(it), failure)
        }
    }

    /** The server, held to what this connect asks of its certificate, before a byte of the application's goes out. */
    private fun checked(
        to: TlsSide.Client,
        version: TlsVersion,
    ): CheckedServer =
        try {
            CheckedServer.of(engine.session, to.host, config.certificateCheck, version, contexts.calendar.now())
        } catch (e: GeneralSecurityException) {
            refusedAfterItsHandshake()
            throw e
        } catch (e: TransportException) {
            refusedAfterItsHandshake()
            throw e
        }

    /** Its session is not resumed again, and an engine that calls the handshake done says goodbye: it has no alert to give. */
    private fun refusedAfterItsHandshake() {
        engine.session.invalidate()
        engine.closeOutbound()
    }

    /** What the server's flight said of the [session]. TLS 1.3 resumes only from a ticket; under 1.2 the flight does not say which it was. */
    private fun resumption(
        session: SessionOnTheWire,
        version: TlsVersion,
    ): TlsResumption =
        when (session) {
            SessionOnTheWire.New -> TlsResumption.Full
            SessionOnTheWire.Resumed -> if (version == TlsVersion.Tls13) TlsResumption.Ticket else TlsResumption.Resumed
            SessionOnTheWire.NotSeen -> TlsResumption.Unreported
        }

    /**
     * [failure] as the server's `no_application_protocol` alert (RFC 7301 §3.2), or null when it is another
     * failure. JSSE and Conscrypt type no alert, so the alert's name in their message is what tells it apart.
     */
    private fun alpnRefusal(failure: Throwable): TransportException? {
        var cause: Throwable? = failure
        while (cause != null) {
            if (cause.message?.contains("no_application_protocol", ignoreCase = true) == true ||
                cause.message?.contains("No available application protocol", ignoreCase = true) == true
            ) {
                return TransportException(
                    TransportFailure.Tls.NoApplicationProtocol(config.applicationProtocols),
                    failure,
                )
            }
            cause = cause.cause
        }
        return null
    }

    /** What a pin or a verifier refused the server for, or null when neither did. */
    private fun refusedByCheck(failure: Throwable): TransportException? =
        generateSequence(failure) { it.cause?.takeIf { next -> next !== it } }
            .take(MAX_CAUSES)
            .firstNotNullOfOrNull { it as? RefusedByCheck }
            ?.let { TransportException(it.failure, failure) }

    /** The roots of the app's own that [TlsConfig.certificateCheck] names, or null where the system's decide alone. */
    private fun suppliedRoots(): TrustStoreUsed? =
        when ((config.certificateCheck as? CertificateCheck.Required)?.roots) {
            is TrustedRoots.Only -> TrustStoreUsed.SuppliedAnchors
            is TrustedRoots.SystemAnd -> TrustStoreUsed.SystemAndSupplied
            TrustedRoots.System, null -> null
        }

    /** [failure] as a refused certificate chain, or null when it is another failure. Reads the trust store file, so it runs where blocking is allowed. */
    private fun chainRejection(
        failure: Throwable,
        host: Host,
    ): TransportException? =
        JvmChainRejection
            .of(failure, host.certificateHost, suppliedRoots())
            ?.let { TransportException(TransportFailure.Tls.ServerCertificateRejected(it), failure) }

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
        val nameChecked = JsseServerName.checksName(check)
        val byJsse =
            when (val sni = side.host.sni) {
                is Sni.Name ->
                    when (val name = JsseServerName.of(sni.name)) {
                        is JsseServerName.Taken -> {
                            sslParams.serverNames = listOf(name.sni)
                            nameChecked
                        }
                        // The connect ended before it dialled when the name had to be checked (JsseServerName.requireTaken); here it is not.
                        JsseServerName.NotTaken -> {
                            JsseServerName.requireTaken(side.host, check)
                            false
                        }
                    }
                Sni.None -> nameChecked
            }
        if (byJsse) sslParams.endpointIdentificationAlgorithm = "HTTPS"
        standard?.offerIn(sslParams, Array(offer.size) { jsseName(offer[it]) })
        engine.sslParameters = sslParams
        // The lowest version is ours to state, not the runtime's default: TLS 1.0 and 1.1 are switched off here wherever it has them on.
        val protocols = enabledAtLeast(clientMinimumTlsVersion, engine.enabledProtocols)
        if (protocols.isEmpty()) throw TransportException(TlsFault.SetupFailed(TlsSetupStep.MinimumVersion))
        engine.enabledProtocols = protocols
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

    /** [wrap] for a portion of a pump's, whose memory may be taken back meanwhile ([TlsRecords.wrapPortion]). */
    suspend fun wrapPortion(portion: Portion) = records.wrapPortion(portion)

    /** [wrap] for a message in several pieces ([TlsRecords.wrapAll]). */
    suspend fun wrapAll(
        timeout: Duration,
        pieces: suspend (suspend (BaseJvmBuffer) -> BytesWritten) -> Unit,
    ) = records.wrapAll(timeout, pieces)

    /** The next plaintext, lent: its reader hands it to [giveBack] once it is done with it ([TlsRecords.unwrap]). */
    suspend fun unwrap(timeout: Duration): ReadBuffer = records.unwrap(timeout)

    /** A read's plaintext, done with ([TlsRecords.giveBack]). */
    fun giveBack(bytes: ReadBuffer) = records.giveBack(bytes)

    /** The connection closed: what the record layer keeps goes back to the pool ([TlsRecords.release]). */
    fun release() {
        if (::records.isInitialized) records.release()
    }

    fun closeOutbound() {
        // An engine that calls itself done may still hold an alert: told to close again, it drops it.
        if (::engine.isInitialized && !engine.isOutboundDone) {
            engine.closeOutbound()
        }
    }

    /** Our goodbye at a close ([TlsRecords.sayGoodbye]). */
    suspend fun sayGoodbye(): GoodbyeOutcome = records.sayGoodbye()

    /** Ends our direction: close_notify after every record already sealed ([TlsRecords.sendCloseNotify]). */
    suspend fun sendCloseNotify(
        limit: Duration,
        atItsTurn: () -> Unit = { },
    ): CloseNotifyEnd = records.sendCloseNotify(limit, atItsTurn)

    /** Whether an alert of ours still goes out as it is: until a server's first flight, and until a client opened something of the server's. */
    private enum class Wire { InTheClear, MayBeSealed }

    /** Shakes hands until the engine is done; what the server's flight said of the session. */
    private suspend fun doHandshake(
        timeout: Duration,
        turns: HandshakeLane.Turns,
        arrival: Arrival,
    ): SessionOnTheWire {
        // One buffer holds the ciphertext of the handshake's reads (a record at a time, what a read brings past it kept for
        // the next), from the pool and only while it holds bytes: a connection waiting for the peer's next flight holds none.
        val most = engine.session.packetBufferSize
        val inbound = HandshakeInbound(plaintexts, most, arrival)
        val steps = TlsEngineSteps(engine)
        val serverFlight = ServerFlight()
        var wire = Wire.InTheClear
        val sends: (ByteBuffer) -> Unit =
            when (side) {
                is TlsSide.Client -> { _ -> }
                is TlsSide.Server -> { flight -> serverFlight.passes(flight, flight.position(), flight.limit()) }
            }
        try {
            val emptyBuffer = emptyPlainText()
            while (engine.handshakeStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) {
                when (engine.handshakeStatus) {
                    SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                        records.sendHandshake(timeout, sends)
                        if (side is TlsSide.Server) wire = Wire.MayBeSealed
                        if (!inbound.hasRemaining()) steps.failsBeforeTheWait(emptyBuffer.byteBuffer)
                    }
                    SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                        // A caller that leaves interrupts the check, which ends it where it can be interrupted (a lock, a sleep, a channel).
                        runInterruptible { steps.runTasks() }
                        // A caller that left while a task blocked: nothing more is sent or read for it.
                        currentCoroutineContext().ensureActive()
                    }
                    else -> { // UNWRAP + UNWRAP AGAIN
                        if (!inbound.hasRemaining()) {
                            inbound.release()
                            arrival.waits()
                            turns.away { rawRead(inbound, timeout) }.let { }
                            inbound.readable()
                        }
                        val ciphertext = inbound.buffer().byteBuffer
                        val from = ciphertext.position()
                        // Conscrypt checks the chain inside this call: interrupted as a task is.
                        val opened = runInterruptible { steps.openHandshakeRecord(ciphertext, emptyBuffer.byteBuffer, most) }
                        if (ciphertext.position() > from && side is TlsSide.Client) wire = Wire.MayBeSealed
                        if (side is TlsSide.Client) serverFlight.passes(ciphertext, from, ciphertext.position())
                        when (opened) {
                            Opened.PartOfRecord -> {
                                // Part of a record: the rest of it after what is kept.
                                val kept = inbound.buffer().remaining()
                                inbound.buffer().compact()
                                turns.away { rawRead(inbound, timeout) }.let { }
                                inbound.readable()
                                if (inbound.buffer().remaining() == kept) throw steps.handshakeStuck("read", engine.handshakeStatus)
                            }
                            Opened.MoreAfterThis ->
                                throw steps.handshakeRecordTooLarge()
                            Opened.TooLong -> {
                                if (wire == Wire.InTheClear) records.refuseTooLong()
                                throw steps.handshakeRecordTooLarge()
                            }
                            Opened.PeerClosed ->
                                throw steps.handshakeClosedByPeer()
                            // Only a read of an open connection counts the answers it owes.
                            Opened.Taken, Opened.AnswersOwed -> Unit
                        }
                    }
                }
            }
            // Records the server wrote right after its Finished (a TLS 1.3 NewSessionTicket, or data) can share the
            // handshake's last read; they are the next records to open, so the read path starts with them.
            if (inbound.hasRemaining()) records.readAhead(inbound.buffer())
            return serverFlight.session
        } finally {
            inbound.release()
        }
    }
}

/**
 * The threads handshakes run on: Dispatchers.IO's, counted apart, so trust checks that block, a left handshake's among them, take
 * threads from handshakes only and never from the reads, writes and files of the process. The lanes ([HandshakeLanes]) bound how
 * many handshakes are out, so this never queues one behind a check that blocks: its room is both lanes' callers, left-behind
 * threads and the handshakes left while a lane was at its cap.
 */
private val handshakeThreads = Dispatchers.IO.limitedParallelism(2 * (HANDSHAKE_CALLERS + HANDSHAKE_LEFT_BEHIND + HANDSHAKE_CALLERS))

/**
 * How this process's `SSLEngine` offers ALPN. Every JDK 9+ and Android from API 29 have the public API ([Standard], called
 * directly). Android 28 has it only in the platform Conscrypt's hidden `Conscrypt` class ([Hidden], built in the Android source
 * set); where that is missing or the hidden-API policy blocks it, nothing is offered and the handshake reports
 * [ProtocolNegotiation.UnsupportedByPlatform].
 */
internal sealed interface EngineAlpn {
    /** What the server picked: "" or null for none; null too when no offer went out. */
    fun picked(engine: SSLEngine): String?

    /** `SSLParameters.setApplicationProtocols` and `SSLEngine.getApplicationProtocol`: Java 9, Android API 29. */
    @Suppress("NewApi") // only chosen where the platform has them: every JDK we run on, Android from API 29 (alpnOfThisRuntime)
    data object Standard : EngineAlpn {
        /** Puts the offer [names] in [params], which the caller then sets on the engine. */
        fun offerIn(
            params: SSLParameters,
            names: Array<String>,
        ) {
            params.applicationProtocols = names
        }

        // null from Android's engine too (the JDK answers ""): the offer went out and the server picked none.
        override fun picked(engine: SSLEngine): String? = engine.applicationProtocol ?: ""
    }

    /** The platform Conscrypt's static `setApplicationProtocols` / `getApplicationProtocol`, as [setProtocols] and [getProtocol]. */
    class Hidden(
        private val setProtocols: (SSLEngine, Array<String>) -> Unit,
        private val getProtocol: (SSLEngine) -> String?,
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
                setProtocols(engine, names)
                this
            } catch (_: ReflectiveOperationException) {
                Absent
            } catch (_: IllegalArgumentException) {
                Absent
            }

        override fun picked(engine: SSLEngine): String? =
            try {
                getProtocol(engine) ?: ""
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

/** The ALPN path of this platform: [EngineAlpn.Standard] wherever the JDK has it, Android API 29 and up; below that, the hidden one if present. */
internal expect fun alpnOfThisRuntime(): EngineAlpn

private val engineAlpn: EngineAlpn = alpnOfThisRuntime()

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
        else -> throw TransportException(TlsFault.NotATlsVersion(protocol.toString()))
    }
