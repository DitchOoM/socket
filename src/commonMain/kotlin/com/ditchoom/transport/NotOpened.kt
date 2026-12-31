@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalOutcomeApi::class, ProtocolAuthor::class)

package com.ditchoom.transport

import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.LocalStall
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.RefusedDial
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Described
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown
import com.ditchoom.transport.tls.ApplicationProtocol

/**
 * Why `connectTcp`, `connectQuic` and `connectHttp3` made no connection. Nothing was opened, nothing was sent that a peer could act on.
 *
 * Ten groups, from what a caller does about them: [NameNotFound], [NoNetwork], [NoAnswer], [TurnedAway], [NotSecure], [NotAllowed],
 * [NothingLeft], [BadSetup], [OwnerEnded] and [NotKnown]. The groups are final. The cases inside a group may grow in a later version, so a
 * `when` that lists cases must also name the group (or have an `else`), and the compiler asks for it. `openUdp` answers the seven groups of
 * [UdpNotOpened], which a datagram socket can have.
 *
 * ```text
 * NotOpened
 * +-- NameNotFound   NoAddress, ResolveFailed
 * +-- NoNetwork      NoAllowedNetwork, NetworkUnreachable, LinkLost, NetworkLost
 * +-- NoAnswer       HostUnreachable, Silent
 * +-- TurnedAway     PortClosed, Reset, HandshakeClosedByPeer, HandshakeClosedByPeerApplication, EarlyDataRefused, NoCommonProtocol, RefusedByPeer
 * +-- NotSecure      Untrusted, HandshakeFailed, NotTls, OwnCertificateRefused
 * +-- NotAllowed     SystemForbids, DialRefused, Intercepted
 * +-- NothingLeft    OutOfMemory, DescriptorsExhausted, NoLocalPort, NoSocket
 * +-- BadSetup       TlsSetup, OptionRefused, CallRejected, AddressInUse, AddressNotLocal
 * +-- OwnerEnded     ScopeEnded
 * \-- NotKnown       OwnCodeThrew, SystemSaid
 * ```
 *
 * Each case that knows where the call was going says so in `dialed`.
 */
sealed interface NotOpened : Failure {
    /** The name of the host has no address, or the lookup failed. */
    sealed interface NameNotFound : UdpNotOpened {
        /** The name has no address. */
        @Value
        class NoAddress(
            val dialed: Dialed,
            val name: Host.Name,
        ) : NameNotFound,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun describe(out: FactWriter) = out.dialed(dialed)

            override fun toString(): String = "Failure/NotOpened/NameNotFound/NoAddress(dialed=$dialed)"
        }

        /** The lookup of the name failed for [why]. */
        @Value
        class ResolveFailed(
            val dialed: Dialed,
            val name: Host.Name,
            val why: ResolveFailure,
        ) : NameNotFound,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = why.kind

            override fun describe(out: FactWriter) = out.dialed(dialed)

