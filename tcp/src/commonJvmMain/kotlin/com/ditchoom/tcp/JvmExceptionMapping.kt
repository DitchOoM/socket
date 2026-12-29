package com.ditchoom.tcp

import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.io.DescriptorErrno
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.descriptorErrnoOf
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import java.net.ConnectException
import java.net.UnknownHostException
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedChannelException
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException

/**
 * Maps a JVM platform exception to the appropriate [TransportException] subtype.
 *
 * This is the single point of truth for JVM → TransportException mapping. All async handlers,
 * completion callbacks, and suspend wrappers should call this rather than passing raw
 * platform exceptions to callers.
 *
 * @param ex the original JVM exception
 * @param context the call the exception answers: a connect to [Dialed] (which a refusal or an unreachable names), a bind of a port
 * (which an address in use, not local or denied names), or another call on a socket (whose site names an error no row covers)
 * @param host the OS the JVM runs on, read once at the edge ([JvmHost.running]): on [JvmHost.Windows] only the JDK's own fixed English
 * texts are matched (see [windowsFixedPhrase]), and of an open connection's reads and writes the system's text ([errnos]); an error that
 * neither names is [IoFault.Unmapped], the JDK's message kept as detail
 * @param errnos this process's libc texts ([hostErrnoTable]): the errno behind an IOException whose message is strerror's
 */
