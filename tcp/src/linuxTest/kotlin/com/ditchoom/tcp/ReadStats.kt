package com.ditchoom.tcp

import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.testkit.TestStartMarker
import com.ditchoom.tcp.harness.HarnessConfig
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toLong
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.posix.IPPROTO_TCP
import platform.posix.getsockopt
import platform.posix.ioctl
import platform.posix.socklen_tVar
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

actual typealias TestRunResult = Unit

internal actual fun runTestNoTimeSkipping(
    count: Int,
    timeout: Duration,
    block: suspend CoroutineScope.() -> Unit,
): TestRunResult =
    // Made before the coroutine starts: inside it, the frames name the machinery and not the test that called.
    Throwable().let { site ->
        runBlocking { runNoTimeSkipping(site, count, timeout, block) }
    }

private suspend fun runNoTimeSkipping(
    site: Throwable,
    count: Int,
    timeout: Duration,
    block: suspend CoroutineScope.() -> Unit,
) {
    run {
        FailureDetail.clear()
        withTimeout(timeout) { assertNoSocketsOfEarlierTests() }
        TestStartMarker.record(site)
        val socketsBefore = IoUringManager.activeSockets
        try {
            withTimeout(timeout) {
                withContext(Dispatchers.Default.limitedParallelism(count)) {
                    block()
                }
                // Every close this test began ends before it does: told by the library, not waited for by the clock.
                IoUringManager.awaitClosesEnded()
            }
        } catch (e: UnsupportedOperationException) {
            if (networkCapabilities().transports.contains(TransportKind.TCP)) throw e
        } catch (t: Throwable) {
            // Every socket on this target rides the one process-wide io_uring ring, so a test that
            // times out or fails here may be reporting the ring's state, not its own logic: #561's
            // `partialReadHandling` 10 s timeout preceded an `io_uring_setup` ENOMEM in the next test,
            // and nothing said whether the two were one starvation or a coincidence. The manager's
            // ledger (rings alive, poller state) and the host's (kernel, memlock, memory, fds) at the
            // moment of failure is what answers that, and it is only readable from inside the
            // process while the process is still alive. Folded into the message — the job log shows
            // the exception, not stdout. The original stays as the cause.
            val filed = NativeFailureFile.write(site, t)
            // A failed body skips its own cleanup's tail, so the sockets it still holds are this test's: told here, once, and
            // taken as the baseline of the next test, which then fails for its own reasons only.
            val left =
                try {
                    withTimeout(timeout) { assertSocketCountReturnsTo(socketsBefore) }
                    ""
                } catch (leak: AssertionError) {
                    FirstLeak.record(site, leak)
                    "\nand this failed test ${leak.message}"
                } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                    // A close that began and never ended (a goodbye on a clock nobody advances): the counts below are as they stand.
                    "\nand a close this failed test began had not ended within its $timeout budget"
                }
            throw AssertionError(
                "${t::class.simpleName}: ${t.message}$left\n${ErrnosSeen.describe()}\n${IoUringManager.diagnosticSnapshot()}\nnative snapshot file: $filed",
                t,
            )
        }
        try {
            assertSocketCountReturns(socketsBefore)
        } catch (leak: AssertionError) {
            FirstLeak.record(site, leak)
            throw leak
        }
    }
}

/** What an earlier test of this run was already reported for leaving; the next test starts from it, not from none. */
private val reportedOpen = kotlin.concurrent.AtomicInt(0)

/**
 * The first test of this run that left a socket open, as that test's own report. Every later test fails at its start with "an
 * earlier test left N", which names no one; with this it names the first, which is the one to read.
 */
internal object FirstLeak {
    private val first = kotlin.concurrent.AtomicReference<String?>(null)

    /** Keeps only the first leak: where the test was started (its frames name it) and what it reported. */
    fun record(
        site: Throwable,
        leak: AssertionError,
    ) {
        reportedOpen.value = IoUringManager.activeSockets
        val frames =
            site
                .stackTraceToString()
                .lines()
                .take(MAX_FRAMES)
                .joinToString("\n")
        first.compareAndSet(null, "the test started at\n$frames\n${leak.message}")
    }

    fun told(): String = first.value ?: "not recorded: the socket was left by something that is not a test of this run"

    private const val MAX_FRAMES = 12
}

/**
 * Every socket a test opens it closes, and every close uncounts exactly what an open counted: the ring is released on the last
 * close, so a count that drifts either way means a ring that is never released or one released under live sockets. A graceful
 * close returns before its descriptor is gone, so this first suspends until the library reports every close that began as ended
 * ([IoUringManager.awaitClosesEnded]), then asserts the count. A socket nobody closed does not hold that up: it is a leak, told at once.
 */
internal suspend fun assertSocketCountReturnsTo(before: Int) {
    IoUringManager.awaitClosesEnded()
    assertSocketCountReturns(before)
}

/** The count, as it is: no wait. */
private fun assertSocketCountReturns(before: Int) {
    val after = IoUringManager.activeSockets
    if (after == before) return
    val drift =
        if (after > before) {
            "left ${after - before} socket(s) counted open"
        } else {
            "uncounted ${before - after} socket(s) it never counted"
        }
    throw AssertionError("this test $drift (io_uring active sockets before=$before after=$after)\n${openSocketsReport()}")
}

/**
 * A test starts from the sockets earlier tests were reported for, and no more. A test of this runner ends only after the closes it
 * began ended; one that does not (a contract suite's own `runTest`) may leave closes in flight, so those are awaited by the
 * library's event first. A count above the baseline after that is a leak, told as the earlier test's.
 */
