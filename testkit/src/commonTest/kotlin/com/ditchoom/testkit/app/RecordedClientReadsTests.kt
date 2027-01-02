@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, ExperimentalSansIoApi::class, com.ditchoom.sansio.RecordsRealBytes::class)

package com.ditchoom.testkit.app

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.writeText
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.RecordingNetwork
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpRecordings
import com.ditchoom.tcp.TcpStep
import com.ditchoom.tcp.TcpWire
import com.ditchoom.tcp.connect
import com.ditchoom.tcp.connectTcp
import com.ditchoom.testkit.flight.FailureReplays
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connectTcp
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A recording that misses what the app read is worse than none: a replay then waits for nothing and passes. Whichever way the app reads
 * (a block read, a codec read), the bytes it was given are in the recording of its connection.
 */
class RecordedClientReadsTests {
    private var seen = ""
    private var appRead = -1
    private var seenEnd = ""

    private suspend fun kotlinx.coroutines.test.TestScope.recordEcho(
        host: String = "echo.test",
        codecServer: Boolean = false,
        serverWaitsForOurEnd: Boolean = true,
        client: suspend (RecordingNetwork, FakeNetwork) -> Int,
    ): Long {
        val net = FakeNetwork(this)
        net.host(host) {
            launch {
                val _ =
                    net.bindTcp(BindTo.anyAddress(Port(9100)), ServerTls.Plaintext, config = net.config()) {
                        serve {
                            if (codecServer) {
                                val text = read(TextCodec) { t: String -> t }.fold({ it }, { return@serve })
                                val _ = write(text, TextCodec)
                            } else {
                                var got = ""
                                val _ = read { got = readString() }
                                val _ =
                                    write {
                                        writeShort(got.length.toShort())
                                        writeText(got)
                                    }
                            }
                            if (serverWaitsForOurEnd) readEach { skip() }
                        }
                    }
            }
        }
        val recorder = Recorder<FromStart>(1.MiB, WhenFull.Stop)
        val recording = RecordingNetwork.over(net, recorder)
        appRead = client(recording, net)
        val file = recorder.recording().encode(BufferFactory.managed(), recording.connections(), Began.Unknown, RealBytesOnCi.Allow)
        recorder.release()
        val read = RecordingFile.read(file, BufferFactory.managed()) as ReadBack.Replayable
        val client = (0 until read.connections.size).map { read.connections[it] }.first { it.protocol == TcpWire.PROTOCOL }
        val steps = TcpRecordings.stepsOf(read.recorder.recording(), client.session)
        seen = steps.toString()
        val recorded = steps.filterIsInstance<TcpStep.BytesRead>().sumOf { it.size.toLong() }
        file.freeNativeMemory()
        return recorded
    }

    private suspend fun com.ditchoom.tcp.TcpConnection.sendHello() {
        val _ = write { writeText("hello") }
    }

    @Test
    fun aBlockReadOfTheEchoIsInTheRecording() =
        runTest {
            val recorded =
                recordEcho { recording, net ->
                    val socket =
                        recording.connect(Dial("echo.test", 9100), ClientTls.Plaintext, config = net.config()).fold({
                            it
                        }, { error("not connected: $it") })
                    socket.sendHello()
                    val got =
                        socket.read { remaining }.fold({ it }, {
                            seenEnd = it.toString()
                            -1
                        })
                    socket.abort()
                    got
                }
            assertEquals(7, appRead, "the app read the echo: $seenEnd")
            assertEquals(7L, recorded, "the client read 7 bytes (a 2 byte length and hello); its recorded steps: $seen")
        }

    @Test
    fun aCodecReadOfTheEchoIsInTheRecording() =
        runTest {
            val recorded =
                recordEcho { recording, net ->
                    val socket =
                        recording.connect(Dial("echo.test", 9100), ClientTls.Plaintext, config = net.config()).fold({
                            it
                        }, { error("not connected: $it") })
                    socket.sendHello()
                    val got =
                        socket.read(TextCodec) { t: String -> t }.fold({ it.length + 2 }, {
                            seenEnd = it.toString()
                            -1
                        })
                    socket.abort()
                    got
                }
            assertEquals(7, appRead, "the app read the echo: $seenEnd")
            assertEquals(7L, recorded, "the client read 7 bytes (a 2 byte length and hello); its recorded steps: $seen")
        }

