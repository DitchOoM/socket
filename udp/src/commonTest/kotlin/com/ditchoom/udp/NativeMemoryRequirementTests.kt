package com.ditchoom.udp

import com.ditchoom.io.datagram.Datagrams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/**
 * The buffer #328 capability contract on the real sockets of every platform, where the expected answer is
 * `false`: `DatagramChannel.send` takes a heap `ByteBuffer` quite happily and copies it internally.
 * The assertion is shared with the Node and native suites in
 * [assertNativeMemoryRequirementMatchesSendPath]; only the runner is per-platform.
 */
class NativeMemoryRequirementTests {
    @Test
    fun nativeMemoryRequirementMatchesSendPath() =
        runTest(timeout = 3.minutes) {
            withContext(Dispatchers.Default) {
                withTimeout(20_000) { assertNativeMemoryRequirementMatchesSendPath() }
            }
        }
}
