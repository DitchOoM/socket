package com.ditchoom.quic.quiche

import com.ditchoom.udp.SockAddrLayout
import com.ditchoom.udp.hostOsSockAddrLayout

internal actual val hostSockAddrLayout: SockAddrLayout = hostOsSockAddrLayout()
