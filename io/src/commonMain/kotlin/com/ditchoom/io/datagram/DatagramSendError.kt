package com.ditchoom.io.datagram

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Value

/**
 * Why a datagram send failed, as a concrete type rather than a parsed message.
 *
 * The split that matters is the moment against the socket. [TooLarge], [WouldBlock], [Unreachable] and [PortUnreachable] say something about
 * this datagram, this moment or this path, and a send answers them as a [DatagramSend.Dropped]. The rest are a [Fault]: something is wrong with
 * the socket or with what was asked of it, and a send answers it as [DatagramSend.Failed], with the reason.
 *
 * Numeric codes are kept in their own namespaces on purpose. An `errno` and a Network.framework
 * `(domain, code)` are not the same kind of number, so flattening them into one field would make the
 * value lie about what it means.
 *
 * ## Where each member is constructed
 *
 * A member a consumer can branch on is only worth branching on if every backend constructs it for
 * the same condition. A backend that *cannot* produce a member says so here rather than leaving a
 * consumer to discover it on one platform — a migration trigger wired to a member one backend cannot
 * construct never fires there.
 *
 * Five backends send, and three of them share one classifier:
 *
 * - **Linux** — `LinuxDatagramChannel`, through `sendErrnoToError(-res)`.
 * - **Apple POSIX** — `PosixUdpDatagramChannel`, through `sendErrnoToError(errno)`.
 * - **Apple Network.framework** — `NwUdpDatagramChannel`: the POSIX error domain through
 *   `sendErrnoToError`, every other domain as [PlatformError].
 * - **JVM / Android NIO** — `NioDatagramChannel`, through `jvmSendErrorOf`, which has no errno to read
 *   and works from the JDK's exception type and its `strerror` message instead.
 * - **Node** — `NodeDatagramChannel`, through `nodeSendError`, which reads the errno's *name*.
 *
 * What each member means on each of them:
 *
 * - [TooLarge] — the oversize parity guard on all five, and additionally `EMSGSIZE` (POSIX, Node) or
 *   `"Message too long"` (JVM/Android) when the interface MTU refuses a datagram the guard allowed.
 * - [Unreachable] — `EHOSTUNREACH`, `ENETUNREACH`, `ENETDOWN`, `EHOSTDOWN`, `EAFNOSUPPORT`; the same
 *   five errno *names* on Node; on JVM/Android `NoRouteToHostException` plus those five errnos'
 *   `strerror` text, which is all the JDK leaves of them.
 * - [PortUnreachable] — `ECONNREFUSED` everywhere; `PortUnreachableException` on JVM/Android.
 * - [BroadcastRefused] — `EACCES`; `"Permission denied"` on JVM/Android. [NotPermitted] — `EPERM`; `"Operation not permitted"` on JVM/Android.
 *   Every backend decides between them through [permissionRefusalOf].
 * - [SourceAddressUnavailable] — the backends that read `DatagramSendOptions.source`: **Linux**
 *   and **Apple POSIX**, and in `:quic` the JVM server's one-socket-per-address
 *   composite ([SourceAddressRejection.NotBound]). Some reasons are decided before any syscall (a source
 *   in the wrong address family, an unscoped IPv6 link-local on Linux, an IPv4 source Darwin's kernel
 *   would not check) and the rest after one failed. Unconstructible on JVM/Android NIO, Node and
 *   Network.framework *by design* — a backend advertising `DatagramCapability.SourceAddressSelect`
 *   absent never reads a `SourceAddress.From` at all, so it has nothing to refuse.
 * - [WouldBlock] — `EAGAIN`, `EWOULDBLOCK`, `ENOBUFS`, `ENOMEM`; on JVM/Android the send budget running out,
 *   `"No buffer space available"` and `"Cannot allocate memory"`.
 * - [OsError] — every other errno on the three POSIX backends. **Never on JVM/Android or Node**: NIO
 *   and Node never surface an errno, so [Transport] is their raw member instead.
 * - [PlatformError] — Apple Network.framework's non-POSIX domains (dns, tls) only. Never elsewhere.
 * - [Transport] — every unclassified `IOException` (JVM/Android) or `Error` (Node), kept as the cause.
 *   **Never on the three POSIX backends**, which always have an errno and report [OsError].
 */
