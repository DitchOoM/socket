@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.benchmark.file

import com.ditchoom.address.Dial
import com.ditchoom.benchmark.file.c.fb_open
import com.ditchoom.benchmark.file.peer.fb_connect
import com.ditchoom.benchmark.file.peer.fb_peer
import com.ditchoom.benchmark.file.peer.fb_peer_join
import com.ditchoom.benchmark.file.peer.fb_peer_start
import com.ditchoom.benchmark.file.peer.fb_sendfile
import com.ditchoom.benchmark.file.peer.fb_through_memory
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.file.Create
import com.ditchoom.file.FileNotRead
import com.ditchoom.file.FilePosition
import com.ditchoom.file.FileSystem
import com.ditchoom.file.ReadAt
import com.ditchoom.file.ReadScope
import com.ditchoom.file.System
import com.ditchoom.file.read
import com.ditchoom.file.reader
import com.ditchoom.file.write
import com.ditchoom.file.writer
import com.ditchoom.io.Extent
import com.ditchoom.io.copy
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.Outcome
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.pointed
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.posix.close
import platform.posix.read
import platform.posix.write

// A row of these sends the first `chunk` bytes of a file to a peer that takes them and answers with one byte, or asks a peer with one byte
// for as many and stores them. The peer is a thread in C, the same for everyone, and its CPU is in everyone's.

private fun peer(shape: Shape): CPointer<fb_peer> =
    fb_peer_start(if (shape.what == What.FromSocket) 1 else 0, shape.chunk.toLong()) ?: error("no listener")

internal enum class InKernel { SendFile, ThroughMemory }

/** The system calls in a C loop: `sendfile`, or a read and a write. */
internal class CSocket(
    private val how: InKernel,
) : Contender {
    override val name = if (how == InKernel.SendFile) "c-sendfile" else "c-read-write"

    override fun does(shape: Shape): Boolean =
        shape.what == What.ToSocket || (shape.what == What.FromSocket && how == InKernel.ThroughMemory)

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) {
        val peer = peer(shape)
        val fd = fb_connect(peer.pointed.port)
        val file = fb_open("$dir/${fileName(1, 0)}")
        val byte = ByteArray(1)
        repeat(shape.ops) {
            val start = NativeMachine.nowNs()
            byte.usePinned { one ->
                if (shape.what == What.FromSocket) check(write(fd, one.addressOf(0), 1u) == 1L)
                val failed =
                    if (how == InKernel.SendFile) {
                        fb_sendfile(fd, file, shape.chunk.toLong())
                    } else {
                        fb_through_memory(fd, file, shape.chunk.toLong(), if (shape.what == What.FromSocket) 1 else 0)
                    }
                check(failed == 0) { "errno $failed" }
                if (shape.what == What.ToSocket) check(read(fd, one.addressOf(0), 1u) == 1L)
            }
            times.add(NativeMachine.nowNs() - start)
        }
        close(fd)
        close(file)
        fb_peer_join(peer)
    }
}

/** What a contender's file reads cost on the way: nothing, or the way to another thread and back, as before they were made in place. */
internal enum class Way(
    val text: String,
) {
    AsItIs("copy"),
    HandedOver("copy-handed-over"),
}

/** `copy` between this library's file and its TCP connection. */
internal class CopySocket(
    private val way: Way,
) : Contender {
    override val name = way.text
    private val owner = ConnectionScope(CoroutineScope(SupervisorJob()))

    override fun does(shape: Shape): Boolean = shape.what == What.ToSocket || (shape.what == What.FromSocket && way == Way.AsItIs)

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) = withContext(Dispatchers.Default) {
        val peer = peer(shape)
        val socket = owner.connectTcp(Dial("127.0.0.1", peer.pointed.port), ClientTls.Plaintext).orStop()
        val file = path("$dir/${fileName(1, 0)}")
        val size = shape.chunk.bytes
        val one = filled(1)
        if (shape.what == What.ToSocket) {
            FileSystem.System
                .read(file) {
                    val from = if (way == Way.HandedOver) HandingOver(this) else this
                    repeat(shape.ops) {
                        val start = NativeMachine.nowNs()
                        check(copy(from.reader(extent = Extent.Bytes(size)), socket).orStop() == size)
                        answered(socket)
                        times.add(NativeMachine.nowNs() - start)
                    }
                    Outcome.Ok
                }.orStop()
        } else {
            FileSystem.System
                .write(file, Create.Existing) {
                    repeat(shape.ops) {
                        val start = NativeMachine.nowNs()
                        one.position(0)
                        socket.write(one).orStop()
                        check(copy(socket, writer(), Extent.Bytes(size)).orStop() == size)
                        times.add(NativeMachine.nowNs() - start)
                    }
                    Outcome.Ok
                }.orStop()
        }
        socket.close()
        fb_peer_join(peer)
    }

    private suspend fun answered(socket: TcpConnection) = socket.read { skip() }.orStop()
}

/**
 * A socket into a file with writes of [chunk] bytes, [inFlight] of them on their way to the file at once while the socket is read on. The bytes
 * are gathered into buffers of its own first, one copy more than `copy` makes.
 */
internal class StoreSocket(
    private val chunk: Int,
    private val inFlight: Int,
) : Contender {
    override val name = "store-${chunk / 1024}k-$inFlight"
    private val owner = ConnectionScope(CoroutineScope(SupervisorJob()))

    override fun does(shape: Shape): Boolean = shape.what == What.FromSocket

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) = withContext(Dispatchers.Default) {
        val peer = peer(shape)
        val socket = owner.connectTcp(Dial("127.0.0.1", peer.pointed.port), ClientTls.Plaintext).orStop()
        val one = filled(1)
        val buffers = List(inFlight + 1) { filled(chunk) }
        FileSystem.System
            .write(path("$dir/${fileName(1, 0)}"), Create.Existing) {
                repeat(shape.ops) {
                    val start = NativeMachine.nowNs()
                    one.position(0)
                    socket.write(one).orStop()
                    coroutineScope {
                        val writes = arrayOfNulls<Job>(buffers.size)
                        var at = 0L
                        var turn = 0
                        while (at < shape.chunk) {
                            val buffer = buffers[turn % buffers.size]
                            writes[turn % buffers.size]?.join()
                            buffer.resetForWrite()
                            buffer.setLimit(minOf(chunk.toLong(), shape.chunk - at).toInt())
                            while (buffer.hasRemaining()) socket.read { readInto(buffer) }.orStop()
                            val size = buffer.position()
                            buffer.position(0)
                            val place = FilePosition.endOf(at.bytes)
                            writes[turn % buffers.size] = launch(start = CoroutineStart.UNDISPATCHED) { write(place, buffer).orStop() }
                            if (inFlight == 0) writes[0]?.join()
                            at += size
                            turn++
                        }
                    }
                    times.add(NativeMachine.nowNs() - start)
                }
                Outcome.Ok
            }.orStop()
        socket.close()
        fb_peer_join(peer)
    }
}

/** Each read goes to one of four threads and back. */
@OptIn(com.ditchoom.io.InternalIoApi::class)
private class HandingOver(
    private val file: ReadScope,
) : ReadScope by file {
    private val lane = Dispatchers.IO.limitedParallelism(4)

    override suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt, FileNotRead> = withContext(lane) { file.read(at, into) }

    override suspend fun readChunk(
        at: FilePosition,
        want: Int,
        memory: BufferFactory,
    ): Outcome<PlatformBuffer, FileNotRead> = withContext(lane) { file.readChunk(at, want, memory) }
}
