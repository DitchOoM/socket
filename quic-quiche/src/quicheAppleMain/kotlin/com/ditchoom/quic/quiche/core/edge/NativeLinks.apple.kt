package com.ditchoom.quic.quiche.core.edge

/** Apple's client rides Network.framework's connections: no engine opens its links yet. */
internal actual fun nativeLinks(): NativeLinks = NativeLinks.Absent
