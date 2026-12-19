package com.ditchoom.transport.tls

import com.ditchoom.buffer.ReadBuffer

/** The oldest TLS version a server accepts: 1.2 or 1.3, nothing older can be asked for. */
enum class MinimumTlsVersion {
    Tls12,
    Tls13,
}