@OptIn(InternalSocketApi::class)
internal fun wrapJvmException(
    ex: Throwable,
    context: WhileDialing,
    host: JvmHost = JvmHost.running,
    errnos: JdkErrnoTable = hostErrnoTable(),
): TransportException {
    // Already wrapped — pass through
    if (ex is TransportException) return ex

    // The JDK's message is strerror(errno) plus a fixed suffix (OpenJDK jni_util_md.c getErrorString), in the process's locale; the
    // table holds the same call's text, so the errno is exact in any language. On Windows that is the system's text of a read, a write or a
    // shutdown on an open connection ([wordedBySystem]); every other call there is worded by the JDK, or read below.
    if (ex is java.io.IOException && (host !is JvmHost.Windows || context.wordedBySystem)) {
        val errno = errnos.errnoOf(ex.message.orEmpty())
        if (errno != JdkErrnoTable.NO_ERRNO) byErrno(errno, ex, context)?.let { return it }
    }

    // A full descriptor table (`SocketChannel.open`, `accept`) arrives as strerror's phrase in any IOException, on the exception or on a
    // cause ("accept failed" wraps it). A host with a table reads the whole cause chain by errno (the message check above sees only the
    // top exception); a host without one (Darwin, Android) reads the English words.
    if (ex is java.io.IOException) {
        val read = descriptorErrnoOf(ex, errnos)
        if (read is DescriptorErrno.Exhausted) {
            return descriptorsExhausted(
                context,
                read.exhaustion,
                PlatformDetail.Text("${ex.message}: ${read.exhaustion.description}"),
                ex,
            )
        }
        if (ranOutOfMemory(ex, errnos)) return outOfMemory(context, ex)
    }

    return when (ex) {
        is ConnectException -> {
            val msg = ex.message?.lowercase() ?: ""
            when {
                msg.contains("refused") -> refused(context, JdkErrnoTable.NO_ERRNO, ex)
                msg.contains("timed out") || msg.contains("timeout") -> timedOut(context, JdkErrnoTable.NO_ERRNO, ex)
                else -> unreachableOf(context, ex, msg) ?: unmappedJdk(context, ex, unmatchedDetail(ex, host, errnos))
            }
        }
        is UnknownHostException -> unknownHostOf(context, ex)
        is AsynchronousCloseException ->
            TransportException(ClosedFault.Closed, ex)
        is ClosedChannelException ->
            TransportException(ClosedFault.Closed, ex)
        is OutOfMemoryError -> outOfMemory(context, ex)
        is SSLHandshakeException ->
            // A chain our own check refused is a verdict, and is told by what the check threw, never by words: neither an alert the text
            // names nor a text about certificates is one.
            TransportException(
                if (holdsARefusedChain(ex)) {
                    TlsFault.CertificateInvalid(engineWords(ex))
                } else {
                    tlsFault(ex, context.tlsPhase)
                },
                ex,
            )
        is javax.net.ssl.SSLException ->
            TransportException(tlsFault(ex, context.tlsPhase), ex)
        is java.io.IOException -> {
            val msg = ioPhrase(ex, host, context)
            when {
                // The three errnos the JDK types as a BindException (OpenJDK Net.c:151-155) at a bind: L19, L20, L21 (linux v6.18 af_inet.c:509-514,
                // inet_connection_sock.c:520, af_inet.c:504-507), X9 on Darwin. Read by the English words where the errno table cannot be.
                context is WhileDialing.Binding && ex is java.net.BindException -> bindFailure(context, ex, msg)
                // L22 (inet_hashtables.c:1140-1147,596-603): EADDRNOTAVAIL at a connect is no free local port, as a BindException from finishConnect.
                context is WhileDialing.To && ex is java.net.BindException && isNotAssignable(msg) ->
                    TransportException(TransportFailure.Connect.NoLocalPort(context.dialed, PlatformDetail.of(ex.message)), ex)
                // L18 (fib_semantics.c:121-123, socket.c:1560,2098, tcp_ipv4.c:220 @ linux v6.18): EACCES arrives as a BindException (OpenJDK Net.c:151-155) and
                // EPERM as a SocketException; the errno cannot tell a prohibit route, a security module or a cgroup program apart.
                context is WhileDialing.To && (msg.contains("permission denied") || msg.contains("operation not permitted")) ->
                    TransportException(
                        TransportFailure.Connect.AccessDenied(context.dialed, NetworkAccess.SystemPolicy, PlatformDetail.of(ex.message)),
                        ex,
                    )
                host is JvmHost.Mac && context.isToThisHostItself() && msg.contains("invalid argument") -> refusedItself(context, ex)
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
                // ENETDOWN: this device's own network is down, which no timer had to find out.
                context is WhileDialing.Not && msg.contains("network is down") ->
                    TransportException(TransportFailure.Closed.LinkLost(LossKind.NetworkGone, PlatformDetail.of(ex.message)), ex)
                // L26 (tcp_diag.c:642-653 @ linux v6.18; Android netd NetlinkHandler.cpp:124-155): the system destroyed the socket (ECONNABORTED).
                context is WhileDialing.Not && msg.contains("software caused connection abort") ->
                    TransportException(TransportFailure.Closed.LinkLost(LossKind.DestroyedByOs, PlatformDetail.of(ex.message)), ex)
                // L26b (af_inet.c:733-736 @ linux v6.18; OpenJDK Net.c:156-158 throws a SocketException for ECONNABORTED at finishConnect): destroyed while connecting.
                context is WhileDialing.To && msg.contains("software caused connection abort") ->
                    TransportException(
                        TransportFailure.Connect.LinkLost(context.dialed, LossKind.DestroyedByOs, PlatformDetail.of(ex.message)),
                        ex,
                    )
                // L14, L15, J18: ENOMEM and ENOBUFS (and Windows's WSAENOBUFS, below) by their words, for a host with no table. As at every
                // other call the errno is one the system may not give a moment later, so it is busy and never "unexpected".
                msg.contains(NO_BUFFER_SPACE) || msg.contains("cannot allocate memory") -> outOfMemory(context, ex)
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
                    unreachableOf(context, ex, msg) ?: unmappedJdk(context, ex, unmatchedDetail(ex, host, errnos))
            }
        }
        else -> unmappedJdk(context, ex, PlatformDetail.of(ex.message))
    }
}

/**
 * Whether Windows words this call's errors itself, but for the resets of [windowsFixedPhrase]: the reads and writes of an open connection
 * (`SocketDispatcher.c`). That one is gone is then known by its Winsock number, through the table of the same texts, in any language.
 */
