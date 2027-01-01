package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.ClientCertificate
import com.ditchoom.quic.quiche.ClientChainTrust
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.judgedOrRefused
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.SystemTrustVerdict
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * A server's check of its client once the handshake completed: the chain quiche only collected is judged by [ClientChainTrust.AfterHandshake.judge]
 * on the connection's own coroutine, never on the loop, within [until]. The connection is offered to nobody ([OfferHold.UntilJudged]) until the
 * chain passed, so the application sees no connection, stream, datagram or early byte of a client that was not judged, and the server sends it
 * nothing of its own either. A client that fails is closed with the alert that BoringSSL's own check of a chain gives, and one that outlasts
 * [until] is a handshake past its deadline.
 */
internal class ClientCheck(
    private val edge: EdgeState,
    private val conn: Conn,
    private val chain: KeptChain,
    private val trust: ClientChainTrust.AfterHandshake,
    private val until: Until,
    private val judges: CoroutineDispatcher,
) {
    /** Once the handshake completed, judges the client; the chain is let go whatever happens. */
    suspend fun run() {
        try {
            when (edge.state.first { it !is ConnectionPhase.Handshaking }) {
                is ConnectionPhase.Established -> untilClosed { answer() }
                is ConnectionPhase.Closed, is ConnectionPhase.Handshaking -> Unit
            }
        } finally {
            chain.letGo()
        }
    }

    /** [block], unless the connection ends first: nobody waits for a verdict on a connection that is gone. */
    private suspend fun untilClosed(block: suspend () -> Unit) =
        coroutineScope {
            val ended =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    edge.closed.await()
                    this@coroutineScope.cancel()
                }
            try {
                block()
            } finally {
                ended.cancel()
            }
        }

    private suspend fun answer() {
        // Copied here, where the chain is also let go: the judge runs on a thread of its own, and may still run when this has ended.
        val presented = chain.presented()
        // Apart: a judge that blocks its thread is still refused at the limit.
        when (val done = boundedApart(until, judges) { trust.judged(presented) }) {
            is OnClock.Done ->
                when (val verdict = done.value) {
                    is ClientVerdict.Passed -> conn.submit(ClientCheckPassed(edge), CallerPlace.HandToLoop)
                    is ClientVerdict.Refused -> conn.submit(ClientCheckRefused(alertOf(verdict.refusal)), CallerPlace.HandToLoop)
                }
            OnClock.Passed -> conn.submit(ServerCheckOverdue(), CallerPlace.HandToLoop)
        }
    }
}

/** The verdict on what a client [presented], on any thread: it reads nothing of the connection's, which may be over by now. */
private suspend fun ClientChainTrust.AfterHandshake.judged(presented: Presented): ClientVerdict =
    when (presented) {
        is Presented.Nothing ->
            when (certificate) {
                ClientCertificate.Optional -> ClientVerdict.Passed
                // The handshake refuses a client without one; were one to get here, it is not let in.
                ClientCertificate.Required -> ClientVerdict.Refused(TrustFailure.Chain(PeerCertificateRejection.NoPeerCertificate))
            }
        is Presented.Unjudgeable -> ClientVerdict.Refused(TrustFailure.Chain(presented.rejection))
        is Presented.Chain ->
            try {
                currentCoroutineContext().ensureActive()
                when (val verdict = judge.judgedOrRefused("", presented.certificates)) {
                    is SystemTrustVerdict.Trusted -> ClientVerdict.Passed
                    is SystemTrustVerdict.Refused -> ClientVerdict.Refused(TrustFailure.Chain(verdict.rejection))
                    is SystemTrustVerdict.Untrusted ->
                        ClientVerdict.Refused(TrustFailure.Chain(PeerCertificateRejection.UntrustedBySystem("", verdict.failure)))
                }
            } finally {
                presented.certificates.forEach { it.freeNativeMemory() }
            }
    }

/** What the judge said of a client's chain. */
private sealed interface ClientVerdict {
    data object Passed : ClientVerdict

    class Refused(
        val refusal: TrustFailure,
    ) : ClientVerdict
}

/**
 * The alert a client is closed with: the one BoringSSL gives a chain it refuses in the handshake, so a client cannot tell the two checks apart.
 * No certificate is `certificate_required`, a chain no authority vouches for `unknown_ca`, anything else `bad_certificate`.
 */
internal fun alertOf(refusal: TrustFailure): QuicError.CryptoError =
    QuicError.CryptoError(
        when (refusal) {
            is TrustFailure.Chain ->
                when (refusal.rejection) {
                    is PeerCertificateRejection.UntrustedBySystem, is PeerCertificateRejection.ChainNotVerified -> TlsAlert.UnknownCa
                    is PeerCertificateRejection.NoPeerCertificate -> TlsAlert.CertificateRequired
                    is PeerCertificateRejection.CertificateTooLarge,
                    is PeerCertificateRejection.ChainTooLong,
                    is PeerCertificateRejection.RejectedByVerifier,
                    -> TlsAlert.BadCertificate
                }
            is TrustFailure.Hash, is TrustFailure.Key -> TlsAlert.BadCertificate
            is TrustFailure.Alerted -> refusal.alert
        }.number,
    )

/** The server's check refused its client: the connection ends with [alert], the client told it. */
internal class ClientCheckRefused(
    private val alert: QuicError.CryptoError,
) : ConnWork() {
    override fun run(inside: Inside) = inside.clientRefused(alert)

    override fun gone(end: ConnEnd) = Unit
}

/** The server's check passed its client: its handler may start. On the loop, as the start of every other connection's is. */
internal class ClientCheckPassed(
    private val edge: EdgeState,
) : ConnWork() {
    override fun run(inside: Inside) = edge.clientPassed()

    override fun gone(end: ConnEnd) = Unit
}
