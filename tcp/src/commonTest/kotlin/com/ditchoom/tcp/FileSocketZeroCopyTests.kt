@file:OptIn(InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class, com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.LocalPort
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Dial
import com.ditchoom.address.BindTo
import com.ditchoom.address.Backlog
import com.ditchoom.file.Create
import com.ditchoom.file.FilePath
import com.ditchoom.file.reader
import com.ditchoom.file.write
import com.ditchoom.file.writer
import com.ditchoom.io.forwardTo
import com.ditchoom.io.read
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.file.read as readFile

/**
 * A file goes out over a real loopback socket, and a socket's bytes go into a file, through `read { }` and `forwardTo`: the bytes
 * move from the file's chunk to the socket and from the socket's chunk to the file in place, so no byte crosses the managed
 * boundary on either side (`copiedBytes == 0` on the memory each socket was given).
 */
class FileSocketZeroCopyTests {
    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    private val text = (0 until 200_000).joinToString("") { ('a' + it % 26).toString() }

    /** Both ends of a loopback connection, each on a memory of its own; [block] gets (client, peer). */
    private fun connected(
        client: RecordingMemory,
        peer: RecordingMemory,
        block: suspend (TcpConnection, TcpConnection) -> Unit,
    ) = runTestNoTimeSkipping {
        if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
        val server = PlatformTcpListener.allocate(TransportConfig.Default.leaked().withBufferFactory(peer))
        val flow = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
        val accepted = CompletableDeferred<TcpConnection>()
        val job = CoroutineScope(Dispatchers.Default).launch { flow.collect { accepted.complete(it) } }
        val socket =
            TcpConnection.allocate(
                TransportConfig.Default
                    .leaked()
                    .withConnectTimeout(5.seconds)
                    .withBufferFactory(client),
            )
        socket.open(Dial("127.0.0.1", server.port()))
        val remote = accepted.await()
        try {
            block(socket, remote)
        } finally {
            socket.close()
            remote.close()
            server.close()
            job.cancel()
        }
    }

    @Test
    fun aFileGoesOutOverASocketThroughForwardToWithNothingCopied() {
        val sender = RecordingMemory()
        val receiver = RecordingMemory()
        val fake = FakeFileSystem()
        fake.put("/www/page.html", text)
        connected(sender, receiver) { socket, remote ->
            val done = CompletableDeferred<String>()
            val reading =
                CoroutineScope(Dispatchers.Default).launch {
                    val got = StringBuilder()
                    remote.forwardText(got)
                    done.complete(got.toString())
                }
            fake.system
                .readFile(path("/www/page.html")) {
                    val file = reader()
                    while (file.forwardTo(socket).fold({ true }, { false })) continue
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            socket.close()
            assertEquals(text, done.await())
            reading.cancel()
        }
        assertEquals(0L, sender.copiedBytes, "the file's chunk went to the socket where it lay")
        assertEquals(0L, receiver.copiedBytes)
    }

    @Test
    fun aSocketsBytesGoIntoAFileThroughForwardToWithNothingCopied() {
        val sender = RecordingMemory()
        val receiver = RecordingMemory()
        val fake = FakeFileSystem()
        connected(sender, receiver) { socket, remote ->
            fake.system.createDirectories(path("/in")).fold({ }, { error("$it") })
            val writing =
                CoroutineScope(Dispatchers.Default).launch {
                    socket
                        .write { for (c in text) writeByte(c.code.toByte()) }
                        .fold({ }, { error("$it") })
                    socket.close()
                }
            fake.system
                .write(path("/in/upload.bin"), Create.New) {
                    val file = writer()
                    while (remote.forwardTo(file).fold({ true }, { false })) continue
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            writing.join()
            assertEquals(text, fake.text("/in/upload.bin"))
        }
        assertEquals(0L, sender.copiedBytes)
        assertEquals(0L, receiver.copiedBytes, "the socket's chunk went into the file where it lay")
    }
}

/** Reads [this] to its end, appending each byte as a character. */
private suspend fun TcpConnection.forwardText(into: StringBuilder) {
    while (true) {
        val more = read { while (remaining > 0) into.append(readByte().toInt().toChar()) }
        if (more.fold({ false }, { true })) break
    }
}
