package com.ditchoom.socket.udp

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test

/**
 * The buffer #328 capability contract on real native sockets (Linux io_uring / Apple NW + POSIX),
 * where the expected answer is now `false`: every one of those send paths copies a payload without
 * native memory (`BufferFactory.Default` on Linux) into a pooled native buffer, so a heap payload sends and
 * arrives. The assertion is shared
 * with the JVM and Node suites in [assertNativeMemoryRequirementMatchesSendPath].
 */
class NativeMemoryRequirementTests {
    @Test
    fun nativeMemoryRequirementMatchesSendPath() =
        runBlocking {
            withTimeout(20_000) { assertNativeMemoryRequirementMatchesSendPath() }
        }
}