sealed interface DatagramSendError {
    /**
     * A failure that is not a drop: nothing was sent, and the reason is about the socket or the request, not about the moment. Sending the same again
     * fails the same way until what [describe] names has changed.
     */
    sealed interface Fault : DatagramSendError

    /** The payload exceeded what this socket can transmit in one datagram (`EMSGSIZE`). */
    @Value
    class TooLarge(
        val attempted: ByteCount,
        val limit: ByteCount,
    ) : DatagramSendError

    /**
     * This socket cannot get a datagram onto a path to the destination: `EHOSTUNREACH`, `ENETUNREACH`,
     * `ENETDOWN`, `EHOSTDOWN`, `EAFNOSUPPORT`.
     *
     * A *local* verdict — no route, the interface is gone, the next hop is dead — which is the signal
     * a migration trigger or an ICE agent branches on. Distinct from [PortUnreachable], where a path
     * exists and the peer host answered on it.
     *
     * [errno] is the platform's code where the runtime surfaces one (the POSIX backends, and Apple's
     * Network.framework POSIX domain) and 0, which is no code on any platform, where it does not: JVM/Android NIO
     * reduces the errno to an exception type or its `strerror` text before this library sees it, and
     * Node reports a name. The member is the contract; the number is a diagnostic for the backends
     * that have one.
     */
    @Value
    class Unreachable(
        val errno: Int,
    ) : DatagramSendError

    /**
     * The peer host answered an earlier datagram to this destination with ICMP port unreachable — a
     * path exists and something at the far end said nothing listens there (`ECONNREFUSED` on a
     * connected socket; the JVM's `PortUnreachableException`).
     *
     * Its own member, not a case of [Unreachable], because a consumer acts on them oppositely: an ICE
     * agent fails the candidate pair either way, but a QUIC connection must **not** migrate on it —
     * the local path is fine, the peer is not there, and no other path would change that.
     *
     * Only a *connected* socket learns of it: the kernel attributes the ICMP reply to the socket by
     * the 4-tuple, which an unconnected socket does not have. On such a socket the JDK swallows the
     * exception and the send reports success, exactly as the OS does for a bare `sendto`.
     */
    data object PortUnreachable : DatagramSendError

    /**
     * The destination is a broadcast address and the socket did not ask for `SO_BROADCAST` (`EACCES`). The call is wrong, not the system's
     * policy: ask the socket for broadcast, or send to a unicast address.
     */
    data object BroadcastRefused : Fault

    /**
     * Refused by policy for any other reason: a packet filter that dropped the datagram on its way out, or the platform's own rule (`EPERM`).
     * Someone has to change the system's policy. [errno] is 0 on the backends that do not expose one; see [Unreachable].
     */
    @Value
    class NotPermitted(
        val errno: Int,
    ) : Fault

    /**
     * The send named a source address through `DatagramSendOptions.source` that this socket could
     * not leave from, so nothing was transmitted.
     *
     * Its own member because both alternatives lie. The kernel has no errno meaning "that source is
     * not mine" — Linux answers a non-local IPv4 `IP_PKTINFO` with `ENETUNREACH` and a non-local IPv6
     * `IPV6_PKTINFO` with `EINVAL` — so passing the raw code through would tell a consumer the
     * *destination* is unreachable, which is exactly the signal a migration trigger branches on, or
     * bury the reason in [OsError]. Quietly sending unpinned instead would be worse still: a reply
     * leaving from the wrong local address is dropped by a `connect()`ed client, so an unnoticed
     * fallback to the kernel's choice reintroduces the defect the caller asked to prevent.
     *
     * Nothing was sent. A caller that would rather transmit from any source than not at all retries
     * without `SourceAddress.From`; that choice is the caller's, which is the point of reporting it.
     *
     * A **wildcard** source is not this. `0.0.0.0` / `::` name no address, so they are read as the
     * absence of a request and the platform chooses, exactly as `SourceAddress.Os` does — a decision,
     * not a silent no-op reported as an honoured request.
     */
    @Value
    class SourceAddressUnavailable(
        /** The numeric host of the refused `SourceAddress.From` — a diagnostic. Branch on [reason]. */
        val requestedHost: String,
        val reason: SourceAddressRejection,
    ) : Fault