            override fun toString(): String = "Failure/NotOpened/NameNotFound/ResolveFailed(dialed=$dialed, why=$why)"
        }

        private class NameTheGroup private constructor() : NameNotFound {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNameNotFound"
        }
    }

    /** This device has no network that leads to the peer. */
    sealed interface NoNetwork : UdpNotOpened {
        /** The config allows only some networks (`withNetworks`), and none of them is there, for [why]. */
        @Value
        class NoAllowedNetwork(
            val dialed: Dialed,
            val why: NetworkRefusal,
        ) : NoNetwork,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = why.kind

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.put("why", Shown(why.name))
            }

            override fun toString(): String = "Failure/NotOpened/NoNetwork/NoAllowedNetwork(dialed=$dialed, why=$why)"
        }

        /** This device has no network that leads anywhere. */
        @Value
        class NetworkUnreachable(
            val dialed: Dialed,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NoNetwork,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.offline

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotOpened/NoNetwork/NetworkUnreachable(dialed=$dialed, platform=$platform)"
        }

        /** The system destroyed the socket while it was still connecting, for [why]. */
        @Value
        class LinkLost(
            val dialed: Dialed,
            val why: LossKind,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NoNetwork,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotOpened/NoNetwork/LinkLost(dialed=$dialed, why=$why, platform=$platform)"
        }

        /** The network the connection was put on was lost while it was being made. */
        @Value
        class NetworkLost(
            val dialed: Dialed,
            val network: ConnectionNetwork,
            val why: NetworkEnd,
        ) : NoNetwork,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun describe(out: FactWriter) = out.dialed(dialed)

            override fun toString(): String = "Failure/NotOpened/NoNetwork/NetworkLost(dialed=$dialed, network=$network, why=$why)"
        }

        private class NameTheGroup private constructor() : NoNetwork {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNoNetwork"
        }
    }

    /** The peer, or the way to it, did not answer. */
    sealed interface NoAnswer : NotOpened {
        /** The way to the host is gone, while the device has a network. */
        @Value
        class HostUnreachable(
            val dialed: Dialed,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NoAnswer,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotOpened/NoAnswer/HostUnreachable(dialed=$dialed, platform=$platform)"
        }

        /** Nothing came back in [phase], after [waited]. */
        @Value
        class Silent(
            val dialed: Dialed,
            val phase: SilentPhase,
            val waited: Waited,
            val localStall: LocalStall,
        ) : NoAnswer,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.put("phase", Shown(phase.name))
            }

            override fun toString(): String = "Failure/NotOpened/NoAnswer/Silent(dialed=$dialed, phase=$phase, waited=$waited)"
        }

        private class NameTheGroup private constructor() : NoAnswer {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNoAnswer"
        }
    }

    /** The peer answered, and said no. */
    sealed interface TurnedAway : NotOpened {
        /** Nobody listens at the port (the system's refusal, or an ICMP port unreachable). */
        @Value
        class PortClosed(
            val dialed: Dialed,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : TurnedAway,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotOpened/TurnedAway/PortClosed(dialed=$dialed, platform=$platform)"
        }

        /** The peer reset the connection while it was being made. */
        @Value
        class Reset(
            val dialed: Dialed,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : TurnedAway,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotOpened/TurnedAway/Reset(dialed=$dialed, platform=$platform)"
        }

        /** The peer closed the handshake with QUIC transport error [code] (RFC 9000 section 20.1) and said [reason]. */
        @Value
        class HandshakeClosedByPeer(
            val dialed: Dialed,
            val code: Long,
            val reason: String,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : TurnedAway,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = quicTransportErrorKind(code)

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.put("code", code)
            }

            override fun toString(): String =
                "Failure/NotOpened/TurnedAway/HandshakeClosedByPeer(dialed=$dialed, code=$code, reason=$reason)"
        }

        /** The peer closed the handshake with an application error [code] of its own protocol, and said [reason]. */
        @Value
        class HandshakeClosedByPeerApplication(
            val dialed: Dialed,
            val code: Long,
            val reason: String,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : TurnedAway,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.put("code", code)
            }

            override fun toString(): String =
                "Failure/NotOpened/TurnedAway/HandshakeClosedByPeerApplication(dialed=$dialed, code=$code, reason=$reason)"
        }

        /**
         * The server rejected the client's 0-RTT and changed what the early bytes relied on; nothing written early reached it. [why] is QUIC's
         * own account of it (the module that has it names it; this type lies below QUIC).
         */
        @Value
        class EarlyDataRefused(
            val dialed: Dialed,
            val why: Failure,
        ) : TurnedAway,
            Described {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun describe(out: FactWriter) = out.dialed(dialed)

            override fun toString(): String = "Failure/NotOpened/TurnedAway/EarlyDataRefused(dialed=$dialed, $why)"
        }

        /** The peer ended the TLS handshake with an alert, as [fault] says. */
        @Value
        class RefusedByPeer(
            val dialed: Dialed,
            val fault: TlsFault,
        ) : TurnedAway,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = fault.kind

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.put("fault", fault)
            }

            override fun toString(): String = "Failure/NotOpened/TurnedAway/RefusedByPeer(dialed=$dialed, $fault)"
        }

        private class NameTheGroup private constructor() : TurnedAway {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedTurnedAway"
        }
    }

    /** The connection would not be safe: a certificate, a handshake that failed, a peer that does not speak TLS. */
    sealed interface NotSecure : NotOpened {
        /** The TLS handshake failed in the TLS stack, as [fault] says. */
        @Value
        class HandshakeFailed(
            val dialed: Dialed,
            val fault: TlsFault,
        ) : NotSecure,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = fault.kind

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.put("fault", fault)
            }

            override fun toString(): String = "Failure/NotOpened/NotSecure/HandshakeFailed(dialed=$dialed, $fault)"
        }

        /** What answered does not speak TLS, as [fault] says. */
        @Value
        class NotTls(
            val dialed: Dialed,
            val fault: TlsFault,
        ) : NotSecure,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = fault.kind

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.put("fault", fault)
            }

            override fun toString(): String = "Failure/NotOpened/NotSecure/NotTls(dialed=$dialed, $fault)"
        }

        /** The peer refused our own certificate, as [fault] says. */
        @Value
        class OwnCertificateRefused(
            val dialed: Dialed,
            val fault: TlsFault,
        ) : NotSecure,
            Described {
            override val kind: FailureKind get() = fault.kind

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.put("fault", fault)
            }

            override fun toString(): String = "Failure/NotOpened/NotSecure/OwnCertificateRefused(dialed=$dialed, $fault)"
        }

        private class NameTheGroup private constructor() : NotSecure {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNotSecure"
        }
    }

    /** The call, the system or an interceptor did not allow it. */
    sealed interface NotAllowed : UdpNotOpened {
        /** The system refuses the app: a permission it lacks, or a policy of this host. [access] says which. */
        @Value
        class SystemForbids(
            val dialed: Dialed,
            val access: NetworkAccess,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NotAllowed,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.needsUser(access.action)

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotOpened/NotAllowed/SystemForbids(dialed=$dialed, access=$access)"
        }

        /** The config's own dial check refused every address of [dialed], for [why]. */
        @Value
        class DialRefused(
            val dialed: Dialed.Endpoint,
            val why: DialRefusal,
        ) : NotAllowed,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = why.kind

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.put("why", why)
            }

            override fun toString(): String = "Failure/NotOpened/NotAllowed/DialRefused(dialed=$dialed, why=$why)"
        }

        private class NameTheGroup private constructor() : NotAllowed {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNotAllowed"
        }
    }

    /** This device has run out of something the open needs. */
    sealed interface NothingLeft : UdpNotOpened {
        /** No memory. */
        @Value
        class OutOfMemory(
            val dialed: Dialed,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NothingLeft,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.busy

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotOpened/NothingLeft/OutOfMemory(dialed=$dialed, platform=$platform)"
        }

        /** No file descriptors left, as [exhaustion] says. */
        @Value
        class DescriptorsExhausted(
            val dialed: Dialed,
            val exhaustion: DescriptorExhaustion,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NothingLeft,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.busy

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotOpened/NothingLeft/DescriptorsExhausted(dialed=$dialed, $exhaustion)"
        }

        /** No local port to bind the socket to. */
        @Value
        class NoLocalPort(
            val dialed: Dialed,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NothingLeft,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.busy

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotOpened/NothingLeft/NoLocalPort(dialed=$dialed, platform=$platform)"
        }

        /** The system made no socket. */
        @Value
        class NoSocket(
            val dialed: Dialed,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NothingLeft,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.busy

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotOpened/NothingLeft/NoSocket(dialed=$dialed, platform=$platform)"
        }

        private class NameTheGroup private constructor() : NothingLeft {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNothingLeft"
        }
    }

    /** An option, an identity or an address of the call cannot be used. Nothing was sent. */
    sealed interface BadSetup : UdpNotOpened {
        /** A step of the TLS setup failed, or the identity cannot be used: [fault] says which. */
        @Value
        class TlsSetup(
            val dialed: Dialed,
            val fault: TransportFailure.Tls,
        ) : BadSetup,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = fault.kind

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.put("fault", fault)
            }

            override fun toString(): String = "Failure/NotOpened/BadSetup/TlsSetup(dialed=$dialed, $fault)"
        }

        /** The call was refused by the platform's engine, as [fault] says. */
        @Value
        class CallRejected(
            val dialed: Dialed,
            val fault: IoFault,
        ) : BadSetup,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = fault.kind

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.put("fault", fault)
            }

            override fun toString(): String = "Failure/NotOpened/BadSetup/CallRejected(dialed=$dialed, $fault)"
        }

        /** The own port that was chosen is in use. */
        @Value
        class AddressInUse(
            val dialed: Dialed,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : BadSetup,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.busy

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotOpened/BadSetup/AddressInUse(dialed=$dialed, platform=$platform)"
        }

        /** The own address that was chosen is none of this device's. */
        @Value
        class AddressNotLocal(
            val dialed: Dialed,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : BadSetup,
            RefusedDial,
            Described {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotOpened/BadSetup/AddressNotLocal(dialed=$dialed, platform=$platform)"
        }

        private class NameTheGroup private constructor() : BadSetup {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedBadSetup"
        }
    }

    /** The owner of the connection was ending or ended: nothing was dialled. One case: [ScopeEnded]. */
    sealed interface OwnerEnded : UdpNotOpened

    /** Code threw, or the system said something that has no case here. */
    sealed interface NotKnown : UdpNotOpened {
        /** Something the system said that no other case names, as [said] with the [kind] of what it was. */
        @Value
        class SystemSaid(
            val dialed: Dialed,
            val said: PlatformDetail,
            override val kind: FailureKind,
        ) : NotKnown,
            RefusedDial,
            Described {
            override fun describe(out: FactWriter) {
                out.dialed(dialed)
                out.platform(said)
            }

            override fun toString(): String = "Failure/NotOpened/NotKnown/SystemSaid(dialed=$dialed, said=$said)"
        }

        private class NameTheGroup private constructor() : NotKnown {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNotKnown"
        }
    }
}

