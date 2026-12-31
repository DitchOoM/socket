package com.ditchoom.tcp

import com.ditchoom.io.Deadline
import com.ditchoom.testkit.atDescriptorLimit
import com.ditchoom.transport.readCopyOrNull
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/** The shared proof ([aClientIsServedWhileSilentOnesHoldEveryPlace]) on both of this platform's engines. */
abstract class TlsServerPlacesContract internal constructor(
    private val engine: LinuxEngine,
) {
    private fun aClientIsServed(
        host: String,
        serve: suspend TcpConnection.() -> Unit = { echoUntilEnd() },
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        atDescriptorLimit(DESCRIPTORS_OF_A_FULL_SERVER) {
            aClientIsServedWhileSilentOnesHoldEveryPlace(host, HandshakesSeen.ByTheirLimits, serve) { engine.listener(it) }
        }
    }

    @Test
    fun aClientOfTheSameAddressIsServed() = aClientIsServed("127.0.0.1")

    @Test
    fun aClientOfAnotherAddressIsServed() = aClientIsServed("::1")

    /** The server stops when its handler has read the client's end and does no more: the order in which a busy machine once left the connection open. */
    @Test
    fun aServerStoppedWhileItsHandlerHoldsAClientThatLeftLeavesNoSocket() =
        aClientIsServed("::1") {
            writeAll(checkNotNull(readCopyOrNull(Deadline.Within(20.seconds))))
            withContext(NonCancellable) { assertNull(readCopyOrNull(Deadline.Within(20.seconds)), "the client left") }
            awaitCancellation()
        }
}

class EpollTlsServerPlacesTests : TlsServerPlacesContract(LinuxEngine.Epoll)

class RingTlsServerPlacesTests : TlsServerPlacesContract(LinuxEngine.Ring)
