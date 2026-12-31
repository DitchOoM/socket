package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TlsVersion
import com.ditchoom.trusttable.TABLE_HOST
import com.ditchoom.trusttable.TableAnswer
import com.ditchoom.trusttable.TableIdentity
import com.ditchoom.trusttable.TrustTableEngine
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.fail

/** A `tls` server on loopback that sends [chainPem] as it is and answers as a [SessionTlsServer] does. It asks for a certificate and takes any. */
internal class NodeChainServer private constructor(
    private val server: dynamic,
    private val connections: List<Socket>,
    private val transports: List<dynamic>,
    private val seen: () -> Int,
) {
    val port: Int = (server.address().port as Number).toInt()

    /** How many clients showed a certificate. */
    val clientCertificatesSeen: Int get() = seen()

    /** The server's ends of its connections, the newest last. */
    val peers: List<Socket> get() = connections

    /** Resets the TCP connection made last. */
    fun resetNewest() {
        transports.last().resetAndDestroy()
    }

    suspend fun close() {
        val closed = CompletableDeferred<Unit>()
        server.close { closed.complete(Unit) }
        connections.forEach { it.destroy() }
        closed.await()
    }

    companion object {
        suspend fun start(
            chainPem: String,
            keyPem: String,
            version: TlsVersion = TlsVersion.Tls13,
            greeting: String = "",
        ): NodeChainServer {
            val options: dynamic = js("({})")
            options.key = keyPem
            options.cert = chainPem
            options.minVersion = if (version == TlsVersion.Tls13) "TLSv1.3" else "TLSv1.2"
            options.maxVersion = options.minVersion
            options.requestCert = true
            options.rejectUnauthorized = false
            val connections = ArrayList<Socket>()
            var seen = 0
            val server: dynamic =
                nodeModule("tls").createServer(options) { peer: dynamic ->
                    if (peer.getPeerCertificate().subject != undefined) seen++
                    if (greeting.isNotEmpty()) peer.write(greeting)
                    peer.once("data") { _: dynamic ->
                        peer.write((if (peer.isSessionReused()) HandshakeSeen.Resumed else HandshakeSeen.Full).name)
                    }
                }
            server.on("secureConnection") { peer: dynamic ->
                connections.add(peer.unsafeCast<Socket>())
                peer.on("error") { _: dynamic -> }
            }
            val transports = ArrayList<dynamic>()
            server.on("connection") { transport: dynamic -> transports.add(transport) }
            server.on("tlsClientError") { _: dynamic -> }
            val listening = CompletableDeferred<Unit>()
            server.listen(0, "127.0.0.1") { listening.complete(Unit) }
            listening.await()
            return NodeChainServer(server, connections, transports) { seen }
        }
    }
}

/** TLS over TCP on Node in the table of server checks. */
internal class NodeTableEngine(
    private val version: TlsVersion,
    private val presentsAClientCertificate: Boolean = false,
    private val trust: NodeTrust = NodeTrust.Process,
) : TrustTableEngine {
    var opened = 0
        private set
    var clientCertificatesSeen = 0
        private set

    override suspend fun serving(
        identity: TableIdentity,
        block: suspend (port: Int) -> Unit,
    ) {
        val server = NodeChainServer.start(identity.chainPem, identity.keyPem, version)
        try {
            block(server.port)
        } finally {
            server.close()
            clientCertificatesSeen += server.clientCertificatesSeen
        }
    }

    override suspend fun dial(
        port: Int,
        check: CertificateCheck,
    ): TableAnswer {
        val tls = TlsConfig.Default.withCertificateCheck(check)
        val config = anyNameIsLoopback(if (presentsAClientCertificate) tls.withClientIdentity(testServerIdentity()) else tls)
        return try {
            NodeTcpConnection(config, NetworkBinding.DefaultRoute, trust).handshakeAs(TABLE_HOST, port).let { }
            opened++
            TableAnswer.Opens
        } catch (e: TransportException) {
            val why = NotOpened(e.failure, Dialed.Target(Dial(TABLE_HOST, port)))
            if (why is Untrusted) TableAnswer.of(why.why) else fail("$check: $why")
        }
    }
}
