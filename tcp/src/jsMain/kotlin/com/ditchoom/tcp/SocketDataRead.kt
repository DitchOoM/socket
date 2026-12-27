package com.ditchoom.tcp

import com.ditchoom.outcome.Value

@Value
internal class SocketDataRead<T>(
    val result: T,
    val bytesRead: Int,
)
