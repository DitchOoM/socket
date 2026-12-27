@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.Extent
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.copy
import com.ditchoom.io.drive
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.io.testkit.MemoryByteIn
import com.ditchoom.io.testkit.MemoryByteLink
import com.ditchoom.io.testkit.MemoryByteOut
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * The design's four samples, run over the in-memory file system: a protocol's stored frames replayed through the machine
 * that reads its socket; an HTTP response's headers parsed in place while its body stays on disk; a socket's bytes into a
 * file; a file out to a socket. Nothing here touches a disk or a network.
 */
class SamplesOverFakeFileSystemTests {
    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    /** A protocol of frames of a 4-byte length and that many bytes; every frame decoded is told to [frames]. */
    private class FrameCollector(
        private val frames: MutableList<String>,
    ) : Machine {
        var ended: Failure? = null
        private var finishOwed = false
        private var finished = false

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val bytes = input.bytes
            while (bytes.remaining() >= 4) {
                val at = bytes.position()
                val length = bytes.getInt(at)
                if (bytes.remaining() < 4 + length) return Want.atLeast((4 + length).bytes)
                bytes.position(at + 4)
                frames += bytes.readText(length)
            }
            if (mark == Mark.Finished) finishOwed = true
            return if (bytes.remaining() == 0) Want.More else Want.atLeast(4.bytes)
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (finishOwed && !finished) {
                out.cut(Mark.Finished)
                finished = true
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) {
            ended = end
        }
    }

    private fun session(frames: MutableList<String>): Session =
        Session(
            object : MachineFactory {
                override fun machine(
                    session: Session,
                    link: LinkAttempt,
                ): Machine = FrameCollector(frames)

                override fun verdict(end: Failure): Failure = end
            },
            Limits.Default,
            Reconnect.Never,
        )

    private fun frameBytes(vararg texts: String): ByteArray {
        val out = ArrayList<Byte>()
        for (text in texts) {
            val payload = text.encodeToByteArray()
            for (shift in intArrayOf(24, 16, 8, 0)) out += (payload.size shr shift).toByte()
            payload.forEach { out += it }
        }
        return out.toByteArray()
    }

    private fun com.ditchoom.io.testkit.FakeFileSystem.putBytes(
        path: String,
        bytes: ByteArray,
    ) {
        val buffer = BufferFactory.Default.allocate(bytes.size.bytes)
        buffer.writeBytes(bytes, 0, bytes.size)
        buffer.resetForRead()
        put(com.ditchoom.testshared.pathOf(path), buffer)
    }

    @Test
    fun storedFramesAreReplayedThroughTheMachineThatReadsTheSocket() =
        runTest {
            val stored = frameBytes("CONNECT client-1", "PUBLISH a/b hello", "PUBLISH a/c world", "DISCONNECT")
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.putBytes("/store/segment-0", stored)

            val fromFile = ArrayList<String>()
            val ended =
                fs
                    .read(path("/store/segment-0")) {
                        Outcome.ok(drive(link(), session(fromFile).driven, MonotonicClock, Limits.Default, 4.KiB, BufferFactory.Default))
                    }.fold({ it }, { error("$it") })

            val fromSocket = ArrayList<String>()
            val peer = MemoryByteLink()
            val chunk = BufferFactory.Default.allocate(stored.size.bytes)
            chunk.writeBytes(stored, 0, stored.size)
            chunk.resetForRead()
            peer.peerSends(chunk)
            peer.peerFinishes()
            val socketEnded = drive(peer, session(fromSocket).driven, MonotonicClock, Limits.Default, 4.KiB, BufferFactory.Default)

            assertEquals(listOf("CONNECT client-1", "PUBLISH a/b hello", "PUBLISH a/c world", "DISCONNECT"), fromFile)
            assertEquals(fromSocket, fromFile, "the machine cannot tell a file from a socket")
            assertSame(End.PeerFinished, ended, "the end of the file is the peer finishing")
            assertSame(End.PeerFinished, socketEnded)
        }

    @Test
    fun anEntryOfTheStoreIsReplayedFromWhereTheLastRunStopped() =
        runTest {
            val first = frameBytes("one", "two")
            val second = frameBytes("three")
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.putBytes("/store/log", first + second)
            val frames = ArrayList<String>()
            fs
                .read(path("/store/log")) {
                    Outcome.ok(
                        drive(
                            link(from = FilePosition.Start + first.size.bytes),
                            session(frames).driven,
                            MonotonicClock,
                            Limits.Default,
                            4.KiB,
                            BufferFactory.Default,
                        ),
                    )
                }.fold({ }, { error("$it") })
            assertEquals(listOf("three"), frames)
        }

