package com.ditchoom.tcp

import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.io.DescriptorErrno
import com.ditchoom.io.LocalStall
import com.ditchoom.io.descriptorErrnoOf
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SSLHandshakeFailedException
import com.ditchoom.transport.SSLProtocolException
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketConnectionException
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.SocketIOException
import com.ditchoom.transport.SocketUnknownHostException
import com.ditchoom.transport.TimeoutContext
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.Unresolved
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedChannelException
import javax.net.ssl.SSLHandshakeException

/**
 * Maps a JVM platform exception to the appropriate [SocketException] subtype.
 *
 * This is the single point of truth for JVM → SocketException mapping. All async handlers,
 * completion callbacks, and suspend wrappers should call this rather than passing raw
 * platform exceptions to callers.
 *
 * @param ex the original JVM exception
 * @param context whether the exception is the answer to a connect to [Dialed], which a refusal or an unreachable names
 */
@OptIn(InternalSocketApi::class)
internal fun wrapJvmException(
    ex: Throwable,
    context: WhileDialing = WhileDialing.Not,
): SocketException {
    // Already wrapped — pass through
    if (ex is SocketException) return ex

    // A full descriptor table (`SocketChannel.open`, `accept`) arrives as strerror's phrase in any IOException.
    if (ex is java.io.IOException) {
        val read = descriptorErrnoOf(ex)
        if (read is DescriptorErrno.Exhausted) {
            val reason = ConnectionFailureReason.DescriptorsExhausted(read.exhaustion)
            val text = "${ex.message}: ${read.exhaustion.description}"
            return reasonFailure(context, reason, PlatformDetail.Text(text), ex) {
                SocketConnectionException.Other(reason, it, PlatformDetail.Text(text), ex)
            }
        }
    }

    return when (ex) {
        is ConnectException -> {
            val msg = ex.message?.lowercase() ?: ""
            when {
                msg.contains("refused") ->
                    connectFailure(
                        context,
                        PlatformDetail.of(ex.message),
                        ex,
                    ) { SocketConnectionException.Refused(it, PlatformDetail.of(ex.message), ex) }
                msg.contains("timed out") || msg.contains("timeout") ->
                    connectFailure(context, PlatformDetail.of(ex.message), ex) {
                        com.ditchoom.transport.SocketTimeoutException(
                            TimeoutContext.Platform(PlatformDetail.Text("Connection timed out: $it")),
                            LocalStall.Unsupported,
                            ex,
                        )
                    }
                else ->
                    unreachableOf(context, ex, msg) ?: SocketIOException(IoFault.Platform(PlatformDetail.of(ex.message)), ex)
            }
        }
        is UnknownHostException -> unknownHostOf(context, ex)
        is SocketTimeoutException ->
            com.ditchoom.transport.SocketTimeoutException(
                TimeoutContext.Platform(PlatformDetail.of(ex.message)),
                LocalStall.Unsupported,
                ex,
            )
        is AsynchronousCloseException ->
            SocketClosedException.General(cause = ex)
        is ClosedChannelException ->
            SocketClosedException.General(cause = ex)
        is OutOfMemoryError ->
            reasonFailure(
                context,
                ConnectionFailureReason.OutOfMemory,
                PlatformDetail.of(ex.message),
                ex,
            ) {
                SocketConnectionException.Other(
                    ConnectionFailureReason.OutOfMemory,
                    it,
                    PlatformDetail.of(ex.message),
                    ex,
                )
            }
        is SSLHandshakeException ->
            // Distinguish a certificate rejection from a generic handshake failure: JSSE
            // surfaces cert problems as an SSLHandshakeException whose cause chain holds a
            // CertificateException / CertPathValidatorException, or whose message names the cert path.
            SSLHandshakeFailedException(
                TlsFault.Platform(PlatformDetail.of(ex.message)),
                ex,
                reason = if (isCertificateFailure(ex)) ConnectionFailureReason.TlsBadCertificate else ConnectionFailureReason.TlsHandshake,
            )
        is javax.net.ssl.SSLException ->
            SSLProtocolException(TlsFault.Platform(PlatformDetail.of(ex.message)), ex)
        is java.io.IOException -> {
            val msg = ex.message?.lowercase() ?: ""
            when {
                msg.contains("broken pipe") ->
                    SocketClosedException.BrokenPipe(cause = ex)
                // Windows words WSAECONNRESET (10054) as "An existing connection was forcibly closed by
                // the remote host" — without this arm its "closed" fell to General below.
                // WSAECONNABORTED (10053), "An established connection was aborted by the software in your host machine", is what
                // a write gets once the local stack has aborted a connection the peer reset: the same fact, on the send side.
                msg.contains("connection reset") ||
                    msg.contains("forcibly closed by the remote host") ||
                    msg.contains("established connection was aborted") ->
                    SocketClosedException.ConnectionReset(cause = ex)
                // Windows can fail a refused connect with a plain IOException, not a ConnectException: the
                // system's text for ERROR_CONNECTION_REFUSED (1225), "The remote computer refused the network connection".
                msg.contains("refused the network connection") ->
                    connectFailure(
                        context,
                        PlatformDetail.of(ex.message),
                        ex,
                    ) { SocketConnectionException.Refused(it, PlatformDetail.of(ex.message), ex) }
                msg.contains("closed") ->
                    SocketClosedException.General(ClosedFault.Platform(PlatformDetail.of(ex.message)), ex)
                // The JDK types only EHOSTUNREACH (NoRouteToHostException) and ECONNREFUSED/ETIMEDOUT (ConnectException);
                // ENETUNREACH arrives as a plain SocketException carrying "Network is unreachable (connect failed)".
                else ->
                    unreachableOf(context, ex, msg) ?: SocketIOException(IoFault.Platform(PlatformDetail.of(ex.message)), ex)
            }
        }
        else ->
            SocketIOException(IoFault.Platform(PlatformDetail.of(ex.message)), ex)
    }
}

