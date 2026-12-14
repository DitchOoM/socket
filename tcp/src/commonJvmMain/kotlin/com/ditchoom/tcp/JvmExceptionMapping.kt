package com.ditchoom.tcp

import com.ditchoom.io.DescriptorErrno
import com.ditchoom.io.LocalStall
import com.ditchoom.io.descriptorErrnoOf
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SSLHandshakeFailedException
import com.ditchoom.transport.SSLProtocolException
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketConnectionException
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.SocketIOException
import com.ditchoom.transport.SocketUnknownHostException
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
 * @param host optional hostname context (for connection-related errors)
 * @param port optional port context (for connection-related errors)
 */
@OptIn(InternalSocketApi::class)
internal fun wrapJvmException(
    ex: Throwable,
    host: String? = null,
    port: Int = -1,
): SocketException {
    // Already wrapped — pass through
    if (ex is SocketException) return ex

    // A full descriptor table (`SocketChannel.open`, `accept`) arrives as strerror's phrase in any IOException.
    if (ex is java.io.IOException) {
        val read = descriptorErrnoOf(ex)
        if (read is DescriptorErrno.Exhausted) {
            val reason = ConnectionFailureReason.DescriptorsExhausted(read.exhaustion)
            return SocketConnectionException.Other(reason, "${ex.message}: ${read.exhaustion.description}", ex)
        }
    }

    return when (ex) {
        is ConnectException -> {
            val msg = ex.message?.lowercase() ?: ""
            when {
                msg.contains("refused") ->
                    SocketConnectionException.Refused(host, port, ex, ex.message)
                msg.contains("timed out") || msg.contains("timeout") ->
                    com.ditchoom.transport.SocketTimeoutException(
                        "Connection timed out: $host:$port",
                        LocalStall.Unsupported,
                        host,
                        port,
                        ex,
                    )
                else ->
                    unreachableOf(ex, msg) ?: SocketIOException(ex.message ?: "Connection failed", ex)
            }
        }
        is UnknownHostException ->
            SocketUnknownHostException(host ?: ex.message, cause = ex)
        is SocketTimeoutException ->
            com.ditchoom.transport.SocketTimeoutException(
                ex.message ?: "Socket operation timed out",
                LocalStall.Unsupported,
                host,
                port,
                ex,
            )
        is AsynchronousCloseException ->
            SocketClosedException.General("Socket closed during operation", ex)
        is ClosedChannelException ->
            SocketClosedException.General("Socket is closed", ex)
        is OutOfMemoryError ->
            SocketConnectionException.Other(
                ConnectionFailureReason.OutOfMemory,
                ex.message ?: "Out of memory establishing connection",
                ex,
            )
        is SSLHandshakeException ->
            // Distinguish a certificate rejection from a generic handshake failure: JSSE
            // surfaces cert problems as an SSLHandshakeException whose cause chain holds a
            // CertificateException / CertPathValidatorException, or whose message names the cert path.
            SSLHandshakeFailedException(
                ex.message ?: "TLS handshake failed",
                ex,
                reason = if (isCertificateFailure(ex)) ConnectionFailureReason.TlsBadCertificate else ConnectionFailureReason.TlsHandshake,
            )
        is javax.net.ssl.SSLException ->
            SSLProtocolException(ex.message ?: "TLS error", ex)
        is java.io.IOException -> {
            val msg = ex.message?.lowercase() ?: ""
            when {
                msg.contains("broken pipe") ->
                    SocketClosedException.BrokenPipe("Broken pipe", ex)
                // Windows words WSAECONNRESET (10054) as "An existing connection was forcibly closed by
                // the remote host" — without this arm its "closed" fell to General below.
                // WSAECONNABORTED (10053), "An established connection was aborted by the software in your host machine", is what
                // a write gets once the local stack has aborted a connection the peer reset: the same fact, on the send side.
                msg.contains("connection reset") ||
                    msg.contains("forcibly closed by the remote host") ||
                    msg.contains("established connection was aborted") ->
                    SocketClosedException.ConnectionReset("Connection reset", ex)
                // Windows can fail a refused connect with a plain IOException, not a ConnectException: the
                // system's text for ERROR_CONNECTION_REFUSED (1225), "The remote computer refused the network connection".
                msg.contains("refused the network connection") ->
                    SocketConnectionException.Refused(host, port, ex, ex.message)
                msg.contains("closed") ->
                    SocketClosedException.General(ex.message ?: "Socket closed", ex)
                // The JDK types only EHOSTUNREACH (NoRouteToHostException) and ECONNREFUSED/ETIMEDOUT (ConnectException);
                // ENETUNREACH arrives as a plain SocketException carrying "Network is unreachable (connect failed)".
                else ->
                    unreachableOf(ex, msg) ?: SocketIOException(ex.message ?: "I/O error", ex)
            }
        }
        else ->
            SocketIOException(ex.message ?: "Socket error", ex)
    }
}

/** The unreachable subtype [ex] is, by its JDK type or its errno phrase, or null when it is neither. */
private fun unreachableOf(
    ex: java.io.IOException,
    msg: String,
): SocketConnectionException? =
    when {
        msg.contains("network is unreachable") || msg.contains("enetunreach") ->
            SocketConnectionException.NetworkUnreachable(ex.message ?: "Network unreachable", ex)
        ex is java.net.NoRouteToHostException || msg.contains("no route to host") || msg.contains("ehostunreach") ->
            SocketConnectionException.HostUnreachable(ex.message ?: "Host unreachable", ex)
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