    /** The socket could not accept the datagram before the backend stopped waiting. Transient. */
    data object WouldBlock : DatagramSendError

    /**
     * Any other POSIX failure, carrying the raw `errno` rather than a rendered message. Never
     * constructed on JVM/Android or Node, which have no errno to carry — their raw member is
     * [Transport].
     */
    @Value
    class OsError(
        val errno: Int,
    ) : Fault

    /** A failure reported in a platform's own namespace: Network.framework's `(domain, code)`. */
    @Value
    class PlatformError(
        val domain: Int,
        val code: Int,
    ) : Fault

    /**
     * The underlying transport threw something this library does not classify, and the exception owns
     * the detail (a JVM `IOException`, a Node `Error`). On JVM/Android this includes a close racing the
     * send (`ClosedChannelException` and its subtypes) — the JDK's own type is the detail there.
     */
    @Value
    class Transport(
        val cause: Throwable,
    ) : Fault

    /** Human-readable rendering. The structured value stays this sealed type; this is only display. */
    fun describe(): String =
        when (this) {
            is TooLarge -> "payload of ${attempted.inWholeBytes} bytes exceeds the ${limit.inWholeBytes} byte send limit"
            is Unreachable -> "destination unreachable${errnoSuffix(errno)}"
            is PortUnreachable -> "peer answered ICMP port unreachable"
            is BroadcastRefused -> "broadcast destination, and the socket did not ask for broadcast"
            is NotPermitted -> "send not permitted${errnoSuffix(errno)}"
            is SourceAddressUnavailable -> "cannot send from '$requestedHost': ${reason.describe()}"
            is WouldBlock -> "socket could not accept the datagram before the send deadline"
            is OsError -> "send failed (errno=$errno)"
            is PlatformError -> "send failed (domain=$domain, code=$code)"
            is Transport -> "send failed: $cause"
        }
}

/**
 * Why a source address a send named could not be used — the reason inside
 * [DatagramSendError.SourceAddressUnavailable].
 *
 * Two members, told apart by *who* refused: this library, before any syscall, or the kernel
 * afterwards. They stay apart because only one of them can be caused by the host changing under a
 * running process. An interface losing its address is a fact about the network and can happen to a
 * server that was correct a second ago; a source in the wrong address family could never have worked
 * and is a caller naming something impossible.
 */
sealed interface SourceAddressRejection {
    /**
     * The named source is not in this socket's address family — an IPv4 literal on an `AF_INET6`
     * socket, or an IPv6 one on `AF_INET`.
     *
     * Refused here rather than handed to the kernel, because the kernel does **not** refuse it: an
     * `IPV6_PKTINFO` control message on an `AF_INET` socket is silently skipped and the datagram
     * leaves from whichever address routing preferred. Passing it down would therefore be
     * indistinguishable, from the caller's side, from having honoured the request — the precise
     * defect `SourceAddress.From` exists to prevent.
     */
    data object WrongFamily : SourceAddressRejection

    /**
     * An IPv6 link-local source (`fe80::/10`) that carries no interface index.
     *
     * `fe80::1` is not one address, it is one address *per link* — the same bits name a different host
     * on every interface a machine has — so the kernel refuses to send from one, or even to bind one,
     * without being told which (`EINVAL` from both, measured). Its own member rather than [NotAssigned]
     * because that would state the opposite of the truth: the host may hold this address perfectly
     * well, and what is missing is the scope, which the caller can supply.
     */
    data object UnscopedLinkLocal : SourceAddressRejection

    /**
     * No interface on this host holds the named address, so the kernel could not build a route out of
     * it. [errno] is what the kernel reported — `sendmsg`'s `ENETUNREACH` for IPv4 and `EINVAL` for
     * IPv6 on Linux, `EADDRNOTAVAIL` on Darwin — and is a diagnostic only: the member is the contract,
     * the number is not.
     *
     * Only stated when the backend positively established it. When it could not, the answer is
     * [Undetermined] rather than this one on the balance of probability.
     */
    @Value
    class NotAssigned(
        val errno: Int,
    ) : SourceAddressRejection

