@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TrustedRoots
import kotlin.time.Clock
import kotlin.time.Instant

/** The roots a connection gives to Node. */
internal sealed interface RootsGiven {
    /** None: Node judges the chain by its own, or the check looks at no chain. */
    data object None : RootsGiven

    sealed interface These : RootsGiven {
        val roots: NodeRoots
    }

    /** Node judges the chain by [roots], and nobody asks which path it took. */
    class ToNode(
        override val roots: NodeRoots,
    ) : These

    /** Beside Node's judgement the path to one of [roots] is walked here ([CheckedPath]). */
    class Walked(
        override val roots: NodeRoots,
    ) : These
}

/** The authorities [pems], a PEM block each: all that a connection with them trusts. [own] of them are the app's. */
internal class NodeRoots(
    private val pems: Array<String>,
    private val own: Set<String>,
) {
    /** Parsed for a path alone. A bundle of the system's may hold one that Node cannot read, and that it cannot trust either. */
    val certificates: List<NodeCertificate> by lazy {
        pems.mapNotNull { pem ->
            try {
                nodeCertificateOf(pem)
            } catch (_: Throwable) {
                null
            }
        }
    }

    private val ends: Set<String> by lazy {
        (certificates.filter { it.signedItself() } + own.map(::nodeCertificateOf)).mapTo(HashSet()) { it.fingerprint256 }
    }

    /** Whether a path is whole with [certificate]: a root that signed itself, or any of the app's own. */
    fun endWith(certificate: NodeCertificate): Boolean = certificate.fingerprint256 in ends

    /** Has a secure context made of [options] trust these and no other. */
    fun applyTo(options: dynamic) {
        options.ca = pems
        // OpenSSL ends a path only at a root that signed itself, unless told so. Node before 20.18 and 22.9 has no word for it.
        if (own.any { !nodeCertificateOf(it).signedItself() }) options.allowPartialTrustChain = true
    }

    /** Every connection's: Node parses the roots anew, about 5 ms, for a connection that names them itself. */
    val context: dynamic by lazy {
        val options: dynamic = js("({})")
        applyTo(options)
        refuseRenegotiation(options)
        stateMinimumTlsVersion(options, clientMinimumTlsVersion)
        nodeModule("tls").createSecureContext(options)
    }

    private fun NodeCertificate.signedItself(): Boolean = checkIssued(this) && isSignedBy(this)
}

/** The certificates client connections trust, and the TLS sessions made under that trust. */
internal class NodeTrust(
    /** The CA certificates the system trusts, read once; null is Node's own choice, which an app can change. */
    readRoots: () -> Array<String>?,
) {
    private val system by lazy(readRoots)

    /** What a check asked of the roots, and what the system's were then: another list of them is another trust. */
    private class Kept(
        val asked: TrustedRoots,
        val beside: Any,
        val roots: NodeRoots,
    )

    /** The one used last is first. An app that makes new roots for every connect fills no memory. */
    private var kept = emptyList<Kept>()

    private val ofNoSystem = TlsSessions<NodeSession> {}
    private var ofTheSystem = TlsSessions<NodeSession> {}
    private var madeUnder: Any? = null

    /**
     * The sessions a connection with [check] may resume. One that asks verifiers has a store of its own, which nobody else sees: a session shows
     * them no certificate.
     */
    fun sessions(check: CertificateCheck): TlsSessions<NodeSession> {
        if (check.verifiersToAsk().isNotEmpty()) return TlsSessions {}
        if (check !is CertificateCheck.Required || check.roots is TrustedRoots.Only) return ofNoSystem
        val now = systemNow()
        if (now !== madeUnder) {
            madeUnder = now
            ofTheSystem = TlsSessions {}
        }
        return ofTheSystem
    }

    /**
     * What a connection that trusts [asked] gives to Node. When the path is [walked] too, the system's roots have to be a list.
     *
     * @throws TransportException with [TlsFault.SystemRootsNotListed] when they are not.
     */
    fun rootsFor(
        asked: TrustedRoots,
        walked: Boolean,
    ): RootsGiven {
        if (asked == TrustedRoots.System && system == null && !walked) return RootsGiven.None
        val roots = listed(asked)
        return if (walked) RootsGiven.Walked(roots) else RootsGiven.ToNode(roots)
    }

    /**
     * The authorities [asked] for, as a list.
     *
     * @throws TransportException with [TlsFault.SystemRootsNotListed] when the system's have to be on it and are not known.
     */
    fun listed(asked: TrustedRoots): NodeRoots {
        val beside = if (asked is TrustedRoots.Only) Unit else systemNow()
        val found =
            kept.firstOrNull { it.asked == asked && it.beside === beside }
                ?: Kept(asked, beside, made(asked))
        kept = (listOf(found) + kept.filterNot { it.asked == asked }).take(MOST)
        return found.roots
    }

    private fun made(asked: TrustedRoots): NodeRoots =
        when (asked) {
            TrustedRoots.System -> NodeRoots(systemListed(), emptySet())
            is TrustedRoots.Only -> NodeRoots(asked.certificates.toTypedArray(), asked.certificates.toSet())
            is TrustedRoots.SystemAnd -> NodeRoots(systemListed() + asked.certificates, asked.certificates.toSet())
        }

    private fun systemNow(): Any = system ?: nodesOwnRoots()

    private fun systemListed(): Array<String> = system ?: nodesOwnRootsListed()

    companion object {
        /** How many sets of roots are kept at a time. */
        const val MOST = 16

        /** This process's. */
        val Process = NodeTrust { systemCaCertificates }
    }
}

