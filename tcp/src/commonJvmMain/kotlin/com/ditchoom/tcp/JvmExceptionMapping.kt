package com.ditchoom.tcp

import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.io.DescriptorErrno
import com.ditchoom.io.LocalStall
import com.ditchoom.io.descriptorErrnoOf
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedChannelException
import javax.net.ssl.SSLHandshakeException

/**
 * Maps a JVM platform exception to the appropriate [TransportException] subtype.
 *
 * This is the single point of truth for JVM → TransportException mapping. All async handlers,
 * completion callbacks, and suspend wrappers should call this rather than passing raw
 * platform exceptions to callers.
 *
 * @param ex the original JVM exception
 * @param context whether the exception is the answer to a connect to [Dialed], which a refusal or an unreachable names
 * @param host the OS the JVM runs on, read once at the edge ([JvmHost.running]): on [JvmHost.Windows] only the JDK's own fixed English
 * texts are matched (see [windowsFixedPhrase]); an error the exception's TYPE does not name and whose text is the system's
 * (`FormatMessage`, in the user's language) is [IoFault.Platform], the message kept as detail
 * @param errnos this process's libc texts ([JdkErrnoTable.current]): the errno behind an IOException whose message is strerror's
 */
@OptIn(InternalSocketApi::class)
internal fun wrapJvmException(
    ex: Throwable,
    context: WhileDialing = WhileDialing.Not,
    host: JvmHost = JvmHost.running,
    errnos: JdkErrnoTable = JdkErrnoTable.current,
): TransportException {
    // Already wrapped — pass through
    if (ex is TransportException) return ex

    // A full descriptor table (`SocketChannel.open`, `accept`) arrives as strerror's phrase in any IOException.
    if (ex is java.io.IOException) {
        val read = descriptorErrnoOf(ex)
        if (read is DescriptorErrno.Exhausted) {
            val detail = PlatformDetail.Text("${ex.message}: ${read.exhaustion.description}")
            return reasonFailure(context, TransportFailure.Resource.DescriptorsExhausted(read.exhaustion, detail), ex) {
                TransportException(TransportFailure.Connect.DescriptorsExhausted(it, read.exhaustion, detail), ex)
            }
        }
    }

    // The JDK's message is strerror(errno) plus a fixed suffix (OpenJDK jni_util_md.c getErrorString), in the process's locale; the
    // table holds the same call's text, so the errno is exact in any language. Windows words its own errors: no table there.
    if (ex is java.io.IOException && host !is JvmHost.Windows) {
        val errno = errnos.errnoOf(ex.message.orEmpty())
        if (errno != JdkErrnoTable.NO_ERRNO) byErrno(errno, ex, context)?.let { return it }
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
                    ) {
                        TransportException(
                            TransportFailure.Connect.Refused(it, PlatformDetail.of(ex.message)),
                            ex,
                        )
                    }
                msg.contains("timed out") || msg.contains("timeout") ->
                    connectFailure(context, PlatformDetail.of(ex.message), ex) {
                        TransportException(
                            TransportFailure.Timeout.Platform(PlatformDetail.Text("Connection timed out: $it"), LocalStall.Unsupported),
                            ex,
                        )
                    }
                else ->
                    unreachableOf(context, ex, msg) ?: TransportException(IoFault.Platform(PlatformDetail.of(ex.message)), ex)
            }
        }
        is UnknownHostException -> unknownHostOf(context, ex)
        is SocketTimeoutException ->
            TransportException(
                TransportFailure.Timeout.Platform(PlatformDetail.of(ex.message), LocalStall.Unsupported),
                ex,
            )
        is AsynchronousCloseException ->
            TransportException(ClosedFault.Closed, ex)
        is ClosedChannelException ->
            TransportException(ClosedFault.Closed, ex)
        is OutOfMemoryError ->
            reasonFailure(
                context,
                TransportFailure.Resource.OutOfMemory(PlatformDetail.of(ex.message)),
                ex,
            ) {
                TransportException(
                    TransportFailure.Connect.OutOfMemory(it, PlatformDetail.of(ex.message)),
                    ex,
                )
            }
        is SSLHandshakeException ->
            // Distinguish a certificate rejection from a generic handshake failure: JSSE
            // surfaces cert problems as an SSLHandshakeException whose cause chain holds a
            // CertificateException / CertPathValidatorException, or whose message names the cert path.
            TransportException(
                if (isCertificateFailure(ex)) {
                    TlsFault.CertificateInvalid(PlatformDetail.of(ex.message))
                } else {
                    TlsFault.HandshakeFailed(PlatformDetail.of(ex.message))
                },
                ex,
            )
        is javax.net.ssl.SSLException ->
            TransportException(TlsFault.Platform(PlatformDetail.of(ex.message)), ex)
        is java.io.IOException -> {
            val msg = ioPhrase(ex, host)
            when {
                // L18 (fib_semantics.c:121-123, socket.c:1560,2098, tcp_ipv4.c:220 @ linux v6.18): EACCES arrives as a BindException (OpenJDK Net.c:151-155) and
                // EPERM as a SocketException; the errno cannot tell a prohibit route, a security module or a cgroup program apart.
                context is WhileDialing.To && (msg.contains("permission denied") || msg.contains("operation not permitted")) ->
                    TransportException(
                        TransportFailure.Connect.AccessDenied(context.dialed, NetworkAccess.SystemPolicy, PlatformDetail.of(ex.message)),
                        ex,
                    )
                // L23b (fib_semantics.c:113-115,129-135 @ linux v6.18): EINVAL from a blackhole route; the argument checks cannot fire for our sockaddr.
                context is WhileDialing.To && msg.contains("invalid argument") ->
                    TransportException(
                        TransportFailure.Connect.AccessDenied(context.dialed, NetworkAccess.RoutePolicy, PlatformDetail.of(ex.message)),
                        ex,
                    )
                // L10 and L8 (tcp_timer.c:75-77,263-294 @ linux v6.18; xnu tcp_subr.c:1471-1474): the kernel's TCP gave up on a read or write,
                // with ETIMEDOUT or the ICMP errno it kept. The JDK throws a plain IOException with strerror for every errno there (OpenJDK IOUtil.c:218-221).
                context is WhileDialing.Not &&
                    (
                        msg.contains("connection timed out") ||
                            msg.contains("no route to host") ||
                            msg.contains("network is unreachable") ||
                            msg.contains("host is down")
                    ) ->
                    TransportException(TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered, PlatformDetail.of(ex.message)), ex)
                // L26 (tcp_diag.c:642-653 @ linux v6.18; Android netd NetlinkHandler.cpp:124-155): the system destroyed the socket (ECONNABORTED).
                context is WhileDialing.Not && msg.contains("software caused connection abort") ->
                    TransportException(TransportFailure.Closed.LinkLost(LossKind.DestroyedByOs, PlatformDetail.of(ex.message)), ex)
                // L26b (af_inet.c:733-736 @ linux v6.18; OpenJDK Net.c:156-158 throws a SocketException for ECONNABORTED at finishConnect): destroyed while connecting.
                context is WhileDialing.To && msg.contains("software caused connection abort") ->
                    TransportException(
                        TransportFailure.Connect.LinkLost(context.dialed, LossKind.DestroyedByOs, PlatformDetail.of(ex.message)),
                        ex,
                    )
                msg.contains("broken pipe") ->
                    TransportException(TransportFailure.Closed.BrokenPipe(), ex)
                // J6: the JDK's own fixed "Connection reset" (SocketChannelImpl.java:399 on Windows) and "Connection reset by peer" (a Windows write,
                // SocketDispatcher.c:186,272, and the Winsock table, net_util_md.c:64), and strerror(ECONNRESET). The system-worded Windows texts
                // (WSAECONNRESET "forcibly closed", WSAECONNABORTED on a read or write, ERROR_CONNECTION_REFUSED) are `FormatMessage`'s, in the
                // user's language, and are not read.
                msg.contains("connection reset") ->
                    TransportException(TransportFailure.Closed.ConnectionReset(), ex)
                // The JDK types only EHOSTUNREACH (NoRouteToHostException) and ECONNREFUSED/ETIMEDOUT (ConnectException);
                // ENETUNREACH arrives as a plain TransportException carrying "Network is unreachable (connect failed)".
                else ->
                    unreachableOf(context, ex, msg) ?: TransportException(IoFault.Platform(unmatchedDetail(ex, host, errnos)), ex)
            }
        }
        else ->
            TransportException(IoFault.Platform(PlatformDetail.of(ex.message)), ex)
    }
}

