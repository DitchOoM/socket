package com.ditchoom.udp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * An address literal needs no lookup, so resolving one stays on the caller's thread: a hop to `Dispatchers.IO` and back
 * per resolve is what a herd of QUIC connects (two resolves each) paid in IO worker wake-ups. A host name is looked up
 * off the caller's thread, by the resolver every connect uses.
 */
@OptIn(ExperimentalDatagramApi::class)
class LiteralResolveTests {
    /** What a resolve of [host] returns to its caller at once: the address, or the mark that it waits for another thread. */
    private fun atOnce(host: String): Any? =
        suspend { JvmSocketAddressResolver.resolve(Host(host), Port(443)) }
            .startCoroutineUninterceptedOrReturn(Continuation(EmptyCoroutineContext) { })

    @Test
    fun anAddressLiteralIsResolvedWithoutLeavingTheCaller() {
        for (literal in listOf("127.0.0.1", "0.0.0.0", "::1", "::", "fe80::1")) assertIs<SocketAddress>(atOnce(literal), literal)
    }

    @Test
    fun aHostNameIsWaitedFor() {
        assertSame(COROUTINE_SUSPENDED, atOnce("a.name.invalid"))
    }
}
