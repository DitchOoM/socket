package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.transport.Tls
import com.ditchoom.transport.WriteResult
import com.ditchoom.transport.io.OneWriteAtATime
import com.ditchoom.transport.io.OrderedWrites
import com.ditchoom.transport.io.WriteRoute
import kotlin.time.Duration

internal enum class LinuxLink { Plain, Tls }

/** A client socket's scoped sends: the packer orders plain writes, while `SSL_write` takes one caller at a time. */
internal class LinuxWrites(
    write: suspend (ReadBuffer, Duration) -> WriteResult,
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