private val WhileDialing.wordedBySystem: Boolean
    get() = this is WhileDialing.Not && (site == SocketOperation.Read || site == SocketOperation.Write || site == SocketOperation.Shutdown)

/** An error no row names: the exception's class kept as the code (the JDK gives none) and its words as detail. */
private fun unmappedJdk(
    context: WhileDialing,
    ex: Throwable,
    detail: PlatformDetail,
): TransportException = TransportException(context.unmapped(PlatformCode.Jdk(ex::class.java.name), detail), ex)

/** Whether [msg] (lowercase) is EADDRNOTAVAIL's: glibc and Windows say "Cannot assign requested address", Darwin "Can't assign requested address". */
private fun isNotAssignable(msg: String): Boolean = msg.contains("assign requested address")

/**
 * A bind or listen that failed with a BindException (OpenJDK `Net.c:151-155`: the class is exactly {EADDRINUSE, EADDRNOTAVAIL, EACCES}), read by
 * its English words: the words of hosts with no errno table and the JDK's own fixed Windows table (`net_util_md.c`).
 */
private fun bindFailure(
    context: WhileDialing.Binding,
    ex: java.net.BindException,
    msg: String,
): TransportException {
    val detail = PlatformDetail.of(ex.message)
    return when {
        msg.contains("address already in use") -> TransportException(TransportFailure.Listen.AddressInUse(context.port, detail), ex)
        isNotAssignable(msg) -> TransportException(TransportFailure.Listen.AddressNotLocal(detail), ex)
        msg.contains("permission denied") -> TransportException(TransportFailure.Listen.PermissionDenied(context.port, detail), ex)
        else -> unmappedJdk(context, ex, detail)
    }
}

private fun refused(
    context: WhileDialing,
    errno: Int,
    ex: java.io.IOException,
): TransportException {
    val detail = PlatformDetail.of(ex.message)
    return connectFailure(context, { context.rejected(codeOf(errno, ex), detail) }, ex) {
        TransportException(TransportFailure.Connect.Refused(it, detail), ex)
    }
}

private fun timedOut(
    context: WhileDialing,
    errno: Int,
    ex: java.io.IOException,
): TransportException {
    val detail = PlatformDetail.of(ex.message)
    return connectFailure(context, { context.unmapped(codeOf(errno, ex), detail) }, ex) {
        TransportException(TransportFailure.Connect.OsTimedOut(it, detail), ex)
    }
}

private fun codeOf(
    errno: Int,
    ex: Throwable,
): PlatformCode = if (errno == JdkErrnoTable.NO_ERRNO) PlatformCode.Jdk(ex::class.java.name) else PlatformCode.Errno(errno)

private fun descriptorsExhausted(
    context: WhileDialing,
    exhaustion: DescriptorExhaustion,
    detail: PlatformDetail,
    ex: Throwable,
): TransportException =
    reasonFailure(context, TransportFailure.Resource.DescriptorsExhausted(exhaustion, detail), ex) {
        TransportException(TransportFailure.Connect.DescriptorsExhausted(it, exhaustion, detail), ex)
    }

/** What the system says when it had no memory for the call: the JVM's own error, or the kernel's `ENOMEM`, `ENOBUFS` or `WSAENOBUFS`. */
private fun outOfMemory(
    context: WhileDialing,
    ex: Throwable,
): TransportException {
    val detail = PlatformDetail.of(ex.message)
    return reasonFailure(context, TransportFailure.Resource.OutOfMemory(detail), ex) {
        TransportException(TransportFailure.Connect.OutOfMemory(it, detail), ex)
    }
}

/**
 * Whether [ex] or a cause is `ENOMEM` or `ENOBUFS` in [errnos], in any language. On Windows this is what reads an accept's `WSAENOBUFS`,
 * whose text is the system's; a connect's or a bind's is the JDK's own ([WINSOCK_FIXED]).
 */
