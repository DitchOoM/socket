package com.ditchoom.tcp

import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.LocalStall
import com.ditchoom.io.readDescriptorLimit
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.ChainVerdict
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.HeardAlert
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.sentByPeer
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.khronos.webgl.Uint8Array
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration

// JavaScript setTimeout/clearTimeout
private fun jsSetTimeout(
    handler: () -> Unit,
    timeout: Int,
): dynamic = js("setTimeout(handler, timeout)")

private fun jsClearTimeout(handle: dynamic) {
    js("clearTimeout(handle)")
}

internal suspend fun connect(
    wire: NodeWire,
    tcpOptions: Options,
    dialed: Dialed,
    timeout: Duration? = null,
): Socket = connect(wire, tcpOptions, timeout, emptyList(), dialed) {}

/**
 * [connect], where a TLS server's `no_application_protocol` alert fails it with [TransportFailure.Tls.NoApplicationProtocol] naming
 * [offered]. [onCreated] has the socket before it connects.
 */
internal suspend fun connect(
    wire: NodeWire,
    tcpOptions: Options,
    timeout: Duration?,
    offered: List<ApplicationProtocol>,
    dialed: Dialed,
    onCreated: (Socket) -> Unit,
): Socket {
    var netSocket: Socket? = null
    var throwable: Throwable? = null
    // The app's verifiers run under it: cancelled with the connect that waits for them, which does not wait for the cancel to be heard.
    val asking = Job()
    try {
        suspendCancellableCoroutine<Unit> { cont ->
            var timeoutHandle: dynamic = null

            fun opened() {
                if (timeoutHandle != null) jsClearTimeout(timeoutHandle)
                if (!cont.isCompleted) cont.resume(Unit)
            }

            fun failed(
                socket: Socket,
                why: TransportFailure,
            ) {
                if (timeoutHandle != null) jsClearTimeout(timeoutHandle)
                socket.destroy()
                if (!cont.isCompleted) cont.resumeWithException(TransportException(why))
            }

            // The app has nothing of the connection yet, and none of its bytes is on the way: Node keeps what the server sends until it is read.
            fun judge(
                secure: Socket,
                by: NodeServerCheck,
            ) {
                fun end(verdict: NodeVerdict.Last) =
                    when (verdict) {
                        NodeVerdict.Accepted -> opened()
                        is NodeVerdict.Refused -> failed(secure, verdict.failure)
                    }
                when (val verdict = by.judge(secure)) {
                    is NodeVerdict.Last -> end(verdict)
                    is NodeVerdict.UpToTheApp -> {
                        // A server that goes away meanwhile ends the wait: an error does so below, and this is an end without one.
                        secure.on("close") { _ -> failed(secure, TransportFailure.Closed.EndOfStream) }
                        // Linux tells some resets as an end: a write took the error, and the read after it finds nothing. A server that has only
                        // said all it had to say is still there, and the verifier goes on.
                        secure.on("end") { _ -> if (secure.hasLostItsPeer()) failed(secure, TransportFailure.Closed.ConnectionReset()) }
                        // From this turn on, so that a verifier that does not suspend refuses before this side's last flight is written.
                        CoroutineScope(asking + Dispatchers.Default).launch(start = CoroutineStart.UNDISPATCHED) { end(verdict.ask()) }
                    }
                }
            }

            val socket =
                when (wire) {
                    is NodeWire.Tls -> {
                        // The TCP socket under the TLS layer is made here, so that an abort can reset it (Node cannot reset a TLSSocket).
                        // It connects as `tls.connect` would have connected it (same options, a literal address and no Node racing),
                        // and `tls.connect` then runs the handshake over it with the same options and this socket.
                        val transport = nodeNet().connect(tcpOptions) {}
                        val secure = nodeTls().connect(wire.server.dial(tcpOptions, transport))
                        secure.on("secureConnect") { judge(secure, wire.server) }
                        secure.asDynamic()[TRANSPORT] = transport
                        secure
                    }
                    NodeWire.Tcp -> nodeNet().connect(tcpOptions) { opened() }
                }

            onCreated(socket)

            // Set connection timeout if specified
            if (timeout != null) {
                timeoutHandle =
                    jsSetTimeout({
                        if (!cont.isCompleted) {
                            socket.destroy()
                            cont.resumeWithException(
                                TransportException(
                                    TransportFailure.Timeout.Connect(timeout, dialed, LocalStall.Unsupported),
                                ),
                            )
                        }
                    }, timeout.inWholeMilliseconds.toInt())
            }

            socket.on("error") { e ->
                if (timeoutHandle != null) jsClearTimeout(timeoutHandle)
                if (!cont.isCompleted) {
                    if (wire is NodeWire.Tcp && isResetAtConnect(e)) {
                        // The kernel reports a reset on a connect only after the peer's SYN-ACK (a refusal is ECONNREFUSED): the peer
                        // accepted and reset, which every other platform reports as a connection whose reads end with the reset.
                        socket.asDynamic()[RESET_AT_CONNECT] = true
                        cont.resume(Unit)
                        return@on
                    }
                    cont.resumeWithException(
                        when {
                            // Our own check's ([NodeServerCheck]), as Node was given it.
                            e is TransportException -> e
                            errorCode(e) == NO_APPLICATION_PROTOCOL_ALERT ->
                                TransportException(TransportFailure.Tls.NoApplicationProtocol(offered))
                            else -> wrapNodeError(e, WhileDialing.To(dialed), trustStore = wire.trustStore)
                        },
                    )
                }
            }
            netSocket = socket
            cont.invokeOnCancellation { throwableLocal ->
                if (timeoutHandle != null) jsClearTimeout(timeoutHandle)
                socket.removeAllListeners()
                socket.end { }
                socket.destroy()
                throwable = throwableLocal
            }
        }
    } catch (t: Throwable) {
        val throwableLocal = throwable
        if (throwableLocal != null) {
            throw throwableLocal
        } else {
            throw t
        }
    } finally {
        asking.cancel()
    }
    return netSocket!!
}