private fun unknownHostOf(
    context: WhileDialing,
    ex: UnknownHostException,
): SocketException =
    when (context) {
        is WhileDialing.To ->
            when (val target = context.dialed.dial.identity) {
                is Host.Name -> SocketUnknownHostException(target, Unresolved.NoAddress, ex)
                is Host.Literal ->
                    SocketConnectionException.Other(
                        ConnectionFailureReason.UnknownHost,
                        context.dialed,
                        PlatformDetail.of(ex.message),
                        ex,
                    )
            }
        WhileDialing.Not -> SocketIOException(IoFault.Platform(PlatformDetail.of(ex.message)), ex)
    }

/** The unreachable subtype [ex] is, by its JDK type or its errno phrase, or null when it is neither. */
private fun unreachableOf(
    context: WhileDialing,
    ex: java.io.IOException,
    msg: String,
): SocketException? =
    when {
        msg.contains("network is unreachable") || msg.contains("enetunreach") ->
            connectFailure(context, PlatformDetail.of(ex.message), ex) {
                SocketConnectionException.NetworkUnreachable(
                    it,
                    PlatformDetail.of(ex.message),
                    ex,
                )
            }
        ex is java.net.NoRouteToHostException || msg.contains("no route to host") || msg.contains("ehostunreach") ->
            connectFailure(context, PlatformDetail.of(ex.message), ex) {
                SocketConnectionException.HostUnreachable(
                    it,
                    PlatformDetail.of(ex.message),
                    ex,
                )
            }
        else -> null
    }

/**
 * True if [ex]'s cause chain (or message) indicates a certificate-validation failure rather than a
 * generic handshake failure — used to pick [ConnectionFailureReason.TlsBadCertificate].
 */
private fun isCertificateFailure(ex: Throwable): Boolean {
    var cur: Throwable? = ex
    var depth = 0
    while (cur != null && depth < 10) {
        val name = cur::class.qualifiedName ?: ""
        if (name.contains("CertificateException", ignoreCase = true) ||
            name.contains("CertPathValidatorException", ignoreCase = true) ||
            name.contains("CertPathBuilderException", ignoreCase = true) ||
            name.contains("CertificateExpiredException", ignoreCase = true) ||
            name.contains("CertificateNotYetValidException", ignoreCase = true)
        ) {
            return true
        }
        cur = cur.cause
        depth++
    }
    val msg = ex.message?.lowercase() ?: ""
    return msg.contains("certification path") ||
        msg.contains("certificate") ||
        msg.contains("unable to find valid") ||
        msg.contains("pkix")
}