internal suspend fun assertNoSocketsOfEarlierTests() {
    // A test that does not run through here (a contract suite's `runTest`) ends with its closes in flight: told by the library, not slept for.
    IoUringManager.awaitClosesEnded()
    // One an earlier test was reported for may have closed since: the baseline follows it down.
    reportedOpen.value = minOf(reportedOpen.value, IoUringManager.activeSockets)
    val open = IoUringManager.activeSockets
    val told = reportedOpen.value
    if (open > told) {
        // Told here, once: the next test starts from them, so one leak fails one test.
        reportedOpen.value = open
        throw AssertionError(
            "an earlier test left ${open - told} more socket(s) counted open than the $told it was reported for\n" +
                "${openSocketsReport()}\n${TestStartMarker.describe()}\n" +
                "The first leak of this run was ${FirstLeak.told()}",
        )
    }
}

/**
 * Which sockets are open, for a count that did not come back: each TCP descriptor of this process with the kernel's state, its
 * ports and the bytes nobody read (FIN_WAIT2 is a drain waiting for the peer, ESTABLISHED one nobody closed, LISTEN a listener),
 * and the ring's own state with the operations it still holds.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun openSocketsReport(): String =
    buildString {
        appendLine("open TCP sockets of this process:")
        memScoped {
            // struct tcp_info starts with tcpi_state, one byte.
            val info = allocArray<ByteVar>(TCP_INFO_BYTES)
            val size = alloc<socklen_tVar>()
            val unread = alloc<IntVar>()
            for (fd in 0 until DESCRIPTORS_LISTED) {
                size.value = TCP_INFO_BYTES.convert()
                if (getsockopt(fd, IPPROTO_TCP, TCP_INFO, info, size.ptr) != 0) continue
                unread.value = 0
                ioctl(fd, FIONREAD.convert(), unread.ptr)
                val number = info[0].toInt()
                val state = TCP_STATES.getOrElse(number) { "state $number" }
                appendLine("  fd $fd $state local :${getLocalPort(fd)} peer :${getRemotePort(fd)} unread ${unread.value} B")
            }
        }
        // A receive of a closing connection's drain names this buffer; a read of a connection never does.
        appendLine("  drain sink at 0x${DropSink.address.toLong().toString(16)}")
        append(IoUringManager.diagnosticSnapshot())
    }

/** `tcp_info.tcpi_state` of [fd], which is one of this process's TCP sockets. */
@OptIn(ExperimentalForeignApi::class)
internal fun tcpStateOf(fd: Int): Int =
    memScoped {
        val info = allocArray<ByteVar>(TCP_INFO_BYTES)
        val size = alloc<socklen_tVar>()
        size.value = TCP_INFO_BYTES.convert()
        check(getsockopt(fd, IPPROTO_TCP, TCP_INFO, info, size.ptr) == 0) { "fd $fd has no TCP_INFO" }
        info[0].toInt()
    }

private const val DESCRIPTORS_LISTED = 4096
private const val TCP_INFO = 11 // linux/tcp.h
private const val TCP_INFO_BYTES = 256
private const val FIONREAD = 0x541B // linux/sockios.h

/** `tcp_info.tcpi_state` by its number (include/net/tcp_states.h). */
private val TCP_STATES =
    listOf(
        "none",
        "ESTABLISHED",
        "SYN_SENT",
        "SYN_RECV",
        "FIN_WAIT1",
        "FIN_WAIT2",
        "TIME_WAIT",
        "CLOSE",
        "CLOSE_WAIT",
        "LAST_ACK",
        "LISTEN",
        "CLOSING",
    )

actual fun supportsIPv6(): Boolean = true // Linux supports IPv6

private val startMark = TimeSource.Monotonic.markNow()

actual fun currentTimeMillis(): Long = startMark.elapsedNow().inWholeMilliseconds

actual fun isRunningInSimulator(): Boolean = false

internal actual fun hostLacks(need: HostNeed): String? = null

internal actual fun isAndroidRuntime(): Boolean = false

internal actual fun harnessHost(): String = HarnessConfig.host

/** A listening socket's `tcpi_unacked` is its accept queue's length (struct tcp_info: one byte of state, then 23 bytes before it). */
@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun awaitQueuedAtListener(
    port: Int,
    connections: Int,
) {
    withTimeout(HANG_GUARD) { while (acceptQueueOf(port) != connections) delay(1) }
}

private val HANG_GUARD = 30.seconds
private const val TCPI_UNACKED_OFFSET = 24
private const val LISTEN_STATE = 10

@OptIn(ExperimentalForeignApi::class)
private fun acceptQueueOf(port: Int): Int =
    memScoped {
        val info = allocArray<ByteVar>(TCP_INFO_BYTES)
        val size = alloc<socklen_tVar>()
        for (fd in 0 until DESCRIPTORS_LISTED) {
            size.value = TCP_INFO_BYTES.convert()
            if (getsockopt(fd, IPPROTO_TCP, TCP_INFO, info, size.ptr) != 0) continue
            if (info[0].toInt() != LISTEN_STATE || getLocalPort(fd) != port) continue
            return@memScoped (0 until 4).sumOf { (info[TCPI_UNACKED_OFFSET + it].toInt() and 0xFF) shl (8 * it) }
        }
        error("no listening descriptor is bound to port $port")
    }
