package com.ditchoom.socket.internal.seat

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.unwrapFully
import java.nio.ByteBuffer

/** The bytes a JVM test channel reads or writes: the buffer's own [ByteBuffer], positions shared. */
internal fun ReadBuffer.nioBytes(): ByteBuffer = (unwrapFully() as BaseJvmBuffer).byteBuffer