private val NodeWire.trustStore: TrustStoreUsed
    get() =
        when (this) {
            NodeWire.Tcp -> TrustStoreUsed.NotReported
            is NodeWire.Tls -> server.trustStore
        }

internal suspend fun Socket.write(buffer: Uint8Array) {
    suspendCancellableCoroutine {
        write(buffer) {
            it.resume(Unit)
        }
        it.invokeOnCancellation {
            removeAllListeners()
            end { }
            destroy()
        }
    }
}

/**
 * Maps a Node.js error object to the appropriate [TransportException] subtype, by its `code` (libuv's name, or Node's own `ERR_*`), never
 * by the words of its message. Each row cites platform-error-map-2026-12-20 section 11.6 (N-rows). A code with no row is [IoFault.Unmapped],
 * the code kept raw.
 */
internal fun wrapNodeError(
    e: dynamic,
    context: WhileDialing,
    /** What is known of the peer of an open connection. */
    peer: PeerProof = PeerProof.None,
    host: NodeHost = NodeHost.running,
    /** The roots a dialled server's chain was held to. */
    trustStore: TrustStoreUsed = TrustStoreUsed.NotReported,
): TransportException {
    val errorStr = e.toString() as String
    val code = errorCode(e)
    val detail = PlatformDetail.Text(errorStr)
    val heard = nodeHeardAlert(code.orEmpty(), errorStr)
    val raw: PlatformCode.Node = if (code == null) PlatformCode.Node.NoCode else PlatformCode.Node.Code(code)

    return when {
        code == "ECONNREFUSED" ->
            connectFailure(context, { context.rejected(raw, detail) }) {
                TransportException(TransportFailure.Connect.Refused(it, detail))
            }
        // N5b (libuv unix/stream.c, linux tcp_timer.c:263-294 / xnu tcp_timer.c:1119-1120; win/error.c:165-166): the kernel's TCP gave up on a read or write.
        code == "ETIMEDOUT" && context is WhileDialing.Not ->
            TransportException(TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered, detail))
        // N6 (win/error.c:100-101,131-132): on a read or write these are L8 / X5, the ICMP errno the kernel kept when its timer gave up.
        (code == "ENETUNREACH" || code == "EHOSTUNREACH" || code == "EHOSTDOWN") && context is WhileDialing.Not ->
            TransportException(TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered, detail))
        // ENETDOWN: this device's own network is down, which no timer had to find out.
        code == "ENETDOWN" && context is WhileDialing.Not ->
            TransportException(TransportFailure.Closed.LinkLost(LossKind.NetworkGone, detail))
        // N22 (linux tcp_diag.c:642-653, android netd NetlinkHandler.cpp:124-155): the system destroyed the socket. On Windows this is WSAECONNABORTED,
        // which the JVM there words "Software caused connection abort" and JvmExceptionMapping files the same way. libuv (win/tcp.c, Node 20 to 24) passes
        // it on from a connect and from a write that Windows answered at once (uv__tcp_try_write). A read tells it as ECONNRESET, which nothing
        // here can tell from the peer's reset, and a queued write as ECANCELED: see N14.
        code == "ECONNABORTED" && context is WhileDialing.Not ->
            TransportException(TransportFailure.Closed.LinkLost(LossKind.DestroyedByOs, detail))
        // N22 at connect (linux af_inet.c:733-736; libuv unix/tcp.c passes the connect errno through): destroyed while connecting. Windows too, as above.
        code == "ECONNABORTED" && context is WhileDialing.To ->
            TransportException(TransportFailure.Connect.LinkLost(context.dialed, LossKind.DestroyedByOs, detail))
        // N5 (L9 / X4): the kernel's SYN retransmissions went unanswered. Not our deadline, which is Timeout.Connect.
        code == "ETIMEDOUT" ->
            connectFailure(
                context,
                { context.unmapped(raw, detail) },
            ) { TransportException(TransportFailure.Connect.OsTimedOut(it, detail)) }
        code == "ECONNRESET" ->
            TransportException(TransportFailure.Closed.ConnectionReset(detail))
        code == "EPIPE" ->
            TransportException(TransportFailure.Closed.BrokenPipe(detail))
        code == "ENETUNREACH" || code == "ENETDOWN" ->
            connectFailure(
                context,
                { context.unmapped(raw, detail) },
            ) { TransportException(TransportFailure.Connect.NetworkUnreachable(it, detail)) }
        code == "EHOSTUNREACH" ->
            connectFailure(
                context,
                { context.unmapped(raw, detail) },
            ) { TransportException(TransportFailure.Connect.HostUnreachable(it, detail)) }
        code == "EMFILE" || code == "ENFILE" -> {
            val exhaustion =
                DescriptorExhaustion(
                    if (code == "ENFILE") DescriptorTable.System else DescriptorTable.Process,
                    readDescriptorLimit(),
                )
            reasonFailure(context, TransportFailure.Resource.DescriptorsExhausted(exhaustion, detail)) {
                TransportException(TransportFailure.Connect.DescriptorsExhausted(it, exhaustion, detail))
            }
        }
        code == "ENOMEM" || code == "ENOBUFS" ->
            reasonFailure(context, TransportFailure.Resource.OutOfMemory(detail)) {
                TransportException(TransportFailure.Connect.OutOfMemory(it, detail))
            }
        // N10 (errors.html "DNS failure of either EAI_NODATA or EAI_NONAME"; dns.html ENOTFOUND, also of a lookup that failed): no address, and not why.
        (code == "ENOTFOUND" || code == "EAI_NONAME" || code == "EAI_NODATA") && context is WhileDialing.To ->
            when (val target = context.dialed.dial.identity) {
                is Host.Name -> TransportException(TransportFailure.UnknownHost.ResolveFailed(target, ResolveFailure.Unexplained))
                is Host.Literal -> TransportException(TransportFailure.Connect.Unclassified(context.dialed, detail))
            }
        // N11 (libuv "temporary failure in name resolution"): the resolver could not answer now.
        code == "EAI_AGAIN" && context is WhileDialing.To ->
            when (val target = context.dialed.dial.identity) {
                is Host.Name -> TransportException(TransportFailure.UnknownHost.ResolveFailed(target, ResolveFailure.TimedOut))
                is Host.Literal -> TransportException(TransportFailure.Connect.Unclassified(context.dialed, detail))
            }
        // N13 (errors.html, net.html): at a listen.
        context is WhileDialing.Binding && code == "EADDRINUSE" ->
            TransportException(
                TransportFailure.Listen.AddressInUse(context.port, detail),
            )
        context is WhileDialing.Binding && code == "EADDRNOTAVAIL" -> TransportException(TransportFailure.Listen.AddressNotLocal(detail))
        context is WhileDialing.Binding && code == "EACCES" ->
            TransportException(
                TransportFailure.Listen.PermissionDenied(context.port, detail),
            )
        // L18: a firewall or a policy of this system, as it is on Linux.
        context is WhileDialing.To && (code == "EACCES" || code == "EPERM") ->
            TransportException(
                TransportFailure.Connect.AccessDenied(context.dialed, NetworkAccess.SystemPolicy, detail),
            )
        // X9 / L22: at a connect, EADDRNOTAVAIL is no free local port, on every unix.
        context is WhileDialing.To && code == "EADDRNOTAVAIL" ->
            TransportException(
                TransportFailure.Connect.NoLocalPort(context.dialed, detail),
            )
        // On Windows libuv renames WSAECONNABORTED of a queued write to this (win/tcp.c, uv__process_tcp_write_req). A write that was cancelled because
        // its socket had been closed under it says the same, and is answered with what closed the socket before it gets here (NodeSocket.writeFailure).
        code == "ECANCELED" && context is WhileDialing.Not && host == NodeHost.Windows ->
            TransportException(TransportFailure.Closed.LinkLost(LossKind.DestroyedByOs, detail))
        // N14 (libuv "operation canceled"): our own close of the handle with a pending connect or write.
        code == "ECANCELED" -> TransportException(ClosedFault.ClosedDuring(context.site))
        // N15 (net.js:1006,1015; errors.html): a write on a socket that is destroyed or ended, both ours.
        code == "ERR_SOCKET_CLOSED" || code == "ERR_SOCKET_CLOSED_BEFORE_CONNECTION" || code == "ERR_STREAM_DESTROYED" ->
            TransportException(ClosedFault.Closed)
        code == "ERR_STREAM_WRITE_AFTER_END" -> TransportException(ClosedFault.WriteFinished)
        code == "EINVAL" && host == NodeHost.Mac && context.isToThisHostItself() ->
            TransportException(TransportFailure.Connect.Refused(context.dialed, detail))
        // N17 (libuv descriptions: "bad file descriptor", "bad address in system call argument"...): our own call was wrong.
        code in CALL_REJECTED_CODES -> TransportException(context.rejected(raw, detail))
        // Node.js surfaces TLS cert validation failures with OpenSSL X.509 error codes (DEPTH_ZERO_SELF_SIGNED_CERT etc.), and its own name check
        // as ERR_TLS_CERT_ALTNAME_INVALID. At a dial they are the system's verdict on the server's chain, worded as every other platform words it: a
        // ServerCertificateRejected with the portable ChainFault, never the answer of the app's own verifier. The error message for these doesn't always
        // contain "ERR_TLS" or "SSL", so the catch-all below would miss them and they would leak as unmapped.
        code != null && isNodeChainCode(code) && context is WhileDialing.To ->
            TransportException(
                TransportFailure.Tls.ServerCertificateRejected(
                    PeerCertificateRejection.ChainNotVerified(
                        context.dialed.dial.identity.certificateHost,
                        ChainVerdict(nodeChainFault(code), nodeVerifyError(code, errorStr)),
                        trustStore,
                        PresentedChain.NotReported,
                    ),
                ),
            )
        // On an open connection (a renegotiation), no dial's chain is meant: the TLS stack's word for it.
        code != null && isNodeChainCode(code) ->
            TransportException(TlsFault.CertificateInvalid(detail))
        // OpenSSL's reason for bytes that are no TLS record: a login page or a proxy that answers in plain HTTP, say. It presented no certificate,
        // so it is not the server.
        code == "ERR_SSL_WRONG_VERSION_NUMBER" && context is WhileDialing.To ->
            TransportException(TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate))
        // The peer's alert, by the number OpenSSL writes into its text ("SSL alert number 48") or by the alert in Node's code.
        heard is HeardAlert.Told -> TransportException(heard.alert.sentByPeer(context.tlsPhase, peer))
        errorStr.contains("ERR_TLS") || errorStr.contains("SSL") ->
            TransportException(TlsFault.Platform(detail))
        // N9, N16, N19, N21 (win/error.c:172 UNKNOWN; net.js:1186-1190) and every other name: kept raw, never retried as it is.
        else ->
            TransportException(context.unmapped(raw, detail))
    }
}

