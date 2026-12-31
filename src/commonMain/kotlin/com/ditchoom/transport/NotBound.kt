@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalOutcomeApi::class, ProtocolAuthor::class)

package com.ditchoom.transport

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.LocalPort
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Described
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown

/**
 * Why `bindTcp`, `bindQuic`, `bindUdp`, `bindUdpMulticast` and the binds of the protocols above them bound nothing: the port is in use, the
 * address is not this device's, the system does not allow it. Nothing is listening.
 *
 * Seven groups, final: [PortTaken], [NoSuchAddress], [NotAllowed], [NothingLeft], [BadSetup], [OwnerEnded] and [NotKnown]. The cases inside a
 * group may grow in a later version, so a `when` that lists cases must also name the group (or have an `else`), and the compiler asks for it.
 *
 * ```text
 * NotBound
 * +-- PortTaken      AddressInUse
 * +-- NoSuchAddress  NoAddress, ResolveFailed, AddressNotLocal, NoAllowedNetwork
 * +-- NotAllowed     SystemForbids, Intercepted
 * +-- NothingLeft    OutOfMemory, DescriptorsExhausted, NoLocalPort, NoSocket
 * +-- BadSetup       TlsSetup, OptionRefused, CallRejected, ChoosesNoNetwork
 * +-- OwnerEnded     ScopeEnded
 * \-- NotKnown       OwnCodeThrew, SystemSaid
 * ```
 *
 * Each case that knows where the bind was asked for says so in `at`.
 */