/**
 * The words of an IOException the English arms read. Windows: only the JDK's own fixed texts ([windowsFixedPhrase]), because every
 * other Windows text is the system's, in the user's language.
 */
private fun ioPhrase(
    ex: java.io.IOException,
    host: JvmHost,
): String =
    when (host) {
        JvmHost.Windows -> windowsFixedPhrase(ex.message.orEmpty())
        JvmHost.Other -> ex.message.orEmpty().lowercase()
    }

/**
 * The text of a Windows JDK exception, lowercased, when the JDK wrote it from a table inside itself (the same English in every
 * display language); "" when it may be the system's (`FormatMessage`), which an arm must not read. Per call on the `SocketChannel`
 * path, OpenJDK jdk-25.0.4.1-ga (`src/java.base`):
 *  - connect, finishConnect (`pollConnect`), shutdown, the socket options: `NET_ThrowNew` writes "<table text>: <call>" from
 *    `winsock_errors` (`windows/native/libnet/net_util_md.c:56-100,126-171`; `windows/native/libnio/ch/Net.c:253,709,726,729,626`).
 *  - read: `WSAECONNRESET` is the fixed "Connection reset" (`windows/native/libnio/ch/SocketDispatcher.c:75-76,135-136`, then
 *    `share/classes/sun/nio/ch/SocketChannelImpl.java:399`); every other read error is `FormatMessage` (`SocketDispatcher.c:78,138`).
 *  - write: `WSAECONNRESET` is the fixed "Connection reset by peer" (`SocketDispatcher.c:185-186,271-272`); every other write error is
 *    `FormatMessage` (`SocketDispatcher.c:188,274`).
 *  - accept (`Net.c:283`) and close (`SocketDispatcher.c:286`): `FormatMessage` through `JNU_ThrowIOExceptionWithLastError`
 *    (`share/native/libjava/jni_util.c:108-118,183-185`, `windows/native/libjava/jni_util_md.c:38-58`).
 * Only the table entries an arm reads are listed ([WINSOCK_FIXED]).
 */