/** The libuv codes of a call the library made wrongly (N17): a bad descriptor, address, family, state or option. */
private val CALL_REJECTED_CODES =
    setOf(
        "EBADF",
        "EFAULT",
        "EINVAL",
        "ENOTSOCK",
        "EAFNOSUPPORT",
        "EDESTADDRREQ",
        "EISCONN",
        "EALREADY",
        "EPROTOTYPE",
        "EPROTONOSUPPORT",
        "ENOPROTOOPT",
        "EMSGSIZE",
    )

/**
 * The OS Node runs on, as far as the error mapping cares. The mapper takes it as an input; [NodeHost.running] is the one
 * place `process.platform` is read.
 */
internal sealed interface NodeHost {
    data object Windows : NodeHost

    /** macOS, which refuses a connect of a socket to itself with EINVAL ([isToThisHostItself]). */
    data object Mac : NodeHost

    data object Other : NodeHost

    companion object {
        /** Read once at the edge: `process` does not exist in a browser, which is not Windows. */
        val running: NodeHost =
            when (js("typeof process !== 'undefined' ? process.platform : ''") as String) {
                "win32" -> Windows
                "darwin" -> Mac
                else -> Other
            }
    }
}

/** Node's `code` for the error [e], when it has one. */
private fun errorCode(e: dynamic): String? =
    try {
        e.code as? String
    } catch (_: Throwable) {
        null
    }