    /**
     * The recording a failed testkit test leaves on its own (`FailureReplays`, no opt-in): a client of a [FakeNetwork] reading its echo,
     * as the planted failure of the evidence work did. Its client's reads must be in the file.
     */
    @Test
    fun theRecordingAFailedFakeNetworkTestLeavesHoldsTheClientsReads() =
        runTest {
            FailureReplays.begin()
            try {
                val net = FakeNetwork(this)
                net.host("echo.test") {
                    launch {
                        val _ =
                            net.bindTcp(BindTo.anyAddress(Port(9100)), ServerTls.Plaintext, config = net.config()) {
                                serve {
                                    var got = ""
                                    val _ = read { got = readString() }
                                    val _ =
                                        write {
                                            writeShort(got.length.toShort())
                                            writeText(got)
                                        }
                                    readEach { skip() }
                                }
                            }
                    }
                }
                val read =
                    net
                        .connectTcp(Dial("echo.test", 9100), ClientTls.Plaintext) {
                            sendHello()
                            read { remaining }.fold({ it }, { -1 })
                        }.fold({ it }, { -1 })
                assertEquals(7, read, "the app read the echo")
                val files = FailureReplays.encodedNow()
                assertEquals(1, files.size)
                val back = RecordingFile.read(files.single(), BufferFactory.managed()) as ReadBack.Replayable
                val client = (0 until back.connections.size).map { back.connections[it] }.first { it.protocol == TcpWire.PROTOCOL }
                val steps = TcpRecordings.stepsOf(back.recorder.recording(), client.session)
                assertEquals(
                    7L,
                    steps.filterIsInstance<TcpStep.BytesRead>().sumOf { it.size.toLong() },
                    "the client's recorded steps: $steps",
                )
                files.forEach { it.freeNativeMemory() }
            } finally {
                FailureReplays.end()
            }
        }

    @Test
    fun aServerNamedLikeTheLoopbackIsRecordedToo() =
        runTest {
            val recorded =
                recordEcho(host = "127.0.0.1") { recording, net ->
                    val socket =
                        recording.connect(Dial("127.0.0.1", 9100), ClientTls.Plaintext, config = net.config()).fold({
                            it
                        }, { error("not connected: $it") })
                    socket.sendHello()
                    val got =
                        socket.read { remaining }.fold({ it }, {
                            seenEnd = it.toString()
                            -1
                        })
                    socket.abort()
                    got
                }
            assertEquals(7, appRead, "the app read the echo: $seenEnd")
            assertEquals(7L, recorded, "loopback name; its recorded steps: $seen")
        }

    @Test
    fun aCodecWriteAndACodecServerAreRecordedToo() =
        runTest {
            val recorded =
                recordEcho(codecServer = true) { recording, net ->
                    val socket =
                        recording.connect(Dial("echo.test", 9100), ClientTls.Plaintext, config = net.config()).fold({
                            it
                        }, { error("not connected: $it") })
                    val _ = socket.write("hello", TextCodec)
                    val got =
                        socket.read(TextCodec) { t: String -> t }.fold({ it.length + 2 }, {
                            seenEnd = it.toString()
                            -1
                        })
                    socket.abort()
                    got
                }
            assertEquals(7, appRead, "the app read the echo: $seenEnd")
            assertEquals(7L, recorded, "codec write and codec server; its recorded steps: $seen")
        }

    /**
     * A server handler that writes its answer and returns at once (an echo, a banner) is a server like any other: on a real socket the bytes
     * arrive before the end of the stream. The evidence work's planted test did this and its client was told the peer had finished, with no
     * bytes: the recording was right (it holds what the client read, which was nothing), the network was not.
     */
    @Test
    fun aServerThatWritesAndReturnsStillDeliversItsBytesBeforeItsEnd() =
        runTest {
            val recorded =
                recordEcho(serverWaitsForOurEnd = false) { recording, net ->
                    val socket =
                        recording.connect(Dial("echo.test", 9100), ClientTls.Plaintext, config = net.config()).fold({
                            it
                        }, { error("not connected: $it") })
                    socket.sendHello()
                    val got =
                        socket.read { remaining }.fold({ it }, {
                            seenEnd = it.toString()
                            -1
                        })
                    socket.abort()
                    got
                }
            assertEquals(7, appRead, "the app read the echo: $seenEnd")
            assertEquals(7L, recorded, "its recorded steps: $seen")
        }

