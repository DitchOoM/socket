package com.ditchoom.socket.quic

internal actual val EMFILE_ERRNO: Int = if (System.getProperty("os.name").orEmpty().startsWith("Windows")) 10024 else 24