/**
 * The alert of the peer behind a TLS error of Node: the number OpenSSL puts in its text for a fatal alert it received, else the alert
 * its reason names in Node's code (`ERR_SSL_TLSV1_ALERT_UNKNOWN_CA`, `ERR_SSL_TLSV13_ALERT_CERTIFICATE_REQUIRED`). Neither: the platform told none.
 */
internal fun nodeHeardAlert(
    code: String,
    words: String,
): HeardAlert {
    alertNumber.find(words)?.let { return HeardAlert.numbered(it.groupValues[1].toInt()) }
    val named = alertCode.matchEntire(code) ?: return HeardAlert.NotTold
    return HeardAlert.named(named.groupValues[1].lowercase())
}

private val alertNumber = Regex("""SSL alert number (\d{1,3})""")
private val alertCode = Regex("""ERR_SSL_(?:SSLV3|TLSV1|TLSV13)_ALERT_([A-Z0-9_]+)""")

/** Node's code for a TLS server's `no_application_protocol` alert (RFC 7301 §3.2). */
private const val NO_APPLICATION_PROTOCOL_ALERT = "ERR_SSL_TLSV1_ALERT_NO_APPLICATION_PROTOCOL"

private const val ERR_TLS_CERT_ALTNAME_INVALID = "ERR_TLS_CERT_ALTNAME_INVALID"

