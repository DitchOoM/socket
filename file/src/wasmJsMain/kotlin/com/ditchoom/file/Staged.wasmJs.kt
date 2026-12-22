package com.ditchoom.file

import com.ditchoom.buffer.PositionBuffer

/** There is no file here that a buffer could be given to. */
internal actual fun PositionBuffer.showsMemory(): Boolean = true
