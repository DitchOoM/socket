@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.LocalPort
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.LocalStall
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureException
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Described
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.time.Duration

/**
 * Every way a transport call fails, nested coarse to fine, each leaf with its [kind]: ask that first, and the leaf where you need
 * what only it knows.
 *
 * ```text
 * TransportFailure
 * ├── Closed    the connection is gone: ConnectionReset, BrokenPipe, EndOfStream, EndUnconfirmed, LinkLost, ClosedFault.*
 * ├── Connect   no connection was made: Refused, NetworkUnreachable, HostUnreachable, ResetWhileConnecting, AccessDenied,
 *               HandshakeClosedByPeer, HandshakeClosedByPeerApplication, OutOfMemory, DescriptorsExhausted, OsTimedOut,
 *             NoLocalPort, LinkLost, NotAllowed, NoAllowedNetwork, Unclassified
 * ├── Listen    AddressInUse, AddressNotLocal, PermissionDenied, NoAllowedNetwork, ChoosesNoNetwork
 * ├── UnknownHost  NoAddress, ResolveFailed
 * ├── Timeout   Connect, CheckingAddress, Handshake, Read, Write
 * ├── Resource  OutOfMemory, DescriptorsExhausted (outside a dial), NoSocket
 * ├── Tls       TlsFault.*, NoApplicationProtocol, CertificateHashPinning, ServerCertificateRejected,
 *               ClientCertificateRejected, IdentityUnusable
 * └── Io        IoFault.* (CallRejected and Unmapped among them)
 * ```
 *
 * One final [TransportException] carries a failure where a throw is forced. Match the fine leaf for the detail and ask its kind
 * for the policy:
 *
 * ```kotlin given="exception: TransportException, reconnect: () -> Unit, showServerDown: () -> Unit, backoff: () -> Unit, giveUp: () -> Unit"
 * when (val failure = exception.failure) {
 *     is TransportFailure.Closed -> reconnect()
 *     is TransportFailure.Connect.Refused -> showServerDown()
 *     else -> when (failure.kind.retry) { Retry.Soon -> backoff()
 *         else -> giveUp() }
 * }
 * ```
 */