/** Node's X509 verification codes (`error.code`: the `X509_V_ERR_*` name without its prefix, or Node's own name check) as the portable fault. */
private val nodeChainFaults: Map<String, ChainFault> =
    mapOf(
        "CERT_HAS_EXPIRED" to ChainFault.Expired,
        "CRL_HAS_EXPIRED" to ChainFault.Expired,
        "CERT_NOT_YET_VALID" to ChainFault.NotYetValid,
        "CRL_NOT_YET_VALID" to ChainFault.NotYetValid,
        "UNABLE_TO_VERIFY_LEAF_SIGNATURE" to ChainFault.UntrustedIssuer,
        "DEPTH_ZERO_SELF_SIGNED_CERT" to ChainFault.UntrustedIssuer,
        "SELF_SIGNED_CERT_IN_CHAIN" to ChainFault.UntrustedIssuer,
        "UNABLE_TO_GET_ISSUER_CERT" to ChainFault.UntrustedIssuer,
        "UNABLE_TO_GET_ISSUER_CERT_LOCALLY" to ChainFault.UntrustedIssuer,
        "CERT_UNTRUSTED" to ChainFault.UntrustedIssuer,
        ERR_TLS_CERT_ALTNAME_INVALID to ChainFault.NameMismatch,
        "CERT_SIGNATURE_FAILURE" to ChainFault.Other,
        "CERT_REVOKED" to ChainFault.Other,
        "INVALID_CA" to ChainFault.Other,
        "PATH_LENGTH_EXCEEDED" to ChainFault.Other,
        "INVALID_PURPOSE" to ChainFault.Other,
        "CERT_REJECTED" to ChainFault.Other,
        "CERT_CHAIN_TOO_LONG" to ChainFault.Other,
        "CRL_SIGNATURE_FAILURE" to ChainFault.Other,
        "UNABLE_TO_GET_CRL" to ChainFault.Other,
        "UNABLE_TO_DECRYPT_CERT_SIGNATURE" to ChainFault.Other,
        "UNABLE_TO_DECRYPT_CRL_SIGNATURE" to ChainFault.Other,
        "UNABLE_TO_DECODE_ISSUER_PUBLIC_KEY" to ChainFault.Other,
        "ERROR_IN_CERT_NOT_BEFORE_FIELD" to ChainFault.Other,
        "ERROR_IN_CERT_NOT_AFTER_FIELD" to ChainFault.Other,
        "ERROR_IN_CRL_LAST_UPDATE_FIELD" to ChainFault.Other,
        "ERROR_IN_CRL_NEXT_UPDATE_FIELD" to ChainFault.Other,
        // Every rule of OpenSSL's that Node has no name for (`X509Pointer::ErrorCode`).
        "UNSPECIFIED" to ChainFault.Other,
    )