internal fun windowsFixedPhrase(message: String): String {
    if (message == FIXED_RESET || message == FIXED_RESET_BY_PEER) return message.lowercase()
    for (phrase in WINSOCK_FIXED) if (message.startsWith("$phrase: ")) return message.lowercase()
    return ""
}

/** `SocketChannelImpl.java:399` (the read after a `ConnectionResetException`), `SocketDispatcher.c:76,136`. */
private const val FIXED_RESET = "Connection reset"

/** `SocketDispatcher.c:186,272`: a write that met `WSAECONNRESET`. */
private const val FIXED_RESET_BY_PEER = "Connection reset by peer"

/**
 * The `winsock_errors` texts (`net_util_md.c` lines in the comments, jdk-25.0.4.1-ga) that an arm reads, as `NET_ThrowNew` writes them:
 * "<text>: <call>" (`net_util_md.c:167`). Not the two Linux-derived access arms' "Permission denied" (57) and "Invalid argument" (71).
 */
private val WINSOCK_FIXED: List<String> =
    listOf(
        "Software caused connection abort", // net_util_md.c:62 (WSAECONNABORTED)
        "Connection reset by peer", // net_util_md.c:64 (WSAECONNRESET)
        "Host is down", // net_util_md.c:67 (WSAEHOSTDOWN)
        "No route to host", // net_util_md.c:68 (WSAEHOSTUNREACH)
        "Network is unreachable", // net_util_md.c:77 (WSAENETUNREACH)
        "Connection timed out", // net_util_md.c:89 (WSAETIMEDOUT)
    )

/**
 * An error no arm could name. A Linux JVM that could not build its errno table says so here (its translated messages cannot have
 * been read), so the loss of the exact path is visible in the failure, not silent.
 */
private fun unmatchedDetail(
    ex: java.io.IOException,
    host: JvmHost,
    errnos: JdkErrnoTable,
): PlatformDetail =
    when {
        host !is JvmHost.Windows && errnos is JdkErrnoTable.Unavailable ->
            PlatformDetail.Text("${ex.message} [errno table unavailable: ${errnos.reason}]")
        else -> PlatformDetail.of(ex.message)
    }

/**
 * The failure an IOException's [errno] names, by the same rules as the English arms below it (which stay for hosts without a table
 * and for the JDK's fixed English texts); null when the errno means nothing for this exception or context.
 */
