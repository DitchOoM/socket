package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.core.ready.IoLane
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.ready.clientIoOfThisProcess
import com.ditchoom.quic.quiche.core.ready.serverIoOfThisProcess
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import org.junit.Assume.assumeTrue
import org.junit.AssumptionViolatedException
import kotlin.reflect.KClass

/** Skips the calling test where this runtime has no `qnet` binding to call: Windows runs the JDK stack. */
internal fun assumeNativeStack() {
    assumeTrue(NO_QNET, testNetStack is NetStack.Native)
}

/**
 * Skips the calling test where a client's first socket is a link of an engine (the link lane): a test that counts or impairs the calls of
 * the shim sees only the core's own sockets, which a linked client does not open.
 */
internal fun assumeCoreOwnsClientSocket() {
    assumeNativeStack()
    assumeTrue("a linked client's socket is the engine's, not the shim's", clientIoOfThisProcess() != IoLane.Link)
}

/**
 * Skips the calling test where a server's socket is a link of an engine (the link lane): a test that counts or impairs the calls of the
 * shim sees only the core's own sockets, which a linked server does not open.
 */
internal fun assumeCoreOwnsServerSocket() {
    assumeNativeStack()
    assumeTrue("a linked server's socket is the engine's, not the shim's", serverIoOfThisProcess() != IoLane.Link)
}

/**
 * This process's `qnet` binding, taken from the stack the setup lane made: a test reaches `qnet` only through
 * [NetStack.Native]. On the JDK stack (Windows) the calling test is skipped, with the marker the CI inventory counts.
 */
internal fun nativeShim(site: KClass<*>): NetShim =
    when (val stack = testNetStack) {
        is NetStack.Native -> stack.shim
        is NetStack.Jdk -> {
            recordSkip(site, SkipReason.HostBehaviourDiffers(NO_QNET), SkipGate.HostCannotProvideIt("qnet's sockets and poller"))
            throw AssumptionViolatedException(NO_QNET)
        }
    }

private const val NO_QNET = "qnet has no Windows build (udp-natives/src/qnet/qnet.c is #ifndef _WIN32), so Windows runs the JDK stack"
