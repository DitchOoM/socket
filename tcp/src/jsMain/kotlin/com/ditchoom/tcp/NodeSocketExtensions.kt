package com.ditchoom.tcp

import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.LocalStall
import com.ditchoom.io.readDescriptorLimit
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NoApplicationProtocolException
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SSLHandshakeFailedException
import com.ditchoom.transport.SSLProtocolException
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketConnectionException
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.SocketIOException
import com.ditchoom.transport.SocketTimeoutException
import com.ditchoom.transport.SocketUnknownHostException
import com.ditchoom.transport.TimeoutContext
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.Unresolved
import com.ditchoom.transport.tls.ApplicationProtocol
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
    tls: Boolean,
    tcpOptions: Options,
    dialed: Dialed,
    timeout: Duration? = null,
): Socket = connect(tls, tcpOptions, timeout, emptyList(), dialed) {}

/**
 * [connect], where a TLS server's `no_application_protocol` alert fails it with [NoApplicationProtocolException] naming
 * [offered]. [onCreated] has the socket before it connects.
 */
internal suspend fun connect(
    tls: Boolean,
    tcpOptions: Options,
    timeout: Duration?,
    offered: List<ApplicationProtocol>,
    dialed: Dialed,
    onCreated: (Socket) -> Unit,
): Socket {
    var netSocket: Socket? = null
    var throwable: Throwable? = null
    try {
        suspendCancellableCoroutine<Unit> { cont ->
            var timeoutHandle: dynamic = null

            val socket =
                if (tls) {
                    // The TCP socket under the TLS layer is made here, so that an abort can reset it (Node cannot reset a TLSSocket).
                    // It connects as `tls.connect` would have connected it (same options, so the same lookup and address racing),
                    // and `tls.connect` then runs the handshake over it with the same options and this socket.
                    val transport = Net.connect(tcpOptions) {}
                    val over = js("Object.assign({}, tcpOptions)")
                    over.socket = transport
                    val secure =
                        NodeTlsModule.connect(over.unsafeCast<Options>()) {
                            if (timeoutHandle != null) jsClearTimeout(timeoutHandle)
                            if (!cont.isCompleted) {
                                cont.resume(Unit)
                            }
                        }
                    secure.asDynamic()[TRANSPORT] = transport
                    secure
                } else {
                    Net.connect(tcpOptions) {
                        if (timeoutHandle != null) jsClearTimeout(timeoutHandle)
                        if (!cont.isCompleted) {
                            cont.resume(Unit)
                        }
                    }
                }

            onCreated(socket)

            // Set connection timeout if specified
            if (timeout != null) {
                timeoutHandle =
                    jsSetTimeout({
                        if (!cont.isCompleted) {
                            socket.destroy()
                            cont.resumeWithException(
                                SocketTimeoutException(TimeoutContext.Connect(timeout, dialed), LocalStall.Unsupported),
                            )
                        }
                    }, timeout.inWholeMilliseconds.toInt())
            }

            socket.on("error") { e ->
                if (timeoutHandle != null) jsClearTimeout(timeoutHandle)
                if (!cont.isCompleted) {
                    if (!tls && isResetAtConnect(e)) {
                        // The kernel reports a reset on a connect only after the peer's SYN-ACK (a refusal is ECONNREFUSED): the peer
                        // accepted and reset, which every other platform reports as a connection whose reads end with the reset.
                        socket.asDynamic()[RESET_AT_CONNECT] = true
                        cont.resume(Unit)
                        return@on
                    }
                    cont.resumeWithException(
                        if (errorCode(e) == NO_APPLICATION_PROTOCOL_ALERT) {
                            NoApplicationProtocolException(offered)
                        } else {
                            wrapNodeError(e, WhileDialing.To(dialed))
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
    }
    return netSocket!!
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
 * Maps a Node.js error object to the appropriate [SocketException] subtype.
 */
internal fun wrapNodeError(
    e: dynamic,
    context: WhileDialing,
): SocketException {
    val errorStr = e.toString() as String
    val code = errorCode(e)

    return when {
        code == "ECONNREFUSED" ->
            connectFailure(context, PlatformDetail.Text(errorStr)) { SocketConnectionException.Refused(it, PlatformDetail.of(errorStr)) }
        code == "ETIMEDOUT" ->
            SocketTimeoutException(TimeoutContext.Platform(PlatformDetail.Text("Connection timed out: $errorStr")), LocalStall.Unsupported)
        code == "ECONNRESET" ->
            SocketClosedException.ConnectionReset(PlatformDetail.Text(errorStr))
        code == "EPIPE" ->
            SocketClosedException.BrokenPipe(PlatformDetail.Text(errorStr))
        code == "ENETUNREACH" ->
            connectFailure(
                context,
                PlatformDetail.Text(errorStr),
            ) { SocketConnectionException.NetworkUnreachable(it, PlatformDetail.Text(errorStr)) }
        code == "EHOSTUNREACH" ->
            connectFailure(
                context,
                PlatformDetail.Text(errorStr),
            ) { SocketConnectionException.HostUnreachable(it, PlatformDetail.Text(errorStr)) }
        code == "EMFILE" || code == "ENFILE" -> {
            val exhaustion =
                DescriptorExhaustion(
                    if (code ==
                        "ENFILE"
                    ) {
                        DescriptorTable.System
                    } else {
                        DescriptorTable.Process
                    },
                    readDescriptorLimit(),
                )
            connectFailure(context, PlatformDetail.Text(errorStr)) {
                SocketConnectionException.Other(
                    ConnectionFailureReason.DescriptorsExhausted(exhaustion),
                    it,
                    PlatformDetail.Text(errorStr),
                )
            }
        }
        errorStr.contains("getaddrinfo") ->
            when (context) {
                is WhileDialing.To ->
                    when (val target = context.dialed.dial.identity) {
                        is Host.Name -> SocketUnknownHostException(target, Unresolved.NoAddress)
                        is Host.Literal ->
                            SocketConnectionException.Other(
                                ConnectionFailureReason.UnknownHost,
                                context.dialed,
                                PlatformDetail.Text(errorStr),
                            )
                    }
                WhileDialing.Not -> SocketIOException(IoFault.Platform(PlatformDetail.Text(errorStr)))
            }
        // Node.js surfaces TLS cert validation failures with OpenSSL X.509
        // error codes (DEPTH_ZERO_SELF_SIGNED_CERT etc.) — the error message
        // string for these doesn't always contain "ERR_TLS" or "SSL", so the
        // catch-all below misses them and they leak as SocketIOException.
        // The Tls{Conformance,ValidPath}ConformanceTests cert-rejection cases
        // (tlsHarness{SelfSigned,Expired,UntrustedRoot,WrongHost}FailsWithDefault)
        // assert SSLSocketException specifically — map cert codes here so the
        // cross-platform contract holds on jsNode.
        code in tlsCertErrorCodes ->
            SSLHandshakeFailedException(
                TlsFault.Platform(PlatformDetail.Text(errorStr)),
                reason = ConnectionFailureReason.TlsBadCertificate,
            )
        code == "ERR_TLS_CERT_ALTNAME_INVALID" ->
            SSLHandshakeFailedException(
                TlsFault.Platform(PlatformDetail.Text(errorStr)),
                reason = ConnectionFailureReason.TlsBadCertificate,
            )
        errorStr.contains("ERR_TLS") || errorStr.contains("SSL") ->
            SSLProtocolException(TlsFault.Platform(PlatformDetail.Text(errorStr)))
        else ->
            SocketIOException(IoFault.Platform(PlatformDetail.Text(errorStr)))
    }
}

/** Node's `code` for the error [e], when it has one. */
private fun errorCode(e: dynamic): String? =
    try {
        e.code as? String
    } catch (_: Throwable) {
        null
    }

/** Node's code for a TLS server's `no_application_protocol` alert (RFC 7301 §3.2). */
private const val NO_APPLICATION_PROTOCOL_ALERT = "ERR_SSL_TLSV1_ALERT_NO_APPLICATION_PROTOCOL"

/**
 * OpenSSL X.509 error codes that Node.js surfaces verbatim via `error.code`
 * when cert chain validation fails (Node `tls.connect` with
 * `rejectUnauthorized: true`). The values come from openssl/x509.h —
 * canonical list at https://nodejs.org/api/tls.html#x509-certificate-error-codes.
 */
private val tlsCertErrorCodes =
    setOf(
        "DEPTH_ZERO_SELF_SIGNED_CERT",
        "SELF_SIGNED_CERT_IN_CHAIN",
        "UNABLE_TO_VERIFY_LEAF_SIGNATURE",
        "UNABLE_TO_GET_ISSUER_CERT",
        "UNABLE_TO_GET_ISSUER_CERT_LOCALLY",
        "CERT_HAS_EXPIRED",
        "CERT_NOT_YET_VALID",
        "CERT_UNTRUSTED",
        "CERT_REJECTED",
        "INVALID_CA",
        "INVALID_PURPOSE",
        "PATH_LENGTH_EXCEEDED",
    )

private fun isResetAtConnect(e: dynamic): Boolean = errorCode(e) == "ECONNRESET" && e.syscall == "connect"

/** Marks a socket whose connect ended in a reset: the connection was made, then reset. */
private const val RESET_AT_CONNECT = "ditchoomResetAtConnect"

/** Whether [connect] found this socket reset before its `connect` event (a connection made, then reset). */
internal val Socket.resetAtConnect: Boolean get() = asDynamic()[RESET_AT_CONNECT] == true