private fun byErrno(
    errno: Int,
    ex: java.io.IOException,
    context: WhileDialing,
): TransportException? {
    val detail = PlatformDetail.of(ex.message)
    return when (errno) {
        JdkErrnoTable.ECONNREFUSED ->
            connectFailure(context, detail, ex) { TransportException(TransportFailure.Connect.Refused(it, detail), ex) }
        JdkErrnoTable.ETIMEDOUT ->
            when {
                ex is ConnectException ->
                    connectFailure(context, detail, ex) {
                        TransportException(
                            TransportFailure.Timeout.Platform(PlatformDetail.Text("Connection timed out: $it"), LocalStall.Unsupported),
                            ex,
                        )
                    }
                context is WhileDialing.Not -> linkLost(LossKind.PeerUnanswered, detail, ex)
                else -> null
            }
        JdkErrnoTable.ENETUNREACH ->
            if (ex is ConnectException || context !is WhileDialing.Not) {
                connectFailure(context, detail, ex) { TransportException(TransportFailure.Connect.NetworkUnreachable(it, detail), ex) }
            } else {
                linkLost(LossKind.PeerUnanswered, detail, ex)
            }
        JdkErrnoTable.EHOSTUNREACH ->
            if (ex is ConnectException || context !is WhileDialing.Not) {
                connectFailure(context, detail, ex) { TransportException(TransportFailure.Connect.HostUnreachable(it, detail), ex) }
            } else {
                linkLost(LossKind.PeerUnanswered, detail, ex)
            }
        JdkErrnoTable.EHOSTDOWN -> if (context is WhileDialing.Not) linkLost(LossKind.PeerUnanswered, detail, ex) else null
        JdkErrnoTable.ECONNABORTED -> if (context is WhileDialing.Not) linkLost(LossKind.DestroyedByOs, detail, ex) else null
        JdkErrnoTable.EPIPE -> TransportException(TransportFailure.Closed.BrokenPipe(), ex)
        JdkErrnoTable.ECONNRESET -> TransportException(TransportFailure.Closed.ConnectionReset(), ex)
        JdkErrnoTable.EACCES, JdkErrnoTable.EPERM ->
            if (context is WhileDialing.To) {
                TransportException(TransportFailure.Connect.AccessDenied(context.dialed, NetworkAccess.SystemPolicy, detail), ex)
            } else {
                null
            }
        JdkErrnoTable.EINVAL ->
            if (context is WhileDialing.To) {
                TransportException(TransportFailure.Connect.AccessDenied(context.dialed, NetworkAccess.RoutePolicy, detail), ex)
            } else {
                null
            }
        else -> null
    }
}

private fun linkLost(
    kind: LossKind,
    detail: PlatformDetail,
    ex: java.io.IOException,
): TransportException = TransportException(TransportFailure.Closed.LinkLost(kind, detail), ex)

/**
 * The OS the JVM runs on, as far as the error mapping cares. The mapper takes it as an input, like Node's `NodeHost`;
 * [running] is the one place `os.name` is read.
 *
 * Windows TCP already runs on our own selector loop over `SocketChannel` (`JvmTcpTransport.OwnedLoop`), and the JDK's `SocketChannel`
 * path words its errors two ways: from a fixed English table inside the JDK (read, see [windowsFixedPhrase]), or from the system's
 * `FormatMessage` in the user's language (never read: such an error is named by the exception's type, or is [IoFault.Platform] with
 * the JDK's message as detail). Nothing here reads the Winsock error number: the JDK does not hand it over.
 */
internal sealed interface JvmHost {
    data object Windows : JvmHost

    data object Other : JvmHost

    companion object {
        /** Read once at the edge. */
        val running: JvmHost = if (System.getProperty("os.name").orEmpty().startsWith("Windows")) Windows else Other
    }
}

private fun unknownHostOf(
    context: WhileDialing,
    ex: UnknownHostException,
): TransportException =
    when (context) {
        is WhileDialing.To ->
            when (val target = context.dialed.dial.identity) {
                is Host.Name -> TransportException(TransportFailure.UnknownHost.NoAddress(target), ex)
                is Host.Literal ->
                    TransportException(TransportFailure.Connect.Unclassified(context.dialed, PlatformDetail.of(ex.message)), ex)
            }
        WhileDialing.Not -> TransportException(IoFault.Platform(PlatformDetail.of(ex.message)), ex)
    }

/** The unreachable subtype [ex] is, by its JDK type or its errno phrase, or null when it is neither. */
private fun unreachableOf(
    context: WhileDialing,
    ex: java.io.IOException,
    msg: String,
): TransportException? =
    when {
        msg.contains("network is unreachable") || msg.contains("enetunreach") ->
            connectFailure(context, PlatformDetail.of(ex.message), ex) {
                TransportException(
                    TransportFailure.Connect.NetworkUnreachable(it, PlatformDetail.of(ex.message)),
                    ex,
                )
            }
        ex is java.net.NoRouteToHostException || msg.contains("no route to host") || msg.contains("ehostunreach") ->
            connectFailure(context, PlatformDetail.of(ex.message), ex) {
                TransportException(
                    TransportFailure.Connect.HostUnreachable(it, PlatformDetail.of(ex.message)),
                    ex,
                )
            }
        else -> null
    }

/**
 * True if [ex]'s cause chain (or message) indicates a certificate-validation failure rather than a
 * generic handshake failure — used to pick [TlsFault.CertificateInvalid].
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
