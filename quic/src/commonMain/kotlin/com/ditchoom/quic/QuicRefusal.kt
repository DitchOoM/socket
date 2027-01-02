package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.network.StandbyLink
import com.ditchoom.outcome.Value
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ClientAuth
import kotlin.time.Duration

/**
 * Why a connect or a serve was refused before its first handshake: what it asked for cannot be done here, so it fails
 * with the reason instead of running without it. Named subject first: an [Option] out of range, what this [Platform]
 * lacks, a recording's [CaptureMemory] that could not be made, or a resource already [InUse].
 */
sealed interface QuicRefusal {
    /** An option's value can never work. */
    sealed interface Option : QuicRefusal {
        /**
         * A connect's [QuicOptions.applicationProtocols] is empty: a handshake that offers no protocol cannot complete. [connectQuic]
         * sets it from its [Alpn]; an engine connect with options that never went through one is refused here.
         */
        data object NoApplicationProtocol : Option

        /** [QuicOptions.maxUdpPayloadSize] out of range. */
        sealed interface MaxUdpPayload : Option {
            /**
             * [requested], below the [smallest] payload every QUIC path carries (RFC 9000): the peer would be told this
             * endpoint accepts packets too small to hold a handshake.
             */
            @Value
            class TooSmall(
                val requested: ByteCount,
                val smallest: ByteCount,
            ) : MaxUdpPayload

            /**
             * [requested], above the [largest] payload this stack receives: the peer would be told packets that big are
             * accepted, and they would arrive truncated.
             */
            @Value
            class TooLarge(
                val requested: ByteCount,
                val largest: ByteCount,
            ) : MaxUdpPayload
        }

        /** A certificate check that is not made. */
        sealed interface Trust : Option {
            /** The engine's TLS cannot read one of the authorities that were named, though it was one when the roots were made. */
            data object RootsNotRead : Trust
        }

        /** A client certificate setting the QUIC engine cannot honour. */
        sealed interface ClientAuth : Option {
            /**
             * [com.ditchoom.transport.tls.ClientAuth.Required]: the engine cannot refuse a client that sends no certificate. Ask with
             * [com.ditchoom.transport.tls.ClientAuth.Optional] and read [QuicHandshakeFacts.peerLeaf].
             */
            data object RequiredNotEnforced : ClientAuth

            /**
             * A client's certificate is checked against authorities that the server named, never against [com.ditchoom.transport.tls.TrustedRoots.System]
             * alone. [com.ditchoom.transport.tls.TrustedRoots.SystemAnd] is honoured on every platform: where the system hands out its roots,
             * the handshake checks the chain against them; where it only judges a chain (Apple, Android), it is judged after the handshake and
             * the application has the connection once it was.
             */
            data object SystemTrustNotUsed : ClientAuth

            /** A client shows its certificate only where every part of its check of the server is made before: here a verifier, a hash or the system decides later. */
            data object ServerVerificationRequired : ClientAuth

            /**
             * A client presenting an identity, or a server requiring one or judging its clients' chains after the handshake, needs a fresh handshake
             * without early data and without ticket keys shared between servers.
             */
            data object FreshHandshakeRequired : ClientAuth
        }

        /** [QuicOptions.keepAlive] and [QuicOptions.idleTimeout] that cannot work together. */
        sealed interface KeepAlive : Option {
            /**
             * A keepalive [interval] no shorter than the [idleTimeout] it is meant to beat: the connection idles out before
             * its first PING (RFC 9000 §10.1.2).
             */
            @Value
            class NotBelowIdleTimeout(
                val interval: Duration,
                val idleTimeout: Duration,
            ) : KeepAlive
        }

        /** A [com.ditchoom.quic.DatagramMaxAge.Within] out of range. */
        sealed interface DatagramMaxAge : Option {
            /** [age] is not positive: every datagram would be dropped. */
            @Value
            class NotPositive(
                val age: Duration,
            ) : DatagramMaxAge
        }

        /** A [DatagramOptions.sendQueueLen] out of range. */
        sealed interface DatagramSendQueue : Option {
            /**
             * [sendQueueLen], below the [minimum] a send queue holds: one datagram handed to the QUIC stack, one waiting
             * for it, and one in the queue a send copies into.
             */
            @Value
            class TooShort(
                val sendQueueLen: Int,
                val minimum: Int,
            ) : DatagramSendQueue
        }

        /** A [QuicResumption.ResumeWithEarlyData] connect the options cannot carry. */
        sealed interface EarlyData : Option {
            /**
             * The connect offers exactly [sessionProtocol], the protocol its ticket's session speaks, and [offered] — its
             * [QuicOptions.applicationProtocols] — does not list it: the connection would speak a protocol the caller did not
             * ask for.
             */
            @Value
            class ProtocolNotOffered(
                val sessionProtocol: ApplicationProtocol,
                val offered: List<ApplicationProtocol>,
            ) : EarlyData
        }
    }