private fun ranOutOfMemory(
    ex: java.io.IOException,
    errnos: JdkErrnoTable,
): Boolean =
    generateSequence<Throwable>(ex) { it.cause?.takeIf { next -> next !== it } }
        .take(MAX_CHECKED_CAUSES)
        .map { errnos.errnoOf(it.message.orEmpty()) }
        .any { it == JdkErrnoTable.ENOBUFS || it == JdkErrnoTable.ENOMEM }

/** `ENOBUFS`, lowercased, in the words of glibc, bionic, Darwin and the JDK's Windows table. */
private const val NO_BUFFER_SPACE = "no buffer space available"

/**
 * The words of an IOException the English arms read. Windows: only the JDK's own fixed texts ([windowsFixedPhrase]), because every
 * other Windows text is the system's, in the user's language.
 */
private fun ioPhrase(
    ex: java.io.IOException,
    host: JvmHost,
    context: WhileDialing,
): String =
    when (host) {
        JvmHost.Windows -> windowsFixedPhrase(ex.message.orEmpty(), context)
        JvmHost.Mac, JvmHost.Other -> ex.message.orEmpty().lowercase()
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
internal fun windowsFixedPhrase(
    message: String,
    context: WhileDialing,
): String {
    if (message == FIXED_RESET || message == FIXED_RESET_BY_PEER) return message.lowercase()
    for (phrase in WINSOCK_FIXED) if (message.startsWith("$phrase: ")) return message.lowercase()
    // The bind table entries are read at a bind only: a connect's "Permission denied" stays unread, as the Linux-derived access arms are not Windows'.
    if (context is WhileDialing.Binding) for (phrase in WINSOCK_BIND_FIXED) if (message.startsWith("$phrase: ")) return message.lowercase()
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
        // WSAENOBUFS: the system had no buffers, or no local port was left to give. The JDK does not say which, and both pass.
        "No buffer space available (maximum connections reached?)",
    )

/**
 * The `winsock_errors` entries a bind reads (`net_util_md.c`, jdk-25.0.4.1-ga: WSAEACCES 57, WSAEADDRINUSE, WSAEADDRNOTAVAIL), written by
 * `NET_ThrowNew` as "<text>: <call>" like [WINSOCK_FIXED].
 */
private val WINSOCK_BIND_FIXED: List<String> =
    listOf(
        "Permission denied", // net_util_md.c:57 (WSAEACCES)
        "Address already in use", // net_util_md.c (WSAEADDRINUSE)
        "Cannot assign requested address", // net_util_md.c (WSAEADDRNOTAVAIL)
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
 * and for the JDK's fixed English texts); null when the errno means nothing for this exception or context. The errnos are Linux's: the
 * table is only built on a Linux JVM.
 */
private fun byErrno(
    errno: Int,
    ex: java.io.IOException,
    context: WhileDialing,
): TransportException? {
    val detail = PlatformDetail.of(ex.message)
    val code = PlatformCode.Errno(errno)
    return when (errno) {
        JdkErrnoTable.ECONNREFUSED -> refused(context, errno, ex)
        JdkErrnoTable.ETIMEDOUT ->
            when {
                ex is ConnectException || context is WhileDialing.To -> timedOut(context, errno, ex)
                context is WhileDialing.Not -> linkLost(LossKind.PeerUnanswered, detail, ex)
                else -> null
            }
        JdkErrnoTable.ENETUNREACH ->
            if (ex is ConnectException || context !is WhileDialing.Not) {
                connectFailure(context, { context.unmapped(code, detail) }, ex) {
                    TransportException(TransportFailure.Connect.NetworkUnreachable(it, detail), ex)
                }
            } else {
                linkLost(LossKind.PeerUnanswered, detail, ex)
            }
        JdkErrnoTable.ENETDOWN ->
            if (ex is ConnectException || context !is WhileDialing.Not) {
                connectFailure(context, { context.unmapped(code, detail) }, ex) {
                    TransportException(TransportFailure.Connect.NetworkUnreachable(it, detail), ex)
                }
            } else {
                linkLost(LossKind.NetworkGone, detail, ex)
            }
        JdkErrnoTable.EHOSTUNREACH ->
            if (ex is ConnectException || context !is WhileDialing.Not) {
                connectFailure(context, { context.unmapped(code, detail) }, ex) {
                    TransportException(TransportFailure.Connect.HostUnreachable(it, detail), ex)
                }
            } else {
                linkLost(LossKind.PeerUnanswered, detail, ex)
            }
        // L32 (icmp.c:151-156 @ linux v6.18): an ICMP host-unknown in SYN_SENT; on an established link L8 (the same event as ETIMEDOUT).
        JdkErrnoTable.EHOSTDOWN ->
            when (context) {
                is WhileDialing.Not -> linkLost(LossKind.PeerUnanswered, detail, ex)
                is WhileDialing.To -> TransportException(TransportFailure.Connect.HostUnreachable(context.dialed, detail), ex)
                is WhileDialing.Binding -> null
            }
        // L26 and L26b (tcp_diag.c:642-653, af_inet.c:733-736 @ linux v6.18): destroyed by the system, on an open link or while connecting.
        JdkErrnoTable.ECONNABORTED ->
            when (context) {
                is WhileDialing.Not -> linkLost(LossKind.DestroyedByOs, detail, ex)
                is WhileDialing.To ->
                    TransportException(TransportFailure.Connect.LinkLost(context.dialed, LossKind.DestroyedByOs, detail), ex)
                is WhileDialing.Binding -> null
            }
        JdkErrnoTable.EPIPE -> TransportException(TransportFailure.Closed.BrokenPipe(), ex)
        JdkErrnoTable.ECONNRESET -> TransportException(TransportFailure.Closed.ConnectionReset(), ex)
        JdkErrnoTable.EACCES ->
            when (context) {
                is WhileDialing.To ->
                    TransportException(TransportFailure.Connect.AccessDenied(context.dialed, NetworkAccess.SystemPolicy, detail), ex)
                is WhileDialing.Binding -> TransportException(TransportFailure.Listen.PermissionDenied(context.port, detail), ex)
                is WhileDialing.Not -> null
            }
        JdkErrnoTable.EPERM ->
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
        // L20, L21 (inet_connection_sock.c:520, af_inet.c:504-507 @ linux v6.18): at a bind. At a connect EADDRNOTAVAIL is L22, and EADDRINUSE has no path (L22 note).
        JdkErrnoTable.EADDRINUSE ->
            when (context) {
                is WhileDialing.Binding -> TransportException(TransportFailure.Listen.AddressInUse(context.port, detail), ex)
                else -> TransportException(context.unmapped(code, detail), ex)
            }
        JdkErrnoTable.EADDRNOTAVAIL ->
            when (context) {
                is WhileDialing.Binding -> TransportException(TransportFailure.Listen.AddressNotLocal(detail), ex)
                is WhileDialing.To -> TransportException(TransportFailure.Connect.NoLocalPort(context.dialed, detail), ex)
                is WhileDialing.Not -> TransportException(context.unmapped(code, detail), ex)
            }
        // L24, L24b, L24c (tcp.c:2650-2652,2753-2758, stream.c:69-71, af_inet.c:916-918 @ linux v6.18): never connected, so the call itself was wrong; at a connect (J3) no path found.
        JdkErrnoTable.ENOTCONN ->
            when (context) {
                is WhileDialing.Not ->
                    TransportException(
                        when (context.site) {
                            SocketOperation.Read, SocketOperation.Write, SocketOperation.Shutdown -> context.rejected(code, detail)
                            else -> context.unmapped(code, detail)
                        },
                        ex,
                    )
                else -> TransportException(context.unmapped(code, detail), ex)
            }
        // L16 (fs/file.c:591-592,620-622, fs/file_table.c:257 @ linux v6.18): a full descriptor table, read by errno in any language.
        JdkErrnoTable.EMFILE -> descriptorsExhausted(context, descriptorExhaustion(DescriptorTable.Process), detail, ex)
        JdkErrnoTable.ENFILE -> descriptorsExhausted(context, descriptorExhaustion(DescriptorTable.System), detail, ex)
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
 * `FormatMessage` in the user's language, which is read through the table of the same call's texts (JDK 21 and newer), never by its words.
 * The JDK does not hand over the Winsock error number: without the table such an error is [IoFault.Unmapped] with its message as detail.
 */
internal sealed interface JvmHost {
    data object Windows : JvmHost

    /** macOS, which refuses a connect of a socket to itself with EINVAL ([isToThisHostItself]). */
    data object Mac : JvmHost

    data object Other : JvmHost

    companion object {
        /** Read once at the edge. */
        val running: JvmHost =
            System.getProperty("os.name").orEmpty().let { os ->
                when {
                    os.startsWith("Windows") -> Windows
                    os.startsWith("Mac") -> Mac
                    else -> Other
                }
            }
    }
}

private fun refusedItself(
    context: WhileDialing.To,
    ex: Throwable,
) = TransportException(TransportFailure.Connect.Refused(context.dialed, PlatformDetail.of(ex.message)), ex)

private fun unknownHostOf(
    context: WhileDialing,
    ex: UnknownHostException,
): TransportException =
    when (context) {
        is WhileDialing.To ->
            when (val target = context.dialed.dial.identity) {
                is Host.Name -> TransportException(TransportFailure.UnknownHost.ResolveFailed(target, ResolveFailure.Unexplained), ex)
                is Host.Literal ->
                    TransportException(TransportFailure.Connect.Unclassified(context.dialed, PlatformDetail.of(ex.message)), ex)
            }
        // A bind names an address, never a name to look up: what the JDK does not know is the interface of its zone ("no such interface
        // eth9", Inet6Address.initstr), on every OS.
        is WhileDialing.Binding -> TransportException(TransportFailure.Listen.AddressNotLocal(PlatformDetail.of(ex.message)), ex)
        is WhileDialing.Not ->
            TransportException(context.unmapped(PlatformCode.Jdk(ex::class.java.name), PlatformDetail.of(ex.message)), ex)
    }

/** The unreachable subtype [ex] is, by its JDK type or its errno phrase, or null when it is neither. */
private fun unreachableOf(
    context: WhileDialing,
    ex: java.io.IOException,
    msg: String,
): TransportException? =
    when {
        msg.contains("network is unreachable") ||
            msg.contains("enetunreach") ||
            msg.contains("network is down") ||
            msg.contains("enetdown") ->
            connectFailure(context, { context.unmapped(PlatformCode.Jdk(ex::class.java.name), PlatformDetail.of(ex.message)) }, ex) {
                TransportException(
                    TransportFailure.Connect.NetworkUnreachable(it, PlatformDetail.of(ex.message)),
                    ex,
                )
            }
        ex is java.net.NoRouteToHostException || msg.contains("no route to host") || msg.contains("ehostunreach") ->
            connectFailure(context, { context.unmapped(PlatformCode.Jdk(ex::class.java.name), PlatformDetail.of(ex.message)) }, ex) {
                TransportException(
                    TransportFailure.Connect.HostUnreachable(it, PlatformDetail.of(ex.message)),
                    ex,
                )
            }
        else -> null
    }

/** Whether [ex] carries what a certificate check of this process threw: the types of `java.security.cert`, in its causes. */
private fun holdsARefusedChain(ex: Throwable): Boolean =
    generateSequence(ex) { it.cause?.takeIf { next -> next !== it } }
        .take(MAX_CHECKED_CAUSES)
        .any { it is CertificateException || it is CertPathValidatorException || it is CertPathBuilderException }

private const val MAX_CHECKED_CAUSES = 16
