@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, kotlin.time.ExperimentalTime::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.copyRemainingTo
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.quiche.core.edge.OnClock
import com.ditchoom.quic.quiche.core.edge.Until
import com.ditchoom.quic.quiche.core.edge.boundedOn
import com.ditchoom.quic.quiche.core.edge.clocks
import com.ditchoom.quic.quiche.core.edge.left
import com.ditchoom.quic.trust.PeerCertificateChain
import com.ditchoom.quic.trust.ServerCertVerdict
import com.ditchoom.quic.trust.ServerCertVerifier
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.SystemTrustFailure
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.WaitKind
import com.ditchoom.transport.reportingStall
import kotlin.time.Duration
import kotlin.time.Instant

// A real certificate is a few KiB and a real chain three or four deep; the caps only stop a hostile peer
// from making this client allocate without bound. Over either, the connect fails closed.
private const val INITIAL_CERT_CAPACITY = 4096

/** The largest certificate a client reads from its server: 64 KiB. */
internal const val MAX_CERT_CAPACITY = 1 shl 16

/** The most certificates a client reads from its server's chain. */
internal const val MAX_CHAIN_LENGTH = 16

/** Where the server's chain is validated against a trust store. */
internal sealed interface PlatformChainTrust {
    /** BoringSSL validated it during the handshake. */
    data object InHandshake : PlatformChainTrust

    /**
     * A store outside BoringSSL evaluates the whole chain (DER, leaf first) after the handshake.
     *
     * [evaluate] must suspend rather than block its thread: the connect bounds it with the handshake's
     * remaining budget, and a blocked thread cannot be interrupted, so a slow store would hold the
     * connect past its deadline and past its cancellation.
     */
    class AfterHandshake(
        val evaluate: suspend (serverName: String, chain: List<ReadBuffer>) -> SystemTrustVerdict,
    ) : PlatformChainTrust
}

/**
 * What is left of a connect's handshake budget. The chain check runs after the handshake proper but is
 * part of it as far as the caller is concerned: [total] is the bound they passed, [until] the
 * moment it passes, the connect's own.
 */
@OptIn(InternalIoApi::class)
internal class HandshakeBudget(
    val total: Duration,
    val until: Until,
) {
    /** The clocks the connect's checks read the calendar and the time on. */
    val clocks: Clocks get() = until.clocks

    fun remaining(): Duration = until.left()
}

/** The server's certificate chain was still being checked when the handshake's budget of [total] ran out. */
internal class ServerCheckOutlastedHandshake(
    val total: Duration,
) : RuntimeException("QUIC handshake did not complete within $total: the server's certificate chain was still being checked")

/** A platform trust store's answer for one chain. */
internal sealed interface SystemTrustVerdict {
    data object Trusted : SystemTrustVerdict

    data class Untrusted(
        val failure: SystemTrustFailure,
    ) : SystemTrustVerdict

    /** Refused with a [rejection] of the platform's own making, the one its TLS would have given. */
    class Refused(
        val rejection: PeerCertificateRejection,
    ) : SystemTrustVerdict
}

/**
 * Read the server's chain through the driver and put it to [platformTrust], then to each of [verifiers],
 * before the connection is handed to the caller. A no-op when there is nothing to consult.
 *
 * On any rejection or failure it [closeConnection]s and throws, so an unverified connection is never
 * returned. A resumed connection whose session carries no chain is accepted: the connection that issued
 * its ticket ran this check.
 *
 * [readChainDer] writes the certificate at chain position `index` into `der`, at most `capacity` bytes of it, and answers its whole size, as
 * snprintf does.
 */
