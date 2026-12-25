@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.nodeModule

/** The certificates client connections trust, and the TLS sessions made under that trust. */
internal class NodeTrust(
    /** The CA certificates to trust, read once; null is Node's own choice, which an app can change. */
    readRoots: () -> Array<String>?,
) {
    private val roots by lazy(readRoots)

    /** Every connection's: Node parses the roots anew, about 5 ms, for a connection that names them itself. */
    private val context: dynamic by lazy {
        val options: dynamic = js("({})")
        options.ca = roots
        refuseRenegotiation(options)
        stateMinimumTlsVersion(options, clientMinimumTlsVersion)
        nodeModule("tls").createSecureContext(options)
    }

    private val unchecked = TlsSessions<Any> {}
    private var checked = TlsSessions<Any> {}
    private var checkedUnder: Any? = null

    /** The sessions of connections that check their server, or of those that don't. */
    fun sessions(checking: Boolean): TlsSessions<Any> {
        if (!checking) return unchecked
        val now = roots ?: nodesOwnRoots()
        if (now !== checkedUnder) {
            checkedUnder = now
            checked = TlsSessions {}
        }
        return checked
    }

    /** The CA certificates this trust names itself, or null where Node's own apply. */
    fun rootsOrNull(): Array<String>? = roots

    /** Has the connection [options] makes check its server's certificate against this trust. */
    fun checkWith(options: Options) {
        if (roots != null) options.asDynamic().secureContext = context
    }

    companion object {
        /** This process's. */
        val Process = NodeTrust { systemCaCertificates }
    }
}

/** Node's CA list: the same array until `tls.setDefaultCACertificates`, which came to Node after the getter did. */
private fun nodesOwnRoots(): Any {
    val tls: dynamic = nodeModule("tls")
    return if (tls.getCACertificates != null) tls.getCACertificates("default") else tls.rootCertificates
}

/** One connection's part in resuming [sessions] with [peer]: it offers one, and keeps those it is given. */
internal class NodeSessions(
    private val sessions: TlsSessions<Any>,
    private val peer: TlsPeer,
) {
    fun offerOn(options: Options) = sessions.take(peer) { options.asDynamic().session = it }

    /** Node emits a session only once the server's certificate was checked, if it is to be. */
    fun keepFrom(socket: Socket) = socket.on("session") { sessions.keep(peer, it) }

    /** A resumed TLS 1.2 connection is given no new session: the one it resumed may be resumed again. */
    fun handshakeDone(socket: Socket) {
        val tls = socket.asDynamic()
        if (tls.isSessionReused() as Boolean && tls.getProtocol() != "TLSv1.3") sessions.keep(peer, tls.getSession() as Any)
    }
}
