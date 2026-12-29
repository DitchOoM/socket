package com.ditchoom.testkit.flight

import com.ditchoom.trace.BuffersRead
import com.ditchoom.trace.EndedLoop
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.LiveLoop
import com.ditchoom.trace.LoopAnswer
import com.ditchoom.trace.LoopRead
import com.ditchoom.trace.LoopStop
import com.ditchoom.trace.LoopTally
import com.ditchoom.trace.OpenedSocket
import com.ditchoom.trace.SocketDropsRead
import com.ditchoom.trace.SocketRead
import com.ditchoom.trace.StartedLoop
import com.ditchoom.trace.TraceEvent
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile
import java.io.File
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A failed test's bundle says whether the kernel dropped datagrams while it ran, and holds a file for every loop it
 * started, the ones still running at the failure too.
 */
class LossEvidenceTests {
    private val directory = Files.createTempDirectory("loss-evidence").toFile()
    private val settings = listOf("core.flight.dir", "core.flight.root")
    private val before = settings.associateWith { System.getProperty(it) }

    @BeforeTest
    fun into() {
        System.setProperty("core.flight.dir", directory.path)
        System.setProperty("core.flight.root", directory.path)
    }

    @AfterTest
    fun back() {
        for ((key, value) in before) if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        directory.deleteRecursively()
    }

