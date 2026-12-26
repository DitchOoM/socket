@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.LocalPort
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.LocalStall
import com.ditchoom.outcome.FailureException
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.FailureFacts.Cause
import com.ditchoom.outcome.FailureFacts.Retry
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Described
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.time.Duration

/**
 * Every way a transport call fails, nested coarse to fine, each leaf with its three facts ([state][FailureFacts.state],
 * [cause][FailureFacts.cause], [retry][FailureFacts.retry]) set on the leaf itself:
 *
 * ```
 * TransportFailure
 * ├── Closed    the connection is gone: ConnectionReset, BrokenPipe, EndOfStream, EndUnconfirmed, LinkLost, ClosedFault.*
 * ├── Connect   no connection was made: Refused, NetworkUnreachable, HostUnreachable, ResetWhileConnecting, AccessDenied,
 *               HandshakeClosedByPeer, HandshakeClosedByPeerApplication, OutOfMemory, DescriptorsExhausted, OsTimedOut,
 *             NoLocalPort, LinkLost, NotAllowed, Unclassified
 * ├── Listen    AddressInUse, AddressNotLocal, PermissionDenied
 * ├── UnknownHost  NoAddress, ResolveFailed
 * ├── Timeout   Connect, CheckingAddress, Handshake, Read, Write, StreamOpen
 * ├── Resource  OutOfMemory, DescriptorsExhausted (outside a dial)
 * ├── Tls       TlsFault.*, NoApplicationProtocol, CertificateHashPinning, ServerCertificateRejected,
 *               ClientCertificateRejected, IdentityUnusable
 * └── Io        IoFault.* (CallRejected and Unmapped among them)
 * ```
 *
 * One final [TransportException] carries a failure where a throw is forced. Match the fine leaf for the detail and read the
 * facts for the policy:
 *
 * ```kotlin
 * when (val failure = exception.failure) {
 *     is TransportFailure.Closed -> reconnect()
 *     is TransportFailure.Connect.Refused -> showServerDown()
 *     else -> when (failure.retry) { Retry.Transient -> backoff(); else -> giveUp() }
 * }
 * ```
 */
sealed interface TransportFailure : FailureFacts {
    /** A one-line rendering, derived on demand: nothing is built on the throw path. The leaf is the API; this is for a log. */
    val description: String

    /** The connection is gone, closed locally, by the peer, or by the path. */
    sealed interface Closed : TransportFailure {
        /** The peer sent RST (ECONNRESET / ECONNABORTED). [platform] is the platform's own words, diagnostic only. */
        @Value
        class ConnectionReset(
            val platform: PlatformDetail = PlatformDetail.None,
        ) : Closed {
            override val description: String get() = "Connection reset by peer" + platform.suffix()
            override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
            override val cause: Cause get() = Cause.Peer
            override val retry: Retry get() = Retry.Transient
        }

        /** A write reached a peer that had already closed its end (EPIPE). [platform] is the platform's own words, diagnostic only. */
        @Value
        class BrokenPipe(
            val platform: PlatformDetail = PlatformDetail.None,
        ) : Closed {
            override val description: String get() = "Broken pipe" + platform.suffix()
            override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
            override val cause: Cause get() = Cause.Peer
            override val retry: Retry get() = Retry.Transient
        }

        /** A clean end: the peer closed the connection gracefully (a read of no bytes). */
        data object EndOfStream : Closed {
            override val description: String get() = "Connection closed by peer"
            override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
            override val cause: Cause get() = Cause.Peer
            override val retry: Retry get() = Retry.Transient
        }