sealed interface NotBound : Failure {
    /** Another socket has the port. */
    sealed interface PortTaken : NotBound {
        /** The port is in use. */
        @Value
        class AddressInUse(
            val at: BindTo,
            val port: LocalPort,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : PortTaken,
            Described {
            override val kind: FailureKind get() = FailureKind.busy

            override fun describe(out: FactWriter) {
                out.at(at)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotBound/PortTaken/AddressInUse(at=$at, port=$port)"
        }

        private class NameTheGroup private constructor() : PortTaken {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedPortTaken"
        }
    }

    /** This device has no such address, or no allowed network has one. */
    sealed interface NoSuchAddress : NotBound {
        /** The name has no address. */
        @Value
        class NoAddress(
            val at: BindTo,
            val name: Host.Name,
        ) : NoSuchAddress,
            Described {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun describe(out: FactWriter) = out.at(at)

            override fun toString(): String = "Failure/NotBound/NoSuchAddress/NoAddress(at=$at)"
        }

        /** The lookup of the name failed for [why]. */
        @Value
        class ResolveFailed(
            val at: BindTo,
            val name: Host.Name,
            val why: ResolveFailure,
        ) : NoSuchAddress,
            Described {
            override val kind: FailureKind get() = why.kind

            override fun describe(out: FactWriter) = out.at(at)

            override fun toString(): String = "Failure/NotBound/NoSuchAddress/ResolveFailed(at=$at, why=$why)"
        }

        /** The address asked for is none of this device's. */
        @Value
        class AddressNotLocal(
            val at: BindTo,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NoSuchAddress,
            Described {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun describe(out: FactWriter) {
                out.at(at)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotBound/NoSuchAddress/AddressNotLocal(at=$at, platform=$platform)"
        }

        /** The config allows only some networks, and none of them has the address, for [why]. */
        @Value
        class NoAllowedNetwork(
            val at: BindTo,
            val networks: AllowedNetworks,
            val why: NetworkRefusal,
        ) : NoSuchAddress,
            Described {
            override val kind: FailureKind get() = why.kind

            override fun describe(out: FactWriter) {
                out.at(at)
                out.put("why", Shown(why.name))
            }

            override fun toString(): String = "Failure/NotBound/NoSuchAddress/NoAllowedNetwork(at=$at, why=$why)"
        }

        private class NameTheGroup private constructor() : NoSuchAddress {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNoSuchAddress"
        }
    }

    /** The system or an interceptor did not allow it. */
    sealed interface NotAllowed : NotBound {
        /** This app may not listen on the port: the system's policy, not the app's choice. */
        @Value
        class SystemForbids(
            val at: BindTo,
            val port: LocalPort,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NotAllowed,
            Described {
            override val kind: FailureKind get() = FailureKind.declined

            override fun describe(out: FactWriter) {
                out.at(at)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotBound/NotAllowed/SystemForbids(at=$at, port=$port)"
        }

        private class NameTheGroup private constructor() : NotAllowed {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNotAllowed"
        }
    }

    /** This device has run out of something the bind needs. */
    sealed interface NothingLeft : NotBound {
        /** No memory. */
        @Value
        class OutOfMemory(
            val at: BindTo,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NothingLeft,
            Described {
            override val kind: FailureKind get() = FailureKind.busy

            override fun describe(out: FactWriter) {
                out.at(at)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotBound/NothingLeft/OutOfMemory(at=$at, platform=$platform)"
        }

        /** No file descriptors left, as [exhaustion] says. */
        @Value
        class DescriptorsExhausted(
            val at: BindTo,
            val exhaustion: DescriptorExhaustion,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NothingLeft,
            Described {
            override val kind: FailureKind get() = FailureKind.busy

            override fun describe(out: FactWriter) {
                out.at(at)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotBound/NothingLeft/DescriptorsExhausted(at=$at, $exhaustion)"
        }

        /** No local port to bind to. */
        @Value
        class NoLocalPort(
            val at: BindTo,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NothingLeft,
            Described {
            override val kind: FailureKind get() = FailureKind.busy

            override fun describe(out: FactWriter) {
                out.at(at)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotBound/NothingLeft/NoLocalPort(at=$at, platform=$platform)"
        }

        /** The system made no socket. */
        @Value
        class NoSocket(
            val at: BindTo,
            val platform: PlatformDetail = PlatformDetail.None,
        ) : NothingLeft,
            Described {
            override val kind: FailureKind get() = FailureKind.busy

            override fun describe(out: FactWriter) {
                out.at(at)
                out.platform(platform)
            }

            override fun toString(): String = "Failure/NotBound/NothingLeft/NoSocket(at=$at, platform=$platform)"
        }

        private class NameTheGroup private constructor() : NothingLeft {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNothingLeft"
        }
    }

    /** An option, an identity or an address of the call cannot be used. */
    sealed interface BadSetup : NotBound {
        /** A step of the TLS setup failed, or the identity cannot be used: [fault] says which. */
        @Value
        class TlsSetup(
            val at: BindTo,
            val fault: TransportFailure.Tls,
        ) : BadSetup,
            Described {
            override val kind: FailureKind get() = fault.kind

            override fun describe(out: FactWriter) {
                out.at(at)
                out.put("fault", fault)
            }

            override fun toString(): String = "Failure/NotBound/BadSetup/TlsSetup(at=$at, $fault)"
        }

        /** The call was refused by the platform's engine, as [fault] says. */
        @Value
        class CallRejected(
            val at: BindTo,
            val fault: IoFault,
        ) : BadSetup,
            Described {
            override val kind: FailureKind get() = fault.kind

            override fun describe(out: FactWriter) {
                out.at(at)
                out.put("fault", fault)
            }

            override fun toString(): String = "Failure/NotBound/BadSetup/CallRejected(at=$at, $fault)"
        }

        /** The config's choice of networks leaves none for the wildcard address that was asked for. Bind the address of the interface you want. */
        @Value
        class ChoosesNoNetwork(
            val at: BindTo,
            val networks: AllowedNetworks,
        ) : BadSetup,
            Described {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun describe(out: FactWriter) = out.at(at)

            override fun toString(): String = "Failure/NotBound/BadSetup/ChoosesNoNetwork(at=$at)"
        }

        private class NameTheGroup private constructor() : BadSetup {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedBadSetup"
        }
    }

    /** The owner of the listener was ending or ended: nothing was bound. One case: [ScopeEnded]. */
    sealed interface OwnerEnded : NotBound

    /** Code threw, or the system said something that has no case here. */
    sealed interface NotKnown : NotBound {
        /** Something the system said that no other case names, as [said] with the [kind] of what it was. */
        @Value
        class SystemSaid(
            val at: BindTo,
            val said: PlatformDetail,
            override val kind: FailureKind,
        ) : NotKnown,
            Described {
            override fun describe(out: FactWriter) {
                out.at(at)
                out.platform(said)
            }

            override fun toString(): String = "Failure/NotBound/NotKnown/SystemSaid(at=$at, said=$said)"
        }

        private class NameTheGroup private constructor() : NotKnown {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNotKnown"
        }
    }
}

private fun FactWriter.at(at: BindTo) = put("at", Shown(at.toString()))
