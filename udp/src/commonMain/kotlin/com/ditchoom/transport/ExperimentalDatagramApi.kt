package com.ditchoom.transport

import com.ditchoom.udp.Datagram
import com.ditchoom.udp.DatagramChannel
import com.ditchoom.udp.DatagramSink
import com.ditchoom.udp.DatagramSource

/**
 * Marks the datagram trichotomy ([SocketAddress] / [Datagram] / [DatagramSource] / [DatagramSink] /
 * [DatagramChannel] and their value types) as **experimental and opt-in**.
 *
 * The datagram surface is the unreliable, pre-framed, addressed counterpart of a byte stream. It is *incubating*: changing
 * an opt-in-experimental API is not a semver-major break. The marker is dropped once conformance is green across every
 * witness (quiche, ICE, SFU/TURN, mDNS, DNS/STUN) and platform.
 *
 * Opt in with `@OptIn(ExperimentalDatagramApi::class)` at the call site, or propagate by annotating
 * your own declaration `@ExperimentalDatagramApi`.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.WARNING,
    message =
        "The datagram trichotomy is experimental and may change until conformance is proven " +
            "across all witnesses and platforms. Opt in with @OptIn(ExperimentalDatagramApi::class).",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
annotation class ExperimentalDatagramApi