        /**
         * The connection ended without the peer's TLS `close_notify`, so what it sent may be whole or cut short (RFC 8446 §6.1): a
         * peer that skips it, a broken one, or someone on the path. Every byte that arrived is read first; then every read fails
         * with this (`End.Lost` with `LossKind.EndUnconfirmed` from the scoped reads and sessions).
         *
         * JVM, Android and Linux tell. Apple's Network.framework and Node do not: there it reads as a clean end, so over TLS too,
         * data that only a close ends cannot be known whole.
         */
        data object EndUnconfirmed : Closed {
            override val description: String get() = "The connection ended without TLS close_notify"
            override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
            override val cause: Cause get() = Cause.Peer
            override val retry: Retry get() = Retry.Transient
        }

        /**
         * The link was lost for [kind] while nobody ended it: the operating system's TCP gave up on a silent peer
         * ([LossKind.PeerUnanswered]), or the operating system destroyed the socket ([LossKind.DestroyedByOs], such as Android
         * dropping the sockets of a removed address). Not the peer's reset: that is [ConnectionReset]. [platform] is the platform's
         * own words, diagnostic only.
         *
         * Branch on [kind] to choose between "reconnect when the network changes" ([retry] is [Retry.OnNetworkChange]) and a peer
         * that said something. `LossKind` is an open set: keep an `else`. The [cause][FailureFacts.cause] is derived from [kind], never
         * stored beside it: [LossKind.DestroyedByOs] is [Cause.Local] (this device's system ended it), every other kind is [Cause.Network].
         */
        @Value
        class LinkLost(
            val kind: LossKind,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : Closed {
            override val description: String get() = "The link was lost: $kind" + platform.suffix()
            override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
            override val cause: Cause get() = kind.causeOfLoss()
            override val retry: Retry get() = Retry.OnNetworkChange
        }
    }

    /**
     * No connection was made to [dialed]. Always the open phase: nothing existed and nothing was sent. [platform] is what the
     * platform said beyond the leaf: its own text, or nothing. **Diagnostic only**, it varies per platform and version; branch on the
     * leaf, never on it.
     */
    sealed interface Connect : TransportFailure {
        /** Where the connect was going when it failed. */
        val dialed: Dialed

        /** What the platform said beyond the leaf. Diagnostic only. */
        val platform: PlatformDetail

        /** The remote host actively refused the connection (ECONNREFUSED). */
        @Value
        class Refused(
            override val dialed: Dialed,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "Connection refused by peer: $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Peer
            override val retry: Retry get() = Retry.Transient
        }

        /** No route to the destination network (ENETUNREACH). */
        @Value
        class NetworkUnreachable(
            override val dialed: Dialed,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "Network is unreachable: $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Network
            override val retry: Retry get() = Retry.OnNetworkChange
        }

        /** No route to the destination host (EHOSTUNREACH). */
        @Value
        class HostUnreachable(
            override val dialed: Dialed,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "No route to host: $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Network
            override val retry: Retry get() = Retry.Transient
        }

        /** The peer reset the connection while it was being made: a reset racing the connect. Nothing was ever open. */
        @Value
        class ResetWhileConnecting(
            override val dialed: Dialed,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "Connection reset while connecting: $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Peer
            override val retry: Retry get() = Retry.Transient
        }

        /**
         * The operating system destroyed the socket while it was still connecting, for [kind]: the same reasons as [Closed.LinkLost]
         * on an open connection ([LossKind.DestroyedByOs], such as Android dropping the sockets of a removed address). Not the peer's
         * reset ([ResetWhileConnecting]) and not a timeout. Nothing was sent. Retry when the network changes. `LossKind` is an open set:
         * keep an `else`. The [cause][FailureFacts.cause] is derived from [kind] as in [Closed.LinkLost].
         */
        @Value
        class LinkLost(
            override val dialed: Dialed,
            val kind: LossKind,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "The link was lost while connecting: $kind, $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = kind.causeOfLoss()
            override val retry: Retry get() = Retry.OnNetworkChange
        }