    /**
     * A socket with a small receive buffer that is never read overflows: the kernel drops what does not fit and counts
     * it system-wide. The failure that follows writes that count's change, the socket's granted buffer, and a file for
     * each loop: the one still running answers from its own thread, the one that stopped is written from its end.
     */
    @Test
    fun aFailureAfterTheKernelDroppedDatagramsWritesTheDropDeltaTheSocketAndEveryLoop() {
        val method = "aFailureAfterTheKernelDroppedDatagramsWritesTheDropDeltaTheSocketAndEveryLoop"
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    val start = assertIs<Baseline.Taken>(KernelBaseline.awaitTaken(10.seconds), "the start counters were read")
                    assertIs<KernelCounters.Read>(start.counters, "this platform's counters are readable")
                    DatagramChannel.open().use { receiver ->
                        receiver.setOption(StandardSocketOptions.SO_RCVBUF, SMALL_BUFFER)
                        receiver.bind(InetSocketAddress("127.0.0.1", 0))
                        val port = (receiver.localAddress as InetSocketAddress).port
                        val granted = receiver.getOption(StandardSocketOptions.SO_RCVBUF)
                        FlightEvidence.add(OpenedSocket("receiver :$port") { readOf(granted, port) })
                        FlightEvidence.add(StartedLoop(RUNNING, AnsweringLoop()))
                        FlightEvidence.add(StartedLoop(STOPPED) { LoopAnswer { LoopRead.Stopped(TALLY, emptyList()) } })
                        FlightEvidence.add(EndedLoop(STOPPED, LoopStop.Closed, TALLY, emptyList()))
                        overflow(port)
                        throw IllegalStateException("planted after the overflow")
                    }
                }
            }
        val paths = assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text }
        val prefix = "${directory.path}/LossEvidenceTests/$method"
        for (name in listOf("$STOPPED.loop", "$RUNNING.loop", "sockets.txt", "kernel-udp.txt")) {
            assertTrue(File("$prefix.$name").path in paths.map { File(it).path }, "$name is in the bundle: $paths")
        }
        val running = File("$prefix.$RUNNING.loop").readLines()
        assertEquals("running at the failure: read from its own thread", running[0])
        assertTrue(running.any { it.startsWith("counts passes=9 ") }, "the running loop's counts: $running")
        assertTrue(File("$prefix.$STOPPED.loop").readText().startsWith("closed\n"), "the stopped loop is written from its end")
        assertTrue("$RUNNING running" in failure.message.orEmpty(), "the failure names the running loop: ${failure.message}")
        val sockets = File("$prefix.sockets.txt").readText()
        assertTrue(Regex("receiver :\\d+: receive buffer asked $SMALL_BUFFER B, granted \\d+ B").containsMatchIn(sockets), sockets)
        val kernel = File("$prefix.kernel-udp.txt").readText()
        val names = DropCounter.FullSocketBuffer.names.joinToString("|") { Regex.escape(it) }
        val delta = Regex("^  ($names): \\+(\\d+) ", RegexOption.MULTILINE).find(kernel)
        // Windows keeps no counter for a full socket buffer (DropCounter.FullSocketBuffer names none for it): on 2026-12-21 its UDP
        // "Receive Errors" stayed at +0 while all 2000 datagrams were counted received. The delta can only be asserted where one exists.
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) {
            assertTrue(delta != null && delta.groupValues[2].toLong() > 0, "the full-buffer drops moved:\n$kernel")
        }
        assertTrue("other Gradle test workers alive at the failure" in kernel, "the file says what else ran:\n$kernel")
    }

    @Test
    fun netstatLinesAreNamedByTheirSectionAndParent() {
        val text =
            "udp:\n\t9 datagrams received\n\t\t3 dropped due to full socket buffers\n\t\t74 datagrams (19765 bytes) over IPv4\n" +
                "\t7 dropped due to full socket buffers\n\t5 datagrams output\n\t\t2 datagrams (88 bytes) over IPv4\nip:\n" +
                "\t0 output packet dropped due to no bufs, etc.\n"
        assertEquals(
            mapOf(
                "udp: datagrams received" to 9L,
                "udp: datagrams received / dropped due to full socket buffers" to 3L,
                "udp: datagrams received / datagrams (# bytes) over IPv4" to 74L,
                "udp: dropped due to full socket buffers" to 7L,
                "udp: datagrams output" to 5L,
                "udp: datagrams output / datagrams (# bytes) over IPv4" to 2L,
                "ip: output packet dropped due to no bufs, etc." to 0L,
            ),
            netstatCounters(text),
        )
    }

    @Test
    fun linuxCountersAreReadFromSnmpSnmp6AndSoftnet() {
        val snmp = "Udp: InDatagrams NoPorts InErrors RcvbufErrors\nUdp: 10 1 4 3\nIp: Forwarding\nIp: 2\n"
        assertEquals(
            mapOf(
                "Udp: InDatagrams" to 10L,
                "Udp: NoPorts" to 1L,
                "Udp: InErrors" to 4L,
                "Udp: RcvbufErrors" to 3L,
                "Ip: Forwarding" to 2L,
            ),
            snmpCounters(snmp),
        )
        assertEquals(mapOf("Udp6: RcvbufErrors" to 6L), snmp6Counters("Ip6InReceives 1\nUdp6RcvbufErrors 6\n"))
        assertEquals(
            mapOf("softnet: dropped" to 0x11L, "softnet: time_squeeze" to 2L),
            softnetCounters("00000001 00000010 00000001\n00000002 00000001 00000001\n"),
        )
    }

    @Test
    fun windowsNetstatTablesAreNamedByTheirHeader() {
        val udp =
            "\r\nUDP Statistics for IPv4\r\n\r\n  Datagrams Received    = 3014\r\n  No Ports              = 1288\r\n" +
                "  Receive Errors        = 7\r\n  Datagrams Sent        = 2847\r\n"
        val udp6 = "\r\nUDP Statistics for IPv6\r\n\r\n  Datagrams Received    = 12\r\n  Receive Errors        = 0\r\n"
        assertEquals(
            mapOf(
                "UDP IPv4: Datagrams Received" to 3014L,
                "UDP IPv4: No Ports" to 1288L,
                "UDP IPv4: Receive Errors" to 7L,
                "UDP IPv4: Datagrams Sent" to 2847L,
            ),
            windowsNetstatCounters(udp),
        )
        assertEquals(mapOf("UDP IPv6: Datagrams Received" to 12L, "UDP IPv6: Receive Errors" to 0L), windowsNetstatCounters(udp6))
    }

    @Test
    fun eachHostReadsItsOwnSource() {
        assertIs<CounterSource.WindowsNetstat>(counterSource("Windows Server 2025", { false }, { false }))
        assertIs<CounterSource.PosixNetstat>(counterSource("Mac OS X", { false }, { it == "/usr/sbin/netstat" }))
        assertIs<CounterSource.Proc>(counterSource("Linux", { it == "/proc/net/snmp" }, { true }))
        assertIs<CounterSource.None>(counterSource("FreeBSD", { false }, { false }))
    }

    /**
     * A process the JVM starts while another thread makes a socket can hold that socket, so a read may start none: the JDK's own record of every
     * process it starts says so, whatever the timing. On Windows each read started two until alpha18.
     */
    @Test
    fun aReadOfTheCountersStartsNoProcess() {
        KernelBaseline.ask()
        assertIs<Baseline.Taken>(KernelBaseline.awaitTaken(10.seconds), "the first read, which starts what reads need")
        val file = File.createTempFile("process-starts", ".jfr")
        try {
            Recording().use { recording ->
                recording.enable(PROCESS_START)
                recording.start()
                repeat(3) { assertIs<KernelCounters.Read>(readKernelCounters()) }
                recording.stop()
                recording.dump(file.toPath())
            }
            val started = RecordingFile.readAllEvents(file.toPath()).filter { it.eventType.name == PROCESS_START }
            assertEquals(emptyList(), started.map { it.getString("command") }, "processes started by a read of the counters")
        } finally {
            file.delete()
        }
    }

    /** A process the JVM starts holds every JDK socket until it runs its program; a read must start none. */
    @Test
    fun aJdkSocketClosedWhileTheCountersAreReadFreesItsPortAtOnce() {
        KernelBaseline.ask()
        assertIs<Baseline.Taken>(KernelBaseline.awaitTaken(10.seconds), "the first read, which starts what reads need")
        val refused = ArrayList<Int>()
        repeat(ROUNDS) {
            val read = Thread { readKernelCounters() }.apply { start() }
            val port =
                DatagramChannel.open().use { channel ->
                    channel.bind(InetSocketAddress("127.0.0.1", 0))
                    Thread.sleep(2)
                    (channel.localAddress as InetSocketAddress).port
                }
            try {
                DatagramChannel.open().use { it.bind(InetSocketAddress("127.0.0.1", port)) }
            } catch (held: java.net.BindException) {
                refused += port
            }
            read.join()
        }
        assertEquals(emptyList(), refused, "ports still held after their only socket closed, while the counters were read")
    }

    /** A start read still running when the test fails is waited for, not written off as unread. */
    @Test
    fun aFailureSoonerThanTheStartReadTakesStillHasTheStart() {
        KernelBaseline.ask()
        assertIs<Baseline.Taken>(KernelBaseline.awaitTaken(10.seconds), "the first read, which starts what reads need")
        val held = java.util.concurrent.CountDownLatch(1)
        val blocked = java.util.concurrent.CountDownLatch(1)
        offTestThread {
            blocked.countDown()
            held.await()
        }
        blocked.await()
        KernelBaseline.ask()
        assertIs<Baseline.Asked>(KernelBaseline.current(), "the start read waits behind the held read")
        Thread {
            Thread.sleep(200)
            held.countDown()
        }.start()
        val file = kernelCountersFileNow("context")
        assertTrue("not read by the failure" !in file, file)
        assertTrue("drop counters:" in file || "start: unread" in file, file)
    }

    @Test
    fun aStartThatCouldNotBeReadSaysWhy() {
        val unread = KernelCounters.Unread(Unreadable.NoSource(listOf("/proc/net/snmp", "/usr/sbin/netstat")))
        val file =
            kernelCountersFile(
                Baseline.Taken(
                    kotlin.time.TimeSource.Monotonic
                        .markNow(),
                    unread,
                ),
                unread,
                "context",
            )
        assertTrue("start: unread, none of /proc/net/snmp, /usr/sbin/netstat is here" in file, file)
    }

    @Test
    fun theFileSaysWhyThereIsNoDeltaWhenTheStartWasNotRead() {
        val end =
            KernelCounters.Read(
                kotlin.time.TimeSource.Monotonic
                    .markNow(),
                mapOf("Udp: RcvbufErrors" to 1L),
            )
        val file =
            kernelCountersFile(
                Baseline.Asked(
                    kotlin.time.TimeSource.Monotonic
                        .markNow(),
                ),
                end,
                "context",
            )
        assertTrue("not read by the failure" in file, file)
    }

    /** Sends far more than [SMALL_BUFFER] holds to [port], which nobody reads. */
    private fun overflow(port: Int) {
        DatagramChannel.open().use { sender ->
            val target = InetSocketAddress("127.0.0.1", port)
            val datagram = ByteBuffer.allocate(DATAGRAM_BYTES)
            repeat(DATAGRAMS) {
                datagram.clear()
                sender.send(datagram, target)
            }
        }
    }

    private fun readOf(
        granted: Int,
        port: Int,
    ): SocketRead =
        SocketRead(
            BuffersRead.Granted(SMALL_BUFFER, granted, 0, 0),
            linuxDropsOf(port),
        )

    /** The `drops` column of `/proc/net/udp`'s row for [port], where the table exists. */
    private fun linuxDropsOf(port: Int): SocketDropsRead {
        val table = File("/proc/net/udp")
        if (!table.canRead()) return SocketDropsRead.NotKept
        val row =
            table
                .readLines()
                .drop(1)
                .map { it.trim().split(Regex("\\s+")) }
                .firstOrNull { it[1].endsWith(":%04X".format(port)) }
        return row?.let { SocketDropsRead.Counted(it[12].toLong()) } ?: SocketDropsRead.NotKept
    }

    /** A loop whose own thread answers a little after it is asked, as a running loop does on its next pass. */
    private class AnsweringLoop : LiveLoop {
        override fun ask(): LoopAnswer {
            val answer = AtomicReference<LoopRead>(LoopRead.Waiting)
            Thread {
                Thread.sleep(PASS.inWholeMilliseconds)
                answer.set(LoopRead.Answered(TALLY, listOf(TraceEvent.Wake(1.milliseconds, "Readable", 1.milliseconds))))
            }.start()
            return LoopAnswer { answer.get() }
        }
    }

    private companion object {
        const val ROUNDS = 100
        const val PROCESS_START = "jdk.ProcessStart"

        const val RUNNING = "test-loop-running"
        const val STOPPED = "test-loop-stopped"
        const val SMALL_BUFFER = 4096
        const val DATAGRAM_BYTES = 1200
        const val DATAGRAMS = 2000
        val PASS = 50.milliseconds
        val TALLY = LoopTally(9, 7, 5, 4, 3, 2, 6, 1)
    }
}
