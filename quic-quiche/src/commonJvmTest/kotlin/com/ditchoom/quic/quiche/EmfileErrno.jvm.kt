package com.ditchoom.quic.quiche

internal actual val EMFILE_ERRNO: Int = if (System.getProperty("os.name").orEmpty().startsWith("Windows")) 10024 else 24
