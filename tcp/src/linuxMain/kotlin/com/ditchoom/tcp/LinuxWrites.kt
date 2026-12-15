package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.BytesWritten
import com.ditchoom.io.WriteResult
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.Tls
import com.ditchoom.transport.io.OneWriteAtATime
import com.ditchoom.transport.io.OrderedWrites
import kotlin.time.Duration

internal enum class LinuxLink { Plain, Tls }

/** A client socket's scoped sends: the packer orders plain writes, while `SSL_write` takes one caller at a time. */
internal class LinuxWrites(
    write: suspend (ReadBuffer, Duration) -> WriteResult,
    gather: suspend (List<ReadBuffer>, Duration) -> Outcome<BytesWritten>,
    packer: () -> PackingWriter?,
    private val link: () -> LinuxLink,
) : WriteRoute {
    private val plain = OrderedWrites(write, gather, packer)
    private val tls = OneWriteAtATime(write)

    override fun nowRuns(buffers: List<ReadBuffer>): Any =
        when (link()) {
            LinuxLink.Plain -> plain.nowRuns(buffers)
            LinuxLink.Tls -> NotNow
        }

    /** Plain: one gather (`sendmsg` with an iovec each, through the io_uring sink); TLS: one buffer after another. */
    override suspend fun writeGroup(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ) = when (link()) {
        LinuxLink.Plain -> plain.writeGroup(buffers, deadline)
        LinuxLink.Tls -> tls.writeGroup(buffers, deadline)
    }

    override suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    ) = when (link()) {
        LinuxLink.Plain -> plain.write(bytes, deadline)
        LinuxLink.Tls -> tls.write(bytes, deadline)
    }
}
