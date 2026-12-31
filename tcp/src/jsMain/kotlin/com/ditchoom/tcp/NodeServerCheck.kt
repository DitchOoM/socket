@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.transport.InsecureTlsApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.requireCertificateNames
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck

/** What a [NodeSocket] is dialled as. */
internal sealed interface NodeWire {
    data object Tcp : NodeWire

    /** TLS over TCP, the server held to [server]. */
    class Tls(
        val server: NodeServerCheck,
    ) : NodeWire
}

/** The options of a `tls.connect`: made by [NodeServerCheck.dial] alone, so none leaves the server's name to Node. */
internal external interface NodeTlsDial

/**
 * What a TLS client asks of its server's certificate: [check], for the [host] dialled. Node checks the chain. The name is ours, on each connection:
 * Node's own check is a function of the process that anything in it may replace (`tls.checkServerIdentity`), and it takes a common name.
 *
 * Node asks neither of a resumed session, and has no certificate of its server to ask about. Such a session was made by a connection to the same
 * host with the same checks ([TlsPeer]), and Node gives a session out only once those had passed ([NodeSessions.keepFrom]).
 */
internal class NodeServerCheck(
    private val check: CertificateCheck,
    private val host: Host,
) {
    /** [options] for the handshake over [transport]. */
    fun dial(
        options: Options,
        transport: Socket,
    ): NodeTlsDial {
        val dial = js("Object.assign({}, options)")
        dial.socket = transport
        // Node takes an Error it is given as the end of the connection.
        dial.checkServerIdentity = { _: String, certificate: dynamic ->
            try {
                requireName(certificate)
                undefined
            } catch (e: TransportException) {
                e
            }
        }
        return dial.unsafeCast<NodeTlsDial>()
    }

    @OptIn(InsecureTlsApi::class)
    private fun requireName(certificate: dynamic) {
        when (check) {
            CertificateCheck.Skipped -> Unit
            is CertificateCheck.Required ->
                when (check.hostname) {
                    HostnameCheck.Skipped -> Unit
                    HostnameCheck.Required -> requireCertificateNames(namesOf(certificate), host.certificateHost)
                }
            is CertificateCheck.PinnedKey, is CertificateCheck.ShortLivedCertificate, is CertificateCheck.VerifiersOnly ->
                throw TransportException(TlsFault.NotBuiltYet)
        }
    }

    /** Node's text of the names; a certificate without them, or none at all, has no such text. */
    private fun namesOf(certificate: dynamic): String {
        val text = certificate?.subjectaltname
        return if (jsTypeOf(text) == "string") text.unsafeCast<String>() else ""
    }
}
