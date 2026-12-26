package com.ditchoom.udp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

/**
 * An address literal needs no lookup, so resolving one stays on the caller's thread: a hop to `Dispatchers.IO` and back
 * per resolve is what a herd of QUIC connects (two resolves each) paid in IO worker wake-ups. A host name still resolves
 * off the caller's thread.
 *
 * The thread a lookup runs on is read inside the lookup itself. Counting the dispatches back to the caller instead
 * misses a hop whose result is ready before the caller has suspended: that return makes no dispatch.
 */
@OptIn(ExperimentalDatagramApi::class)
class LiteralResolveTests {
    /** The thread each of [hosts] is looked up on, resolved from a caller that runs on one thread of its own. */
    private fun lookupThreads(hosts: List<String>): Pair<Thread, List<Thread>> {
        val callerExecutor = Executors.newSingleThreadExecutor { Thread(it, "literal-resolve-caller") }
        try {
            return runBlocking {
                withContext(callerExecutor.asCoroutineDispatcher()) {
                    val seen = AtomicReference<Thread>()
                    val threads =
                        hosts.map { host ->
                            JvmSocketAddressResolver.resolveWith(host, 443) {
                                seen.set(Thread.currentThread())
                                InetAddress.getByName(it)
                            }
                            seen.get()
                        }
                    Thread.currentThread() to threads
                }
            }
        } finally {
            callerExecutor.shutdown()
        }
    }

    @Test
    fun anAddressLiteralIsLookedUpOnTheCallersThread() {
        val (caller, lookups) = lookupThreads(listOf("127.0.0.1", "0.0.0.0", "::1", "::", "fe80::1"))
        lookups.forEach { assertEquals(caller, it, "a literal's lookup left the caller's thread") }
    }

    @Test
    fun aHostNameIsLookedUpOffTheCallersThread() {
        val (caller, lookups) = lookupThreads(listOf("localhost"))
        lookups.forEach { assertNotEquals(caller, it, "a host name's lookup ran on the caller's thread") }
    }

    // RFC 1034 section 3.1: the dot that ends an absolute name reaches the system's resolver, which then tries no search domain.
    @Test
    fun aNameIsLookedUpAsItIsWritten() {
        val asked = ArrayList<String>()
        runBlocking {
            for (text in listOf("Example.test.", "example.test", "127.0.0.1")) {
                JvmSocketAddressResolver.resolve(Host(text), Port(443)) {
                    asked += it
                    InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                }
            }
        }
        assertEquals(listOf("example.test.", "example.test"), asked, "a literal is parsed, never looked up")
    }

    /** The JDK's own exception stays here: every dial of a name answers the leaf a TCP connect does. */
    @Test
    fun aNameTheResolverDoesNotKnowIsTheTypedFailure() {
        val name = Host("nosuch.test") as Host.Name
        val raised =
            assertFailsWith<TransportException> {
                runBlocking { JvmSocketAddressResolver.resolve(name, Port(443)) { throw UnknownHostException(it) } }
            }
        assertEquals<TransportFailure>(TransportFailure.UnknownHost.ResolveFailed(name, ResolveFailure.NotFound), raised.failure)
    }
}
