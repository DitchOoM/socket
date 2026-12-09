package com.ditchoom.socket.tcp

data class SocketDataRead<T>(
    val result: T,
    val bytesRead: Int,
)
