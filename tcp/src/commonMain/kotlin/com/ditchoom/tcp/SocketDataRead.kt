package com.ditchoom.tcp

data class SocketDataRead<T>(
    val result: T,
    val bytesRead: Int,
)