    @Test
    fun anHttpResponsesHeadersAreParsedInPlaceAndItsBodyIsCopiedFromDisk() =
        runTest {
            val head = "HTTP/1.1 200 OK\r\nContent-Length: 11\r\nContent-Type: text/plain\r\n\r\n"
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put(path("/cache/entry"), head + "hello world")

            val response = MemoryByteOut()
            val parsed =
                fs
                    .read(path("/cache/entry")) {
                        // The headers: found in the lent chunk, never copied out of it.
                        val head = reader()
                        val headLength =
                            head
                                .read(atLeast = 4) {
                                    var end = -1
                                    for (i in 0..remaining - 4) {
                                        if (this[i] == '\r'.code.toByte() &&
                                            this[i + 1] == '\n'.code.toByte() &&
                                            this[i + 2] == '\r'.code.toByte() &&
                                            this[i + 3] == '\n'.code.toByte()
                                        ) {
                                            end = i + 4
                                            break
                                        }
                                    }
                                    val text = readString(end)
                                    text.length
                                }.fold({ it }, { error("$it") })
                        // The rest of the chunk the headers were read from is the reader's: read it out, or its memory is never
                        // given back (wasm's linear memory is not garbage collected).
                        head.readEach { readString() }
                        // The body: from where the headers end, straight to the response.
                        copy(reader(from = FilePosition.Start + headLength.bytes), response)
                    }.fold({ it }, { error("$it") })
            assertEquals(11.bytes, parsed)
            assertEquals("hello world", response.text)
        }

    @Test
    fun aSocketsBytesGoIntoAFileWithNoByteArrayInBetween() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fs.createDirectories(path("/downloads")).fold({ }, { error("$it") })
            val socket = MemoryByteIn()
            repeat(50) { socket.sends("chunk-$it;") }
            socket.finish()
            val stored =
                fs
                    .write(path("/downloads/upload.bin"), Create.New) {
                        copy(socket, writer())
                    }.fold({ it }, { error("$it") })
            assertEquals((0 until 50).sumOf { "chunk-$it;".length }.bytes, stored)
            assertEquals((0 until 50).joinToString("") { "chunk-$it;" }, fake.text(path("/downloads/upload.bin")))
        }

    @Test
    fun aFileGoesOutToASocketThroughCopyAndAContentLengthBoundsTheUpload() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fake.put(path("/www/page.html"), "<html>" + "x".repeat(200_000) + "</html>")
            val socket = MemoryByteOut()
            val sent = fs.read(path("/www/page.html")) { copy(reader(), to = socket) }.fold({ it }, { error("$it") })
            assertEquals(200_013.bytes, sent)
            assertEquals(fake.text(path("/www/page.html")), socket.text)
            fs.createDirectories(path("/in")).fold({ }, { error("$it") })
            val upload = MemoryByteIn()
            upload.sends("0123456789")
            upload.sends("abcdefghij")
            upload.finish()
            fs
                .write(
                    path("/in/body"),
                    Create.New,
                ) { copy(upload, writer(), Extent.Bytes(12.bytes)) }
                .fold({ }, { error("$it") })
            assertEquals("0123456789ab", fake.text(path("/in/body")))
        }

    @Test
    fun anMqttStyleLogAppendsWithOrderedDurabilityAndReplaysAfterARestart() =
        runTest {
            val fake = FakeFileSystem()
            val fs = fake.system
            fs.createDirectories(path("/mqtt")).fold({ }, { error("$it") })
            fs
                .append(path("/mqtt/qos1")) {
                    val appender = appender()
                    for (publish in listOf("PUBLISH 1", "PUBLISH 2", "PUBLISH 3")) {
                        val frame = BufferFactory.Default.allocate((4 + publish.length).bytes)
                        frame.writeInt(publish.length)
                        frame.writeText(publish)
                        frame.resetForRead()
                        appender.write(frame).fold({ }, { error("$it") })
                        sync(Durability.Ordered).fold({ }, { error("$it") })
                    }
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals(List(3) { Durability.Ordered }, fake.syncs.map { it.durability })

            val replayed = ArrayList<String>()
            fs
                .read(path("/mqtt/qos1")) {
                    Outcome.ok(drive(link(), session(replayed).driven, MonotonicClock, Limits.Default, 4.KiB, BufferFactory.Default))
                }.fold({ }, { error("$it") })
            assertEquals(listOf("PUBLISH 1", "PUBLISH 2", "PUBLISH 3"), replayed)
        }
}