internal suspend fun verifyServerCertificateChain(
    serverName: String,
    resumption: QuicResumptionOutcome,
    platformTrust: PlatformChainTrust,
    verifiers: List<ServerCertVerifier>,
    bufferFactory: BufferFactory,
    readChainDer: suspend (index: Int, der: PlatformBuffer, capacity: Int) -> Int,
    closeConnection: suspend () -> Unit,
    now: Instant,
    budget: HandshakeBudget,
) {
    if (platformTrust is PlatformChainTrust.InHandshake && verifiers.isEmpty()) return
    val chain = mutableListOf<PlatformBuffer>()
    try {
        readChain(bufferFactory, readChainDer, chain)
        if (chain.isEmpty()) {
            when (resumption) {
                is QuicResumptionOutcome.Resumed -> return
                is QuicResumptionOutcome.FullHandshake ->
                    throw TransportException(
                        TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
                    )
            }
        }
        // The platform store and the verifiers are the caller-visible part of the handshake: past its
        // budget the connect fails with the same typed bound an unanswered handshake does, and the catch
        // below closes the connection. A caller's own cancellation is not this bound and passes through.
        when (boundedOn(budget.until) { judge(serverName, platformTrust, verifiers, chain, now) }) {
            is OnClock.Done -> Unit
            OnClock.Passed -> throw ServerCheckOutlastedHandshake(budget.total)
        }
    } catch (t: Throwable) {
        val _ = runCatching { closeConnection() } // the refusal that follows is the answer
        throw t
    } finally {
        chain.forEach { it.freeNativeMemory() }
    }
}

private suspend fun judge(
    serverName: String,
    platformTrust: PlatformChainTrust,
    verifiers: List<ServerCertVerifier>,
    chain: List<PlatformBuffer>,
    now: Instant,
) {
    run {
        when (platformTrust) {
            PlatformChainTrust.InHandshake -> Unit
            is PlatformChainTrust.AfterHandshake ->
                when (
                    val verdict =
                        reportingStall(WaitKind.CertificateCheck) { platformTrust.evaluate(serverName, chain.map { it.managedCopy() }) }
                ) {
                    SystemTrustVerdict.Trusted -> Unit
                    is SystemTrustVerdict.Refused ->
                        throw TransportException(TransportFailure.Tls.ServerCertificateRejected(verdict.rejection))
                    is SystemTrustVerdict.Untrusted ->
                        throw TransportException(
                            TransportFailure.Tls.ServerCertificateRejected(
                                PeerCertificateRejection.UntrustedBySystem(serverName, verdict.failure),
                            ),
                        )
                }
        }
        for (verifier in verifiers) {
            when (val verdict = verifier.verify(PeerCertificateChain(serverName, chain.map { it.managedCopy() }, now))) {
                ServerCertVerdict.Trusted -> Unit
                is ServerCertVerdict.Rejected ->
                    throw TransportException(
                        TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.RejectedByVerifier(verdict.reason)),
                    )
            }
        }
    }
}

/** Read every certificate of the chain into [into], each positioned for reading. */
private suspend fun readChain(
    bufferFactory: BufferFactory,
    readChainDer: suspend (index: Int, der: PlatformBuffer, capacity: Int) -> Int,
    into: MutableList<PlatformBuffer>,
) {
    for (index in 0 until MAX_CHAIN_LENGTH + 1) {
        var capacity = INITIAL_CERT_CAPACITY
        while (true) {
            val der = bufferFactory.allocate(capacity.bytes)
            val len =
                try {
                    readChainDer(index, der, capacity)
                } catch (t: Throwable) {
                    der.freeNativeMemory()
                    throw t
                }
            when {
                len <= 0 -> {
                    der.freeNativeMemory()
                    return
                }
                len > capacity -> {
                    der.freeNativeMemory()
                    if (len > MAX_CERT_CAPACITY) {
                        throw TransportException(
                            TransportFailure.Tls.ServerCertificateRejected(
                                PeerCertificateRejection.CertificateTooLarge(len.bytes, MAX_CERT_CAPACITY.bytes),
                            ),
                        )
                    }
                    capacity = len
                }
                else -> {
                    if (index == MAX_CHAIN_LENGTH) {
                        der.freeNativeMemory()
                        throw TransportException(
                            TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.ChainTooLong(MAX_CHAIN_LENGTH)),
                        )
                    }
                    der.position(len)
                    der.resetForRead()
                    into += der
                    break
                }
            }
        }
    }
}

/**
 * The certificate in memory the garbage collector frees, positioned for reading, [this] left where it was. What a caller
 * of the check is handed must not hold [this] chain's pooled runs: a slice of a pooled buffer keeps its run out of the
 * pool until the slice is freed, and a verifier is never asked to free what it was lent.
 */
private fun PlatformBuffer.managedCopy(): PlatformBuffer {
    val copy = BufferFactory.managed().allocate(remaining().bytes)
    copyRemainingTo(copy)
    copy.resetForRead()
    return copy
}
