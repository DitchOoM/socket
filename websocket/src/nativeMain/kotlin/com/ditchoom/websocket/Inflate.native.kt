package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory

context(memory: BufferFactory)
internal actual fun newInflater(): WsInflater = ZlibInflater(memory)
