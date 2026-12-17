package com.ditchoom.io.loop

import java.nio.ByteBuffer
import java.nio.channels.Pipe

actual class TestPipe actual constructor() {
    private val pipe = Pipe.open().also { it.source().configureBlocking(false) }

    actual val source: SocketRef = SocketRef(pipe.source())

    actual fun write() {
        pipe.sink().write(ByteBuffer.wrap(byteArrayOf(1)))
    }

    actual fun close() {
        pipe.source().close()
        pipe.sink().close()
    }
}
