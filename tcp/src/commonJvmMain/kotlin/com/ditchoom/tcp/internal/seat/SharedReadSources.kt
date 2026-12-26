package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.bytes
import com.ditchoom.tcp.ReadBufferSource
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.transport.TransportConfig

/**
 * The part of a TLS record that has not all arrived, shared by the process's connections: its smallest buffer is 4 KiB, so
 * the part of a record a connection waits with is about that part's size, not a read's (64 KiB).
 */
internal val sharedPartialRecords: ReadBufferSource by lazy {
    ReadBufferSource(TcpConfig.client(TransportConfig.Default.withIo(TransportConfig.Default.io.withReadBufferSize(4_096.bytes))))
}