/** Node's CA list: the same array until `tls.setDefaultCACertificates`, which came to Node after the getter did. */
private fun nodesOwnRoots(): Any {
    val tls: dynamic = nodeModule("tls")
    return if (tls.getCACertificates != null) tls.getCACertificates("default") else tls.rootCertificates
}

/** All that Node trusts where a connection names no root. */
@Suppress("UNCHECKED_CAST")
private fun nodesOwnRootsListed(): Array<String> {
    val listsThem = nodeModule("tls").getCACertificates != null
    // What OpenSSL's own store holds is listed nowhere; the operating system's is part of the list of a Node that has one.
    val unlisted = if (listsThem) listOf("--use-openssl-ca") else listOf("--use-openssl-ca", "--use-system-ca")
    unlisted.firstOrNull(::nodeWasStartedWith)?.let { throw TransportException(TlsFault.SystemRootsNotListed(it)) }
    val listed = nodesOwnRoots() as Array<String>
    return if (listsThem) listed else listed + extraCaFromEnvironment()
}

/** Whether Node was given [option], on its command line or in `NODE_OPTIONS`. */
private fun nodeWasStartedWith(option: String): Boolean {
    val onTheLine = js("process.execArgv").unsafeCast<Array<String>>()
    val inTheEnvironment: dynamic = js("process.env.NODE_OPTIONS")
    val words = if (jsTypeOf(inTheEnvironment) == "string") inTheEnvironment.unsafeCast<String>().split(' ', '"') else emptyList()
    return option in onTheLine || option in words
}

/** A session Node made, not offered after [until]. */
internal class NodeSession(
    val made: Any,
    val until: Instant,
)

/** One connection's part in resuming [sessions] with [peer]: it offers one, and keeps those it is given once its server passed. */
internal class NodeSessions(
    private val sessions: TlsSessions<NodeSession>,
    private val peer: TlsPeer,
    private val calendar: Clock,
) {
    private sealed interface Server {
        data object NotJudged : Server

        class Passed(
            val until: Instant,
        ) : Server
    }

    private var server: Server = Server.NotJudged

    /** How long the server's certificate stands that made the session on offer. */
    private var offeredUntil: Instant = Instant.DISTANT_FUTURE

    fun offerOn(options: Options) =
        sessions.take(peer) {
            if (calendar.now() <= it.until) {
                options.asDynamic().session = it.made
                offeredUntil = it.until
            }
        }

    /** The server passed the whole check, by a certificate that stands [until] then. */
    fun passed(until: Instant) {
        server = Server.Passed(until)
    }

    /** The server showed no certificate: it resumed the session on offer. */
    fun resumed() = passed(offeredUntil)

    fun keepFrom(socket: Socket) = socket.on("session") { keep(it) }

    /** A resumed TLS 1.2 connection is given no new session: the one it resumed may be resumed again. */
    fun handshakeDone(socket: Socket) {
        val tls = socket.asDynamic()
        if (tls.isSessionReused() as Boolean && tls.getProtocol() != "TLSv1.3") keep(tls.getSession() as Any)
    }

    private fun keep(session: Any) {
        when (val now = server) {
            Server.NotJudged -> Unit
            is Server.Passed -> sessions.keep(peer, NodeSession(session, now.until))
        }
    }
}
