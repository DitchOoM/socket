@file:OptIn(com.ditchoom.tcp.natives.InternalTcpNatApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.tcp.natives.TcpNatHost
import org.junit.Assume.assumeTrue

/** Whether the loader's host table (the one [com.ditchoom.tcp.natives.TcpNatLibrary] reads) has a library for this JVM's host. */
// swallowed-cause-ok: the failure is the answer: no native library is built for this host
internal fun builtForThisHost(): Boolean = runCatching { TcpNatHost.ofThisJvm() }.isSuccess

/**
 * Kernel tests that need tcpnat run where it is built. Any other host is covered by
 * `UnsentLimitSocketTest.aHostTheLibraryIsNotBuiltForAnswersWithTheTypedReasons`, which asserts the typed answer.
 */
internal fun assumeNativesBuiltForThisHost() = assumeTrue("tcpnat is not built for this host", builtForThisHost())
