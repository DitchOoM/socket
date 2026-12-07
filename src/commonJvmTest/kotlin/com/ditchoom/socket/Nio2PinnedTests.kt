package com.ditchoom.socket

import com.ditchoom.socket.harness.ReadTimeoutContractTests
import com.ditchoom.socket.harness.WriteTimeoutContractTests
import com.ditchoom.socket.nio.seat.JvmTcpTransport
import com.ditchoom.socket.nio.seat.jvmTcpTransport
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * Pins NIO2 for each test of a subclass. The owned loop is the default on Linux and macOS, so without these the NIO2
 * fallback would run in no JVM lane there; on Android and Windows NIO2 is already the default and they repeat it.
 */
abstract class Nio2Pinned {
    private var saved = SavedTransportChoice()

    @BeforeTest
    fun pinNio2() {
        saved = SavedTransportChoice()
        jvmTcpTransport = JvmTcpTransport.Nio2
    }

    @AfterTest
    fun restoreTransport() = saved.restore()
}

/** [SimpleSocketTests] over NIO2. */
class Nio2SimpleSocketTests : Nio2Pinned() {
    @Test
    fun connectTimeoutWorks() = SimpleSocketTests().connectTimeoutWorks()

    @Test
    fun invalidHost() = SimpleSocketTests().invalidHost()

    @Test
    fun closeWorks() = SimpleSocketTests().closeWorks()

    @Test
    fun manyClientsConnectingToOneServer() = SimpleSocketTests().manyClientsConnectingToOneServer()

    @Test
    fun serverEcho() = SimpleSocketTests().serverEcho()

    @Test
    fun clientEcho() = SimpleSocketTests().clientEcho()

    @Test
    fun suspendingInputStream() = SimpleSocketTests().suspendingInputStream()
}

/** [ClientCancellationTests] over NIO2: a cancelled read or write must leave the channel usable and its buffer free. */
class Nio2ClientCancellationTests : Nio2Pinned() {
    @Test
    fun cancelReadCompletesQuickly() = ClientCancellationTests().cancelReadCompletesQuickly()

    @Test
    fun cancelWriteCompletesQuickly() = ClientCancellationTests().cancelWriteCompletesQuickly()

    @Test
    fun cancelledReadBufferIsSafeToFree() = ClientCancellationTests().cancelledReadBufferIsSafeToFree()

    @Test
    fun multipleCancellationsDontCrash() = ClientCancellationTests().multipleCancellationsDontCrash()
}

/** The [ReadTimeoutContractTests] matrix over NIO2. */
class Nio2ReadTimeoutContractTests : Nio2Pinned() {
    @Test
    fun boundedReadOfSilentPeerTimesOut() = ReadTimeoutContractTests().boundedReadOfSilentPeerTimesOut()

    @Test
    fun readTimeoutThrowsSocketTimeoutException() = ReadTimeoutContractTests().readTimeoutThrowsSocketTimeoutException()

    @Test
    fun connectionSurvivesReadTimeoutForReading() = ReadTimeoutContractTests().connectionSurvivesReadTimeoutForReading()

    @Test
    fun untilClosedReadOfSilentPeerDoesNotTimeOut() = ReadTimeoutContractTests().untilClosedReadOfSilentPeerDoesNotTimeOut()

    @Test
    fun connectionSurvivesReadTimeoutForWriting() = ReadTimeoutContractTests().connectionSurvivesReadTimeoutForWriting()

    @Test
    fun enclosingDeadlineDuringBoundedReadIsTheCallersCancellation() =
        ReadTimeoutContractTests().enclosingDeadlineDuringBoundedReadIsTheCallersCancellation()
}

/** The [WriteTimeoutContractTests] matrix over NIO2. */
class Nio2WriteTimeoutContractTests : Nio2Pinned() {
    @Test
    fun untilClosedWriteToNonDrainingPeerSuspends() = WriteTimeoutContractTests().untilClosedWriteToNonDrainingPeerSuspends()

    @Test
    fun boundedWriteToNonDrainingPeerTimesOut() = WriteTimeoutContractTests().boundedWriteToNonDrainingPeerTimesOut()

    @Test
    fun boundedWriteTimeoutThrowsSocketTimeoutException() = WriteTimeoutContractTests().boundedWriteTimeoutThrowsSocketTimeoutException()

    @Test
    fun boundedWriteTimeoutClosesConnection() = WriteTimeoutContractTests().boundedWriteTimeoutClosesConnection()

    @Test
    fun enclosingDeadlineDuringBoundedWriteIsTheCallersCancellation() =
        WriteTimeoutContractTests().enclosingDeadlineDuringBoundedWriteIsTheCallersCancellation()
}