    /**
     * The kernel refused a send that named this source, and the backend could not establish whether
     * the source is why: [sendErrno] is what `sendmsg` said, [probeErrno] why the locality check could
     * not answer (the process out of descriptors, ephemeral ports exhausted, a scope the probe could
     * not bind).
     *
     * Exists so that "I do not know" has somewhere to go. Folding it into [NotAssigned] would publish
     * a claim about the host that was never checked, and folding it into the raw errno would publish
     * [DatagramSendError.Unreachable] — the verdict a migration trigger and an ICE agent branch on —
     * about a peer that may be perfectly reachable. Both were real defects here; this member is what
     * removed the need to choose between them.
     */
    @Value
    class Undetermined(
        val sendErrno: Int,
        val probeErrno: Int,
    ) : SourceAddressRejection

    /**
     * The channel sends through sockets each bound to one local address, and none of them is bound to
     * the named one. Nothing was sent.
     *
     * Such a channel pins a source by choosing the socket bound to it, so a source without a socket is
     * one it cannot leave from. The host may or may not hold the address — one it gained after the
     * channel was bound is held and still unserved — so this says only what the channel knows.
     */
    data object NotBound : SourceAddressRejection

    /**
     * The backend checks a named source itself before sending, because its kernel does not refuse one
     * the host does not hold, and that check could not answer. [probeErrno] is why. Nothing was sent.
     *
     * The Darwin IPv4 path: a socket that has already sent to a destination sends from any
     * `IP_PKTINFO` source without checking it, so the check is this library's.
     */
    @Value
    class Unverified(
        val probeErrno: Int,
    ) : SourceAddressRejection

    /** Human-readable rendering, for [DatagramSendError.describe]. Display only. */
    fun describe(): String =
        when (this) {
            WrongFamily -> "it is not this socket's address family"
            UnscopedLinkLocal -> "an IPv6 link-local source needs the interface it is scoped to"
            is NotAssigned -> "no interface on this host holds it (errno=$errno)"
            is Undetermined -> "the send failed (errno=$sendErrno) and the source could not be checked (errno=$probeErrno)"
            NotBound -> "no socket of this channel is bound to it"
            is Unverified -> "it could not be checked before sending (errno=$probeErrno)"
        }
}

/**
 * The value [DatagramSendError.Unreachable.errno] and [DatagramSendError.NotPermitted.errno] carry on
 * a backend whose runtime never surfaced an errno — JVM/Android NIO, which reduces it to an exception
 * type or a `strerror` message before this library sees it, and Node, which reports a name.
 *
 * Zero is not an errno on any platform this library runs on — POSIX numbers them from 1 — so it cannot
 * be mistaken for a real code. A consumer that reads `errno` off a member tells "the platform said `EHOSTUNREACH`" from "the platform did not say" by it.
 *
 * The member is the contract, and it is the same on every backend. The number is a diagnostic for the
 * three backends that have one, and is never the thing to branch on.
 */
@InternalIoApi
const val ERRNO_NOT_SURFACED = 0

/**
 * The one table by which every backend answers a send the system refused for permission, so that a platform cannot answer another way:
 * [accessDenied] (`EACCES`, `"Permission denied"`) is a broadcast destination on a socket that did not ask for `SO_BROADCAST`, which is
 * [DatagramSendError.BroadcastRefused]; the rest (`EPERM`, `"Operation not permitted"`) is [DatagramSendError.NotPermitted] with [errno].
 */
@InternalIoApi
fun permissionRefusalOf(
    accessDenied: Boolean,
    errno: Int,
): DatagramSendError.Fault = if (accessDenied) DatagramSendError.BroadcastRefused else DatagramSendError.NotPermitted(errno)

private fun errnoSuffix(errno: Int): String = if (errno == ERRNO_NOT_SURFACED) "" else " (errno=$errno)"