@OptIn(ProtocolAuthor::class)
sealed interface TransportFailure : Failure {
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
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Closed/ConnectionReset(platform=$platform)"
        }

        /** A write reached a peer that had already closed its end (EPIPE). [platform] is the platform's own words, diagnostic only. */
        @Value
        class BrokenPipe(
            val platform: PlatformDetail = PlatformDetail.None,
        ) : Closed {
            override val description: String get() = "Broken pipe" + platform.suffix()
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Closed/BrokenPipe(platform=$platform)"
        }

        /** A clean end: the peer closed the connection gracefully (a read of no bytes). */
        data object EndOfStream : Closed {
            override val description: String get() = "Connection closed by peer"
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Closed/EndOfStream"
        }

        /**
         * The connection ended without the peer's TLS `close_notify`, so what it sent may be whole or cut short (RFC 8446 §6.1): a
         * peer that skips it, a broken one, or someone on the path. Every byte that arrived is read first; then every read fails
         * with this (`End.Lost` with `LossKind.EndUnconfirmed` from the scoped reads and sessions).
         *
         * JVM, Android and Linux tell. Apple's Network.framework and Node do not: there it reads as a clean end, so over TLS too,
         * data that only a close ends cannot be known whole. On Node on Linux a reset right after the handshake can read as one as well.
         */
        data object EndUnconfirmed : Closed {
            override val description: String get() = "The connection ended without TLS close_notify"
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Closed/EndUnconfirmed"
        }

        /**
         * The link was lost for [why] while nobody ended it: the operating system's TCP gave up on a silent peer
         * ([LossKind.PeerUnanswered]), or the operating system destroyed the socket ([LossKind.DestroyedByOs], such as Android
         * dropping the sockets of a removed address). Not the peer's reset: that is [ConnectionReset]. [platform] is the platform's
         * own words, diagnostic only.
         *
         * `LossKind` is an open set: keep an `else`.
         */
        @Value
        class LinkLost(
            val why: LossKind,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : Closed {
            override val description: String get() = "The link was lost: $why" + platform.suffix()
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Closed/LinkLost(why=$why, platform=$platform)"
        }

        /**
         * The connection was put on [network] by its config's choice of networks (`withNetworks`), and that is over, for [why]. It went to no other
         * network: a TCP connection cannot move. Dial again; the dial asks for an allowed network anew. A read or a write says
         * `End.Lost(NetworkGone)` with this as its cause.
         */
        @Value
        class NetworkLost(
            val network: ConnectionNetwork,
            val why: NetworkEnd,
        ) : Closed {
            override val description: String get() = "The network of the connection is lost ($network): ${why.description}"
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Closed/NetworkLost(network=$network, why=$why)"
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
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Connect/Refused(dialed=$dialed, platform=$platform)"
        }

        /** This device has no network that leads anywhere (ENETUNREACH, ENETDOWN). */
        @Value
        class NetworkUnreachable(
            override val dialed: Dialed,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "Network is unreachable: $dialed${platform.suffix()}"
            override val kind: FailureKind get() = FailureKind.offline

            override fun toString(): String = "Failure/Socket/Connect/NetworkUnreachable(dialed=$dialed, platform=$platform)"
        }

        /** No way to the destination, while the device has a network (EHOSTUNREACH; an IPv6 address from a network with only IPv4). */
        @Value
        class HostUnreachable(
            override val dialed: Dialed,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "No route to host: $dialed${platform.suffix()}"
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Connect/HostUnreachable(dialed=$dialed, platform=$platform)"
        }

        /** The peer reset the connection while it was being made: a reset racing the connect. Nothing was ever open. */
        @Value
        class ResetWhileConnecting(
            override val dialed: Dialed,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "Connection reset while connecting: $dialed${platform.suffix()}"
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Connect/ResetWhileConnecting(dialed=$dialed, platform=$platform)"
        }

        /**
         * The operating system destroyed the socket while it was still connecting, for [why]: the same reasons as [Closed.LinkLost]
         * on an open connection ([LossKind.DestroyedByOs], such as Android dropping the sockets of a removed address). Not the peer's
         * reset ([ResetWhileConnecting]) and not a timeout. Nothing was sent. `LossKind` is an open set:
         * keep an `else`.
         */
        @Value
        class LinkLost(
            override val dialed: Dialed,
            val why: LossKind,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "The link was lost while connecting: $why, $dialed${platform.suffix()}"
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Connect/LinkLost(dialed=$dialed, why=$why, platform=$platform)"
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
            override val kind: FailureKind get() = quicTransportErrorKind(code)

            override fun toString(): String =
                "Failure/Socket/Connect/HandshakeClosedByPeer(dialed=$dialed, code=$code, reason=$reason, platform=$platform)"
        }

        /**
         * The peer answered the handshake with an application CONNECTION_CLOSE (frame type 0x1d) carrying [code], its application
         * protocol's error, and said [reason] (empty when it sent none). What the number means is that protocol's to say and is not known
         * here, so it is [FailureKind.NoConnection], as the close of an open connection is: a server that restarts ends a handshake so too.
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
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String =
                "Failure/Socket/Connect/HandshakeClosedByPeerApplication(dialed=$dialed, code=$code, reason=$reason, platform=$platform)"
        }

        /**
         * Something withholds [access] from this app, so there is no path until it changes: the user's settings (Apple's Local Network
         * privacy grant, cellular or Wi-Fi data turned off), or a policy of this host ([NetworkAccess.SystemPolicy],
         * [NetworkAccess.RoutePolicy]). Retrying cannot help until then: its [kind] names what to
         * change ([FailureKind.NeedsUser.action]), where there is a switch an app could name.
         */
        @Value
        class AccessDenied(
            override val dialed: Dialed,
            val access: NetworkAccess,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "${access.description}: $dialed${platform.suffix()}"
            override val kind: FailureKind get() = FailureKind.needsUser(access.action)

            override fun toString(): String = "Failure/Socket/Connect/AccessDenied(dialed=$dialed, access=$access, platform=$platform)"
        }

        /**
         * The platform had no memory or buffers to establish the connection (`ENOMEM`, `ENOBUFS`). Windows answers the same
         * (`WSAENOBUFS`) when no local port is left to connect from. It passes: a later connect may succeed.
         */
        @Value
        class OutOfMemory(
            override val dialed: Dialed,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "Out of memory establishing connection: $dialed${platform.suffix()}"
            override val kind: FailureKind get() = FailureKind.busy

            override fun toString(): String = "Failure/Socket/Connect/OutOfMemory(dialed=$dialed, platform=$platform)"
        }

        /** No file descriptor was left for the socket, as [exhaustion] says (`EMFILE` / `ENFILE`). */
        @Value
        class DescriptorsExhausted(
            override val dialed: Dialed,
            val exhaustion: DescriptorExhaustion,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Connect {
            override val description: String get() = "Socket could not be created: ${exhaustion.description}: $dialed${platform.suffix()}"
            override val kind: FailureKind get() = FailureKind.busy

            override fun toString(): String =
                "Failure/Socket/Connect/DescriptorsExhausted(dialed=$dialed, exhaustion=$exhaustion, platform=$platform)"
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
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Connect/OsTimedOut(dialed=$dialed, platform=$platform)"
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
            override val kind: FailureKind get() = FailureKind.busy

            override fun toString(): String = "Failure/Socket/Connect/NoLocalPort(dialed=$dialed, platform=$platform)"
        }

        /**
         * The config's [DialCheck] refused the address of [dialed], for [why], so it was not dialled: no address of the target was
         * allowed. When some were, the connect fails with what dialing those came to. The same dial is refused again, so it is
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
            override val kind: FailureKind get() = why.kind

            override fun toString(): String = "Failure/Socket/Connect/NotAllowed(dialed=$dialed, why=$why)"
        }

        /**
         * The connection may use only some networks (`withNetworks`) and got none of them, for [why]. Nothing was sent, by any
         * network.
         */
        @Value
        class NoAllowedNetwork(
            override val dialed: Dialed,
            val why: NetworkRefusal,
        ) : Connect {
            /** The platform was never asked to dial. */
            override val platform: PlatformDetail get() = PlatformDetail.None
            override val description: String get() = "No allowed network (${why.description}): $dialed"
            override val kind: FailureKind get() = why.kind

            override fun toString(): String = "Failure/Socket/Connect/NoAllowedNetwork(dialed=$dialed, why=$why)"
        }

        /**
         * A connect failure this library does not (yet) classify; [platform] keeps the platform's own words, diagnostic only. If a
         * new condition needs portable handling, promote it to its own leaf and map it in every platform mapper. Nobody
         * knows what it is, so it is not retried as it is.
         */
        @Value
        class Unclassified(
            override val dialed: Dialed,
            override val platform: PlatformDetail,
        ) : Connect {
            override val description: String get() = "Unclassified connection failure: $dialed${platform.suffix()}"
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/Socket/Connect/Unclassified(dialed=$dialed, platform=$platform)"
        }
    }

    /**
     * A socket could not be bound to the local address or port the call names: a listening one, a datagram one, or the `from` of an
     * `openUdp`. Always the open phase: nothing was bound and nothing was accepted. [platform] is the platform's own words, diagnostic only.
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
            override val kind: FailureKind get() = FailureKind.busy

            override fun toString(): String = "Failure/Socket/Listen/AddressInUse(port=$port, platform=$platform)"
        }

        /**
         * The address to bind is not assigned to this host (EADDRNOTAVAIL at bind). The call names it, so it is the
         * call that changes.
         */
        @Value
        class AddressNotLocal(
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Listen {
            override val description: String get() = "The address is not assigned to this host" + platform.suffix()
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun toString(): String = "Failure/Socket/Listen/AddressNotLocal(platform=$platform)"
        }

        /** This process may not bind [port]: a reserved port without the privilege, or a security module refused (EACCES at bind). */
        @Value
        class PermissionDenied(
            val port: LocalPort,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Listen {
            override val description: String get() = "Permission denied to bind port $port${platform.suffix()}"
            override val kind: FailureKind get() = FailureKind.declined

            override fun toString(): String = "Failure/Socket/Listen/PermissionDenied(port=$port, platform=$platform)"
        }

        /**
         * None of the [networks] this config may use (`withNetworks`) can carry the datagram channel, for [why]. Nothing was bound.
         */
        @Value
        class NoAllowedNetwork(
            val networks: AllowedNetworks,
            val why: NetworkRefusal,
        ) : Listen {
            /** The platform was never asked to bind. */
            override val platform: PlatformDetail get() = PlatformDetail.None
            override val description: String get() = "Not bound on $networks: ${why.description}"
            override val kind: FailureKind get() = why.kind

            override fun toString(): String = "Failure/Socket/Listen/NoAllowedNetwork(networks=$networks, why=$why)"
        }

        /**
         * The bind's config names the [networks] a connection may use (`withNetworks`), and a bind is reached where it is bound:
         * bind the address of the interface you want, with a config that allows every network. Nothing was bound.
         */
        @Value
        class ChoosesNoNetwork(
            val networks: AllowedNetworks,
        ) : Listen {
            /** The platform was never asked to bind. */
            override val platform: PlatformDetail get() = PlatformDetail.None
            override val description: String get() = "A bind chooses its network by its address, not by $networks"
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun toString(): String = "Failure/Socket/Listen/ChoosesNoNetwork(networks=$networks)"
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
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/UnknownHost/NoAddress(name=$name)"
        }

        /** The resolver could not answer, for [why]. */
        @Value
        class ResolveFailed(
            override val name: Host.Name,
            val why: ResolveFailure,
        ) : UnknownHost {
            override val description: String get() = "Failed to get a socket address for hostname: $name ($why)"
            override val kind: FailureKind get() = why.kind

            override fun toString(): String = "Failure/Socket/UnknownHost/ResolveFailed(name=$name, why=$why)"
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
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Timeout/Connect(deadline=$deadline, dialed=$dialed, localStall=$localStall)"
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
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String =
                "Failure/Socket/Timeout/CheckingAddress(deadline=$deadline, dialed=$dialed, localStall=$localStall)"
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
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "Failure/Socket/Timeout/Handshake(localStall=$localStall)"
        }

        /** A read exceeded [deadline] (the `Deadline.Within` contract). */
        @Value
        class Read(
            val deadline: Duration,
            override val localStall: LocalStall,
        ) : Timeout {
            override val description: String get() = "Read timed out after $deadline"
            override val kind: FailureKind get() = FailureKind.tooSlow

            override fun toString(): String = "Failure/Socket/Timeout/Read(deadline=$deadline, localStall=$localStall)"
        }

        /**
         * A write exceeded [deadline] with [bytesTaken] bytes of it out. 0: none of it left, so it may be made again, on this connection if it is
         * still open. More: a part may have reached the peer, so the connection is closed; what the system had without saying how much of it it sent
         * counts as out. A write that was whole on the wire as the bound passed is no timeout.
         */
        @Value
        class Write(
            val deadline: Duration,
            override val localStall: LocalStall,
            val bytesTaken: Long,
        ) : Timeout {
            override val description: String get() = "Write timed out after $deadline, $bytesTaken bytes of it out"
            override val kind: FailureKind get() = FailureKind.tooSlow

            override fun toString(): String =
                "Failure/Socket/Timeout/Write(deadline=$deadline, localStall=$localStall, bytesTaken=$bytesTaken)"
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

        /** The platform had no memory or buffers (`ENOMEM`, `ENOBUFS`; `WSAENOBUFS` on Windows, at a bind also when no local port is left). */
        @Value
        class OutOfMemory(
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Resource {
            override val description: String get() = "Out of memory" + platform.suffix()
            override val kind: FailureKind get() = FailureKind.busy

            override fun toString(): String = "Failure/Socket/Resource/OutOfMemory(platform=$platform)"
        }

        /** No file descriptor was left, as [exhaustion] says (`EMFILE` / `ENFILE`). */
        @Value
        class DescriptorsExhausted(
            val exhaustion: DescriptorExhaustion,
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Resource {
            override val description: String get() = "Socket could not be created: ${exhaustion.description}" + platform.suffix()
            override val kind: FailureKind get() = FailureKind.busy

            override fun toString(): String = "Failure/Socket/Resource/DescriptorsExhausted(exhaustion=$exhaustion, platform=$platform)"
        }

        /** The system made no datagram socket, or none it could tell the address of, and did not say what it ran out of. It passes. */
        @Value
        class NoSocket(
            override val platform: PlatformDetail = PlatformDetail.None,
        ) : Resource {
            override val description: String get() = "The system made no socket" + platform.suffix()
            override val kind: FailureKind get() = FailureKind.busy

            override fun toString(): String = "Failure/Socket/Resource/NoSocket(platform=$platform)"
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
            override val kind: FailureKind get() = FailureKind.declined

            override fun toString(): String = "Failure/Socket/Tls/NoApplicationProtocol(offered=$offered)"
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
            override val kind: FailureKind get() = FailureKind.notSecure

            override fun toString(): String = "Failure/Socket/Tls/CertificateHashPinning(failure=$failure)"
        }

        /**
         * The server's certificate is trusted otherwise, but none of the keys that count, [onThePath], is one of [pinned]: with
         * [CertificateCheck.Required][com.ditchoom.transport.tls.CertificateCheck.Required] those of the path that was checked, with
         * [PinnedKey][com.ditchoom.transport.tls.CertificateCheck.PinnedKey] that of the server's own certificate alone.
         */
        @Value
        class KeyNotPinned(
            val onThePath: List<KeyPin>,
            val pinned: Set<KeyPin>,
        ) : Tls {
            override val description: String
                get() = "The server's keys are ${onThePath.joinToString()}, and none of them is pinned: ${pinned.joinToString()}"
            override val kind: FailureKind get() = FailureKind.notSecure

            override fun toString(): String = "Failure/Socket/Tls/KeyNotPinned(onThePath=$onThePath, pinned=$pinned)"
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
            override val kind: FailureKind get() = FailureKind.notSecure

            override fun toString(): String = "Failure/Socket/Tls/ServerCertificateRejected(rejection=$rejection)"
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
            override val kind: FailureKind get() = FailureKind.notSecure

            override fun toString(): String = "Failure/Socket/Tls/ClientCertificateRejected(rejection=$rejection)"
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
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun toString(): String = "Failure/Socket/Tls/IdentityUnusable(fault=$fault)"
        }
    }

    /** A socket I/O error that fits no more specific area; the leaves are [IoFault]. */
    sealed interface Io : TransportFailure
}

private fun reasonSuffix(reason: String): String = if (reason.isEmpty()) "" else " (\"$reason\")"

/** What the platform said about a failure beyond its leaf: its own text or number, what it threw, or nothing. Diagnostic only; never branch on it. */
sealed interface PlatformDetail {
    /** The platform said nothing more. */
    data object None : PlatformDetail

    /** The platform's own words. */
    @Value
    class Text(
        val text: String,
    ) : PlatformDetail

    /** The number the platform gave: an errno, or an error of Network.framework. */
    @Value
    class Code(
        val code: PlatformCode,
    ) : PlatformDetail

    /** What the platform threw and this library does not classify: the exception has the words. */
    @Value
    class Thrown(
        val cause: Throwable,
    ) : PlatformDetail

    companion object {
        /** What a platform call's message says: its words, or nothing when it gave none. */
        fun of(message: String?): PlatformDetail = if (message == null) None else Text(message)
    }

    /** The platform's words, or [default] when it said nothing. */
    fun textOr(default: String): String =
        when (this) {
            None -> default
            is Text -> text
            is Code -> code.toString()
            is Thrown -> cause.toString()
        }

    /** A message tail: ` (text)`, or nothing. */
    fun suffix(): String = if (this is None) "" else " (${textOr("")})"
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

    /** The platform cannot serve TLS from a TCP server. */
    ServerTlsUnsupported("this platform cannot terminate TLS on a TCP server yet"),

    /** The system cannot use a PEM identity (an Apple system without `SecIdentityCreate`); use [TlsIdentity.pkcs12]. */
    PemUnsupportedOnPlatform("this platform cannot use a PEM identity; use TlsIdentity.pkcs12"),

    /** The platform cannot serve [ClientAuth.Optional] (Apple: Network.framework has no way to ask without requiring). */
    ClientAuthOptionalUnsupported("this platform cannot serve ClientAuth.Optional; use None or Required"),
}

/**
 * The one exception the transport throws, where a throw is forced: the throwing form of a verb, a misuse, a callback that threw,
 * an interop caller. It carries the [failure] and derives its message from it, so nothing is built on the throw path.
 * Match `exception.failure` for the leaf; `failureFacts()` gives the failure of any module's exception alike.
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