        /**
         * The peer answered the handshake with a CONNECTION_CLOSE carrying transport error [code] (RFC 9000 §20.1, frame type 0x1c)
         * and said [reason], its reason phrase (empty when it sent none): a peer that cannot serve the connection, not one that is
         * absent. [Refused] is the network's answer and stays for ECONNREFUSED or an ICMP port-unreachable.
         */
        @Value
        class HandshakeClosedByPeer(
            override val dialed: Dialed,
            val code: Long,
            val reason: String,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String
                get() = "The peer closed the handshake with transport error 0x${code.toString(
                    16,
                )}${reasonSuffix(reason)}: $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Peer
            override val retry: Retry get() = Retry.NotAsIs
        }

        /**
         * The peer answered the handshake with an application CONNECTION_CLOSE (frame type 0x1d) carrying [code], its application
         * protocol's error, and said [reason] (empty when it sent none).
         */
        @Value
        class HandshakeClosedByPeerApplication(
            override val dialed: Dialed,
            val code: Long,
            val reason: String,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String
                get() = "The peer closed the handshake with application error 0x${code.toString(
                    16,
                )}${reasonSuffix(reason)}: $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Peer
            override val retry: Retry get() = Retry.NotAsIs
        }

        /**
         * Something withholds [access] from this app, so there is no path until it changes: the user's settings (Apple's Local Network
         * privacy grant, cellular or Wi-Fi data turned off), or a policy of this host ([NetworkAccess.SystemPolicy],
         * [NetworkAccess.RoutePolicy]). Retrying cannot help; say what to change. Every one of them is on this side, so the
         * [cause][FailureFacts.cause] is [Cause.Local].
         */
        @Value
        class AccessDenied(
            override val dialed: Dialed,
            val access: NetworkAccess,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "${access.description}: $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Local
            override val retry: Retry get() = Retry.NotAsIs
        }

        /** The platform could not allocate memory to establish the connection (ENOMEM). */
        @Value
        class OutOfMemory(
            override val dialed: Dialed,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "Out of memory establishing connection: $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Local
            override val retry: Retry get() = Retry.Transient
        }

        /** No file descriptor was left for the socket, as [exhaustion] says (`EMFILE` / `ENFILE`). */
        @Value
        class DescriptorsExhausted(
            override val dialed: Dialed,
            val exhaustion: DescriptorExhaustion,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "Socket could not be created: ${exhaustion.description}: $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Local
            override val retry: Retry get() = Retry.Transient
        }

        /**
         * The operating system's own TCP gave up on the connect: its SYN retransmissions went unanswered (ETIMEDOUT at connect). Not
         * our deadline ([Timeout.Connect], which the caller set and which names it): this is the kernel's, so no deadline is carried.
         * The path or the peer is silent; try again, or when the network changes.
         */
        @Value
        class OsTimedOut(
            override val dialed: Dialed,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "The system gave up connecting: $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Network
            override val retry: Retry get() = Retry.Transient
        }

        /**
         * This device has no local port to connect from: its ephemeral range is used up, or the chosen 4-tuple is held by a socket
         * still in use (EADDRNOTAVAIL at connect). Ports free as sockets close, so a later connect may succeed.
         */
        @Value
        class NoLocalPort(
            override val dialed: Dialed,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "No local port was free to connect from: $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Local
            override val retry: Retry get() = Retry.Transient
        }

        /**
         * The config's [DialCheck] refused the address of [dialed], for [why], so it was not dialled: no address of the target was
         * allowed. When some were, the connect fails with what dialling those came to. The same dial is refused again, so it is
         * not retried as it is; only [DialRefusal.TranslationUnknown] is this network's answer and not the check's, and another try may
         * get another one.
         */
        @Value
        class NotAllowed(
            override val dialed: Dialed.Endpoint,
            val why: DialRefusal,
        ) : Connect {
            /** The platform was never asked. */
            override val platform: PlatformDetail get() = PlatformDetail.None
            override val description: String get() = "Not allowed to connect ($why): $dialed"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause
                get() =
                    when (why) {
                        is DialRefusal.TranslationUnknown -> Cause.Network
                        is DialRefusal.NotPublic, DialRefusal.CloudInternal, is DialRefusal.Stated, is DialRefusal.CheckThrew,
                        -> Cause.Local
                    }
            override val retry: Retry
                get() =
                    when (why) {
                        is DialRefusal.TranslationUnknown -> Retry.OnNetworkChange
                        is DialRefusal.NotPublic, DialRefusal.CloudInternal, is DialRefusal.Stated, is DialRefusal.CheckThrew,
                        -> Retry.NotAsIs
                    }
        }

        /**
         * A connect failure this library does not (yet) classify; [platform] keeps the platform's own words, diagnostic only. If a
         * new condition needs portable handling, promote it to its own leaf and map it in every platform mapper. Its facts are
         * the cautious ones: the cause is not known, so it is not retried as it is.
         */
        @Value
        class Unclassified(
            override val dialed: Dialed,
            override val platform: PlatformDetail,
        ) : Connect {
            override val description: String get() = "Unclassified connection failure: $dialed${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Local
            override val retry: Retry get() = Retry.NotAsIs
        }
    }

    /**
     * A listening socket could not be bound. Always the open phase: nothing was bound and nothing was accepted. [platform] is the
     * platform's own words, diagnostic only.
     */
    sealed interface Listen : TransportFailure {
        /** What the platform said beyond the leaf. Diagnostic only. */
        val platform: PlatformDetail

        /** [port] is held by another socket (EADDRINUSE at bind or listen). It may be free later. */
        @Value
        class AddressInUse(
            val port: LocalPort,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Listen {
            override val description: String get() = "Address already in use: port $port${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Local
            override val retry: Retry get() = Retry.Transient
        }

        /**
         * The address to bind is not assigned to this host (EADDRNOTAVAIL at bind). It becomes valid only when the host's addresses
         * change, so retry when the network does.
         */
        @Value
        class AddressNotLocal(
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Listen {
            override val description: String get() = "The address is not assigned to this host" + platform.suffix()
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Local
            override val retry: Retry get() = Retry.OnNetworkChange
        }

        /** This process may not bind [port]: a reserved port without the privilege, or a security module refused (EACCES at bind). */
        @Value
        class PermissionDenied(
            val port: LocalPort,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Listen {
            override val description: String get() = "Permission denied to bind port $port${platform.suffix()}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Local
            override val retry: Retry get() = Retry.NotAsIs
        }
    }

    /** DNS resolution failed for [name]. Only a name can fail to resolve: an IP literal is never resolved. */
    sealed interface UnknownHost : TransportFailure {
        /** The name that did not resolve. */
        val name: Host.Name

        /** The resolver answered, and the name has no address. */
        @Value
        class NoAddress(
            override val name: Host.Name,
        ) : UnknownHost {
            override val description: String get() = "Failed to get a socket address for hostname: $name (no address)"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Peer
            override val retry: Retry get() = Retry.NotAsIs
        }

        /** The resolver could not answer, for [why]. */
        @Value
        class ResolveFailed(
            override val name: Host.Name,
            val why: ResolveFailure,
        ) : UnknownHost {
            override val description: String get() = "Failed to get a socket address for hostname: $name ($why)"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Network
            override val retry: Retry
                get() =
                    when (why) {
                        // Only the lookups of this process stood in the way, and they end.
                        ResolveFailure.NotAsked -> Retry.Transient
                        ResolveFailure.NotFound, ResolveFailure.Unexplained, ResolveFailure.NoNetwork, ResolveFailure.TimedOut,
                        ResolveFailure.Unsupported, is ResolveFailure.Os,
                        -> Retry.OnNetworkChange
                    }
        }
    }

    /**
     * A deadline passed. [localStall] says whether this process stalled around the timeout, so it was not (only) the network's
     * silence; see [LocalStall].
     */
    sealed interface Timeout : TransportFailure {
        /** Whether this process stalled around the timeout. */
        val localStall: LocalStall

        /** The connect handshake exceeded [deadline]; [dialed] is where it was going. */
        @Value
        class Connect(
            val deadline: Duration,
            val dialed: Dialed,
            override val localStall: LocalStall,
        ) : Timeout {
            override val description: String get() = "Connection to $dialed timed out after $deadline"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Time
            override val retry: Retry get() = Retry.Transient
        }

        /**
         * The config's [DialCheck] had not answered about [dialed] after [deadline], so nothing was dialled: the wait was for this app's
         * own check (or for the lookup that finds the network's NAT64), not for the peer, whose silence is [Connect].
         */
        @Value
        class CheckingAddress(
            val deadline: Duration,
            val dialed: Dialed,
            override val localStall: LocalStall,
        ) : Timeout {
            override val description: String get() = "The dial check had not answered about $dialed after $deadline"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Time
            override val retry: Retry get() = Retry.Transient
        }

        /**
         * A handshake (QUIC's) ran out of its bound with nothing from the peer; the bound itself is not carried here. No connection
         * was handed over.
         */
        @Value
        class Handshake(
            override val localStall: LocalStall,
        ) : Timeout {
            override val description: String get() = "The handshake timed out"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Time
            override val retry: Retry get() = Retry.Transient
        }

        /** A read exceeded [deadline] (the `Deadline.Within` contract). */
        @Value
        class Read(
            val deadline: Duration,
            override val localStall: LocalStall,
        ) : Timeout {
            override val description: String get() = "Read timed out after $deadline"
            override val state: FailureFacts.State get() = TransportStates.usableSentNoAck
            override val cause: Cause get() = Cause.Time
            override val retry: Retry get() = Retry.Transient
        }

        /** A write exceeded [deadline]. */
        @Value
        class Write(
            val deadline: Duration,
            override val localStall: LocalStall,
        ) : Timeout {
            override val description: String get() = "Write timed out after $deadline"
            override val state: FailureFacts.State get() = TransportStates.endedSentNoAck
            override val cause: Cause get() = Cause.Time
            override val retry: Retry get() = Retry.Transient
        }

        /**
         * Opening a stream waited [deadline] for the peer to allow another one (a multiplexed transport whose peer limits how many
         * streams may be open at once, such as QUIC's MAX_STREAMS). Nothing was created: the connection is still usable and a
         * later open may succeed.
         */
        @Value
        class StreamOpen(
            val deadline: Duration,
            override val localStall: LocalStall,
        ) : Timeout {
            override val description: String get() = "Stream open timed out after $deadline waiting for the peer's stream limit"
            override val state: FailureFacts.State get() = TransportStates.usableNotSent
            override val cause: Cause get() = Cause.Time
            override val retry: Retry get() = Retry.Transient
        }
    }

    /**
     * The platform ran out of a resource (descriptors, memory) while a socket was used for something that names no connect target:
     * an accept, an open, a read. A connect that ran out of one is a [Connect.OutOfMemory] or [Connect.DescriptorsExhausted],
     * which name where it was going. The call did nothing; what it was used on is still there.
     */
    sealed interface Resource : TransportFailure {
        /** What the platform said beyond the leaf. Diagnostic only. */
        val platform: PlatformDetail

        /** The platform could not allocate memory (ENOMEM). */
        @Value
        class OutOfMemory(
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Resource {
            override val description: String get() = "Out of memory" + platform.suffix()
            override val state: FailureFacts.State get() = TransportStates.usableNotSent
            override val cause: Cause get() = Cause.Local
            override val retry: Retry get() = Retry.Transient
        }

        /** No file descriptor was left, as [exhaustion] says (`EMFILE` / `ENFILE`). */
        @Value
        class DescriptorsExhausted(
            val exhaustion: DescriptorExhaustion,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Resource {
            override val description: String get() = "Socket could not be created: ${exhaustion.description}" + platform.suffix()
            override val state: FailureFacts.State get() = TransportStates.usableNotSent
            override val cause: Cause get() = Cause.Local
            override val retry: Retry get() = Retry.Transient
        }
    }

    /** Certificate, handshake, ALPN, pinning, identity and trust failures. The leaves of the TLS stack's own faults are [TlsFault]. */
    sealed interface Tls : TransportFailure {
        /**
         * The server answered the ALPN offer with a `no_application_protocol` alert (RFC 7301 §3.2): it speaks none of [offered].
         * Retrying with the same offer fails the same way.
         */
        @Value
        class NoApplicationProtocol(
            val offered: List<ApplicationProtocol>,
        ) : Tls {
            override val description: String get() = "The server accepts none of the offered application protocols $offered"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Peer
            override val retry: Retry get() = Retry.NotAsIs
        }

        /**
         * Leaf-certificate hash pinning (W3C `serverCertificateHashes`) rejected the peer. Produced by the quiche backend on every
         * platform with QUIC, Apple included, after the handshake; [failure] is a sealed type a `when` discriminates exhaustively.
         */
        @Value
        class CertificateHashPinning(
            val failure: CertificateHashPinningFailure,
        ) : Tls {
            override val description: String get() = failure.description
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Trust
            override val retry: Retry get() = Retry.NotAsIs
        }

        /**
         * A client refused the server's certificate chain, for [rejection]: a QUIC client before the connection is handed to the
         * caller, a TLS client during the handshake. The connection is already closed.
         */
        @Value
        class ServerCertificateRejected(
            val rejection: PeerCertificateRejection,
        ) : Tls {
            override val description: String get() = rejection.description
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Trust
            override val retry: Retry get() = Retry.NotAsIs
        }

        /**
         * A server refused the certificate chain a client presented, for [rejection] ([PeerCertificateRejection.NoPeerCertificate]
         * when [ClientAuth.Required] found none): the connection is closed and the server goes on accepting.
         */
        @Value
        class ClientCertificateRejected(
            val rejection: PeerCertificateRejection,
        ) : Tls {
            override val description: String get() = rejection.description
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Trust
            override val retry: Retry get() = Retry.NotAsIs
        }

        /**
         * A TLS endpoint could not use its configured [identity][TlsIdentity], as [fault] says: a server was not bound, a client did
         * not connect.
         */
        @Value
        class IdentityUnusable(
            val fault: TlsIdentityFault,
        ) : Tls {
            override val description: String get() = "TLS identity unusable: ${fault.description}"
            override val state: FailureFacts.State get() = TransportStates.neverOpened
            override val cause: Cause get() = Cause.Caller
            override val retry: Retry get() = Retry.NotAsIs
        }
    }

    /** A socket I/O error that fits no more specific area; the leaves are [IoFault]. */
    sealed interface Io : TransportFailure
}

private fun reasonSuffix(reason: String): String = if (reason.isEmpty()) "" else " (\"$reason\")"

/** What the platform said about a failure beyond its leaf: its own text, or nothing. Diagnostic only; never branch on it. */
sealed interface PlatformDetail {
    /** The platform said nothing more. */
    data object None : PlatformDetail

    /** The platform's own words. */
    @Value
    class Text(
        val text: String,
    ) : PlatformDetail

    companion object {
        /** What a platform call's message says: its words, or nothing when it gave none. */
        fun of(message: String?): PlatformDetail = if (message == null) None else Text(message)
    }

    /** The platform's words, or [default] when it said nothing. */
    fun textOr(default: String): String = if (this is Text) text else default

    /** A message tail: ` (text)`, or nothing. */
    fun suffix(): String = if (this is Text) " ($text)" else ""
}

/**
 * A kind of network access a user or this host can withhold from one app.
 *
 * Two values were considered and have no producer, so they do not exist. A firewall on the path (an ICMP admin-prohibited) is
 * not seen as such: Linux IPv4 reports it as EHOSTUNREACH (`icmp.c:175-176`), Linux IPv6 as EACCES (`ipv6/icmp.c:1113-1115,1129-1135`,
 * which is [SystemPolicy]) and XNU as ECONNREFUSED (`ip_input.c:3008-3015`, `tcp_subr.c:2737-2740`). A restricted interface
 * (XNU's `inp_restricted_send`, `in_pcb.c:1671-1681,1814-1817`) is never reported: Network.framework reports the denied cellular or Wi-Fi as
 * [CellularData] or [WifiData] (`nw_path_unsatisfied_reason_t`), and the shim sets no prohibit-expensive or prohibit-constrained.
 */
enum class NetworkAccess(
    val description: String,
) {
    /**
     * Reaching devices on the local network: Apple's Local Network privacy grant, or Android's
     * `ACCESS_LOCAL_NETWORK` runtime permission (Android 17+, for apps targeting API 37+).
     */
    LocalNetwork("This app is not allowed to reach the local network"),

    /** Cellular data for this app. */
    CellularData("Cellular data is turned off for this app"),

    /** Wi-Fi for this app. */
    WifiData("Wi-Fi is turned off for this app"),

    /** This host's own policy refuses the connection: a Linux security module (SELinux, AppArmor), a cgroup BPF program or a local firewall. */
    SystemPolicy("This system's security policy refuses the connection"),

    /** A route on this host refuses the destination: a `prohibit` or `blackhole` route. */
    RoutePolicy("A route on this system prohibits the destination"),
}

/** Why a [TlsIdentity] cannot be used. */
enum class TlsIdentityFault(
    val description: String,
) {
    /** The PEM or PKCS#12 bytes could not be read. */
    Unreadable("the certificate or key could not be read"),

    /** The identity holds no certificate or no private key. */
    Incomplete("no certificate or no private key"),

    /** The PKCS#12 store did not open with the password given. */
    WrongPassword("the PKCS#12 password is wrong"),

    /** The private key's algorithm is not one this platform supports. */
    UnsupportedKeyAlgorithm("the private key's algorithm is not supported here"),

    /** The private key does not belong to the leaf certificate. */
    KeyDoesNotMatch("the private key does not match the leaf certificate"),

    /** The platform cannot present a client certificate (`TlsConfig.withClientIdentity`) yet. */
    ClientIdentityUnsupported("this platform cannot present a client certificate yet"),

    /** The platform cannot serve TLS from a TCP server. */
    ServerTlsUnsupported("this platform cannot terminate TLS on a TCP server yet"),

    /** The platform cannot use a PEM identity; use [TlsIdentity.pkcs12] (Apple takes PKCS#12 only). */
    PemUnsupportedOnPlatform("this platform cannot use a PEM identity; use TlsIdentity.pkcs12"),

    /** The platform cannot serve [ClientAuth.Optional] (Apple: Network.framework has no way to ask without requiring). */
    ClientAuthOptionalUnsupported("this platform cannot serve ClientAuth.Optional; use None or Required"),
}

/**
 * The one exception the transport throws, where a throw is forced: the throwing form of a verb, a misuse, a callback that threw,
 * an interop caller. It carries the [failure] and derives its message from it, so nothing is built on the throw path.
 * Match `exception.failure` for the leaf; `failureFacts()` gives the facts of any module's exception alike.
 */
class TransportException(
    override val failure: TransportFailure,
    override val cause: Throwable? = null,
) : Exception(),
    FailureException,
    Described {
    override val message: String get() = failure.description

    override fun describe(out: FactWriter) = failure.describeTo(out)
}

/** Who is behind a lost link, derived from its [LossKind]: the operating system's own destruction is this device's, every other loss the path's. */
internal fun LossKind.causeOfLoss(): Cause = if (this == LossKind.DestroyedByOs) Cause.Local else Cause.Network
