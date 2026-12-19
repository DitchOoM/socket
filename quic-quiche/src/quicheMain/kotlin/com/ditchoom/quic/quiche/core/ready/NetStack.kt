package com.ditchoom.quic.quiche.core.ready

import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.SelectedKeys
import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.core.edge.NativeLinks
import com.ditchoom.quic.quiche.core.edge.nativeLinks
import com.ditchoom.quic.quiche.core.time.WaitResolution

/**
 * A poller and the sockets it can watch are one choice, made once per process.
 *
 * [Native] is `qnet` in the native library that carries quiche: kqueue or epoll over sockets it opened itself, reached
 * through [NetShim] (FFM, JNI or cinterop). [Jdk] is NIO's selector and channels, for a platform where `qnet` has no
 * poller (Windows).
 */
internal sealed interface NetStack {
    class Native(
        val shim: NetShim,
        /** How finely the native poller's timed waits wake. */
        val waits: WaitResolution,
        /** The links this stack's sockets can be opened as, asked when a socket is opened; a stack that wraps the engine counts what it opens. */
        val links: () -> NativeLinks = ::nativeLinks,
    ) : NetStack

    class Jdk(
        val scan: SelectedKeys,
        /** How finely `Selector.select(timeout)` wakes on this runtime. */
        val waits: WaitResolution,
        /** Proof of a JDK: only the JVM can make one, so this stack does not exist on Kotlin/Native. */
        val runtime: JdkRuntime,
    ) : NetStack
}

/** A JDK to run NIO on: made only by the JVM. */
internal expect class JdkRuntime

/**
 * Makes the stack of this process, on the setup lane: the first make loads its native shim. The lane makes it once and
 * keeps it; a stack that cannot open a socket fails that connect, it never switches.
 */
internal expect fun SetupLaneProof.loadNetStack(): NetStack

/**
 * The stack a client's loops run on, given the process's [process] stack: the same unless the client's sockets need another
 * poller than the server's ([IoLane]). Made on the setup lane with the process's stack, and kept.
 */
internal expect fun SetupLaneProof.loadClientNetStack(process: NetStack): NetStack

/** The JDK stack's poller: NIO's selector. */
internal expect fun jdkPoller(stack: NetStack.Jdk): Poller

/** Where a server bound to a wildcard address sends each reply from, on a stack. */
internal sealed interface WildcardReplySource {
    /** From the address the client's datagram arrived on: qnet reads it with `IP_PKTINFO` / `IPV6_PKTINFO` and names it. */
    data object FromArrival : WildcardReplySource

    /**
     * From an address the kernel picks: `java.nio` neither reports a datagram's destination nor names a reply's source.
     * On a host with more than one address the pick can differ from the address the client sent to, and a client whose
     * socket is connected drops the reply.
     */
    data object KernelChooses : WildcardReplySource
}

internal val NetStack.wildcardReplySource: WildcardReplySource
    get() =
        when (this) {
            is NetStack.Native -> WildcardReplySource.FromArrival
            is NetStack.Jdk -> WildcardReplySource.KernelChooses
        }