    /**
     * RED, kept ignored until its owner takes it (evidence work, 2026-12-22; found while planting a failure): a server that writes with a codec
     * and returns at once has its bytes lost, and the client is told the peer finished with none. The same server that waits for the client's
     * end delivers them, and so does one that writes a block. The recording is faithful in every case: it holds what the client read.
     */
    @Test
    fun aCodecServerThatWritesAndReturnsStillDeliversToACodecReadInsideTheBlock() =
        runTest {
            val recorded =
                recordEcho(host = "127.0.0.1", codecServer = true, serverWaitsForOurEnd = false) { recording, net ->
                    recording
                        .connectTcp(Dial("127.0.0.1", 9100), ClientTls.Plaintext, config = net.config()) {
                            val _ = write("hello", TextCodec)
                            read(TextCodec) { t: String -> t }.fold({ it.length + 2 }, {
                                seenEnd = it.toString()
                                -1
                            })
                        }.fold({ it }, {
                            seenEnd = it.toString()
                            -1
                        })
                }
            assertEquals(7, appRead, "the app read the echo: $seenEnd")
            assertEquals(7L, recorded, "its recorded steps: $seen")
        }

    /** The planted failure of the evidence work: codec write and codec read inside the connect verb's block. */
    @Test
    fun aCodecReadInsideTheConnectVerbsBlockIsInTheRecording() =
        runTest {
            val recorded =
                recordEcho(codecServer = true) { recording, net ->
                    recording
                        .connectTcp(Dial("echo.test", 9100), ClientTls.Plaintext, config = net.config()) {
                            val _ = write("hello", TextCodec)
                            read(TextCodec) { t: String -> t }.fold({ it.length + 2 }, {
                                seenEnd = it.toString()
                                -1
                            })
                        }.fold({ it }, {
                            seenEnd = it.toString()
                            -1
                        })
                }
            assertEquals(7, appRead, "the app read the echo: $seenEnd")
            assertEquals(7L, recorded, "codec read inside the connect block; its recorded steps: $seen")
        }

    /** The way a test's own client usually dials: the verb that runs a block on the connection. */
    @Test
    fun aBlockOfTheConnectVerbReadsAreInTheRecording() =
        runTest {
            val recorded =
                recordEcho { recording, net ->
                    val got =
                        recording
                            .connectTcp(Dial("echo.test", 9100), ClientTls.Plaintext, config = net.config()) {
                                sendHello()
                                read { remaining }.fold({ it }, {
                                    seenEnd = it.toString()
                                    -1
                                })
                            }.fold({ it }, {
                                seenEnd = it.toString()
                                -1
                            })
                    got
                }
            assertEquals(7, appRead, "the app read the echo: $seenEnd")
            assertEquals(7L, recorded, "the client read 7 bytes (a 2 byte length and hello); its recorded steps: $seen")
        }
}

/** Text behind its length in two bytes (the root module's test codec, which a test module cannot see). */
private object TextCodec : Codec<String>, FrameDetector {
    override val wireSize: WireSize = WireSize.atLeast(ByteCount.ZERO)

    override fun encode(
        buffer: WriteBuffer,
        value: String,
        context: EncodeContext,
    ) {
        buffer.writeShort(value.length.toShort())
        for (c in value) buffer.writeByte(c.code.toByte())
    }

    override fun wireSize(
        value: String,
        context: EncodeContext,
    ): WireSize = WireSize.exact((2 + value.length).bytes)

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 2) {
            FrameSize.NeedsMoreData
        } else {
            FrameSize.declared(0, (2 + (stream.peekShort(baseOffset).toInt() and 0xFFFF)).toLong())
        }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): String = buffer.readText(buffer.readShort().toInt() and 0xFFFF)
}
