package com.ditchoom.file

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.PositionBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.unwrapFully

internal actual fun PositionBuffer.showsMemory(): Boolean = this is ReadBuffer && unwrapFully() is BaseJvmBuffer