    /** This platform cannot do what was asked. */
    sealed interface Platform : QuicRefusal {
        /** This target has no QUIC, or it is a JVM on a host no QUIC library is built for. */
        data object NoQuic : Platform

        /**
         * The link the caller gave is waited on in a way the loop cannot serve: QUIC runs over a link whose waits call the loop
         * ([com.ditchoom.io.datagram.LinkWaits.Callbacks]); a link that waits on a descriptor or a channel of its own is one of ours.
         */
        data object LinkWaitNotServed : Platform

        /**
         * The QUIC library of this JVM's host is not on the classpath. Add [artifact] of group `com.ditchoom` to the
         * runtime classpath, at the version of `quic`; or `quic-quiche-natives-all`, which brings every host's.
         * Only a desktop or server JVM: every other target carries its library.
         */
        sealed class NativesMissing(
            val artifact: String,
        ) : Platform {
            data object LinuxX64 : NativesMissing("quic-quiche-natives-linux-x64")

            data object LinuxArm64 : NativesMissing("quic-quiche-natives-linux-arm64")

            data object MacosX64 : NativesMissing("quic-quiche-natives-macos-x64")

            data object MacosArm64 : NativesMissing("quic-quiche-natives-macos-arm64")

            data object WindowsX64 : NativesMissing("quic-quiche-natives-windows-x64")

            final override fun toString(): String = "NativesMissing(add com.ditchoom:$artifact to the runtime classpath)"
        }

        /**
         * The JNI binding of a JDK before 21 reads a direct buffer's address through `java.nio`, which the JVM keeps closed until
         * it is told otherwise: add [flag] to the JVM arguments. A JDK 21 or later binds through FFM and never needs it.
         */
        @Value
        class NativeAccessClosed(
            val flag: String,
        ) : Platform

        /**
         * A client checks its server against the system's roots ([com.ditchoom.transport.tls.TrustedRoots.System]) and this host has none: no
         * place of [searched] exists, can be read and holds a certificate. Install the host's CA certificates, or name the roots
         * ([com.ditchoom.transport.tls.CertificateCheck.Required.withRoots]).
         */
        @Value
        class NoSystemRoots(
            val searched: List<String>,
        ) : Platform

        /** [StandbyLink.KeepReady]: no standby link can be held here; use [StandbyLink.OnDemand]. */
        data object StandbyLinkNotHeld : Platform
    }

    /**
     * The certificate chain and private key supplied to a bind or a connect cannot be used, for [fault].
     * Reported while loading the identity, before sending a handshake.
     */
    @Value
    class Identity(
        val fault: TlsIdentityFault,
    ) : QuicRefusal

    /**
     * The memory of the connect's or serve's [com.ditchoom.quic.trace.QuicTraceCapture] could not be made: its
     * [com.ditchoom.quic.trace.RecordingWrites.Gathered.bufferFactory] was asked for [memory], and [why] says what came of it.
     */
    @Value
    class CaptureMemory(
        val memory: ByteCount,
        val why: Why,
    ) : QuicRefusal {
        /** Why there is no memory. */
        sealed interface Why {
            /** The factory, or the buffer it made, threw [cause], which is the [QuicRefusedException]'s cause too. */
            @Value
            class FactoryThrew(
                val cause: Throwable,
            ) : Why

            /** The factory answered with memory that has no address: use one that makes native memory, as `BufferPool.io` does. */
            data object NotNative : Why
        }
    }

    /** What the connect or serve needs is already taken. */
    sealed interface InUse : QuicRefusal {
        /**
         * The datagram channel lent to this connect or serve already carries a QUIC connection or listener: a channel
         * carries one QUIC role at a time, and is free again once that one has ended and let go of it.
         */
        data object Channel : InUse
    }
}

/** A connect or a serve refused for [refusal] before its first handshake. Its cause is what the refusal says was thrown. */
@InternalQuicApi
class QuicRefusedException(
    val refusal: QuicRefusal,
) : UnsupportedOperationException(
        refusal.toString(),
        when (refusal) {
            is QuicRefusal.CaptureMemory ->
                when (val why = refusal.why) {
                    is QuicRefusal.CaptureMemory.Why.FactoryThrew -> why.cause
                    QuicRefusal.CaptureMemory.Why.NotNative -> null
                }
            is QuicRefusal.Option, is QuicRefusal.Platform, is QuicRefusal.Identity, is QuicRefusal.InUse -> null
        },
    )