/** Whether [code] is one of Node's verdicts on a certificate chain. The one table of the client's dial and of the server's look at a client's chain. */
internal fun isNodeChainCode(code: String): Boolean = code in nodeChainFaults

/** The portable fault of a Node chain verdict ([isNodeChainCode]); any other code is [ChainFault.Other]. */
internal fun nodeChainFault(code: String): ChainFault = nodeChainFaults[code] ?: ChainFault.Other

/** The verifier's own error for a log: openssl/x509_vfy.h's number where the code has one, else 0 (Node's own name check has none), and Node's text. */
internal fun nodeVerifyError(
    code: String,
    text: String,
): PlatformVerifyError.X509 =
    PlatformVerifyError.X509(
        when (code) {
            "CERT_NOT_YET_VALID" -> 9
            "CERT_HAS_EXPIRED" -> 10
            "DEPTH_ZERO_SELF_SIGNED_CERT" -> 18
            "SELF_SIGNED_CERT_IN_CHAIN" -> 19
            "UNABLE_TO_GET_ISSUER_CERT_LOCALLY" -> 20
            "UNABLE_TO_VERIFY_LEAF_SIGNATURE" -> 21
            else -> 0
        },
        text.ifEmpty { code },
    )

/** Whether libuv cancelled the call because its socket was closed under it: [error] says nothing of why it was closed. */
internal fun isCancelled(error: dynamic): Boolean = errorCode(error) == "ECANCELED"

/**
 * Whether the system no longer knows whom the TCP socket under this one is connected to: the connection is gone, and not only finished by the
 * peer. Node keeps the peer's address of its own properties, so its handle is asked; one that cannot be asked has not lost anybody.
 */
private fun Socket.hasLostItsPeer(): Boolean {
    val handle = asDynamic()[TRANSPORT]?._handle
    if (handle == null || handle.getpeername == undefined) return false
    return handle.getpeername(js("({})")) != 0
}

private fun isResetAtConnect(e: dynamic): Boolean = errorCode(e) == "ECONNRESET" && e.syscall == "connect"

/** Marks a socket whose connect ended in a reset: the connection was made, then reset. */
private const val RESET_AT_CONNECT = "ditchoomResetAtConnect"

/** Whether [connect] found this socket reset before its `connect` event (a connection made, then reset). */
internal val Socket.resetAtConnect: Boolean get() = asDynamic()[RESET_AT_CONNECT] == true

/**
 * Whether a `listen` can sit over a live listener on an overlapping address, so that the listener probes first. Darwin, the BSDs and
 * Windows let it through: a wildcard and a specific address share a port, and the listener on the specific address takes the
 * connections to it (measured on Windows 11 with Node 24: a wildcard listener, then 127.0.0.1 on the same port, both accepted, and the
 * reverse; Microsoft's "Using SO_REUSEADDR and SO_EXCLUSIVEADDRUSE" says the same of two sockets with no options). Only Linux refuses a
 * true overlap in `listen` itself, and a probe there also refuses a listener on an address the bind does not overlap. Read once at the
 * edge, as [NodeHost.running] is.
 */
internal sealed interface OverlapGuard {
    data object KernelRefuses : OverlapGuard

    data object ProbeFirst : OverlapGuard

    companion object {
        /** The guard of a host whose `process.platform` is [platform]. */
        fun of(platform: String): OverlapGuard = if (platform == "linux") KernelRefuses else ProbeFirst

        val running: OverlapGuard = of(js("typeof process !== 'undefined' ? process.platform : ''") as String)
    }
}