/**
 * Why `openUdp` and the lookup of a datagram peer made nothing: [NotOpened] without the groups that need a peer to answer ([NotOpened.NoAnswer],
 * [NotOpened.TurnedAway] and [NotOpened.NotSecure]).
 */
sealed interface UdpNotOpened : NotOpened

/** Where in an open the peer was silent. */
enum class SilentPhase {
    /** The connect of the transport. */
    Connect,

    /** The check of the peer's address that comes before a handshake (QUIC). */
    CheckingAddress,

    /** The TLS or QUIC handshake. */
    Handshake,
}

/** The code of the app or of ours that an open runs threw [cause]: the open ended, and the throw was made an answer. */
@Value
class OwnCodeThrew(
    val cause: Throwable,
) : NotOpened.NotKnown,
    NotBound.NotKnown {
    override val kind: FailureKind get() = FailureKind.unexpected

    override fun toString(): String = "Failure/NotOpened/NotKnown/OwnCodeThrew(${cause::class.simpleName})"
}

/** An interceptor of the app stopped the call with [why]; its kind is the kind of [why]. */
@Value
class Intercepted(
    val why: Failure,
) : NotOpened.NotAllowed,
    NotBound.NotAllowed {
    override val kind: FailureKind get() = why.kind

    override fun toString(): String = "Failure/NotOpened/NotAllowed/Intercepted($why)"
}

/**
 * A QUIC option, identity or capture memory cannot be used, as [why] says (the module that knows names it; these types lie below QUIC).
 * Nothing was sent.
 */
@Value
class OptionRefused(
    val why: Failure,
) : NotOpened.BadSetup,
    NotBound.BadSetup {
    override val kind: FailureKind get() = why.kind

    override fun toString(): String = "Failure/NotOpened/BadSetup/OptionRefused($why)"
}

/**
 * The server answered that it accepts none of the application protocols [offered] (RFC 7301 section 3.2). [offered] is never empty: a server
 * that settles on a protocol that was not offered, or that is not known, broke the protocol, and that is [NotOpened.NotSecure.HandshakeFailed].
 */
@Value
class NoCommonProtocol
    @InternalSocketApi
    constructor(
        val offered: List<ApplicationProtocol>,
    ) : NotOpened.TurnedAway,
        RefusedDial {
        override val kind: FailureKind get() = FailureKind.declined

        override fun toString(): String = "Failure/Socket/NoCommonProtocol(offered=$offered)"
    }

private fun FactWriter.dialed(dialed: Dialed) = put("dialed", Shown(dialed.toString()))
