package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes

/** [text] as bytes, ready to read (the one-byte-per-char helper the root module's tests share, which io's tests cannot see). */
internal fun bytesOf(text: String): PlatformBuffer =
    BufferFactory.Default.allocate(text.length.bytes).also {
        for (c in text) it.writeByte(c.code.toByte())
        it.resetForRead()
    }
