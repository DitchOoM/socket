package com.ditchoom.socket.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.socket.Tls
import com.ditchoom.socket.io.OneWriteAtATime
import com.ditchoom.socket.io.OrderedWrites
import com.ditchoom.socket.io.WriteRoute
import kotlin.time.Duration

internal enum class LinuxLink { Plain, Tls }

/** A client socket's scoped sends: the packer orders plain writes, while `SSL_write` takes one caller at a time. */
internal class LinuxWrites(
    write: suspend (ReadBuffer, Duration) -> BytesWritten,
    private val link: () -> LinuxLink,
) : WriteRoute {
    private val plain = OrderedWrites(write)
    private val tls = OneWriteAtATime(write)

    override suspend fun write(
        bytes: ReadBuffer,
        deadline: Duration,
    ) = when (link()) {
        LinuxLink.Plain -> plain.write(bytes, deadline)
        LinuxLink.Tls -> tls.write(bytes, deadline)
    }
}
