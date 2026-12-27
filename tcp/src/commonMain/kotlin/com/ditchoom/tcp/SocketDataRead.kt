package com.ditchoom.tcp

import com.ditchoom.outcome.Value

@Value
class SocketDataRead<T>(
    val result: T,
    val bytesRead: Int,
)
