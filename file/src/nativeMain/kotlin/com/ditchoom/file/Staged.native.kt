package com.ditchoom.file

import com.ditchoom.buffer.PositionBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess

internal actual fun PositionBuffer.showsMemory(): Boolean =
    this is ReadBuffer && (nativeMemoryAccess != null || managedMemoryAccess != null)
