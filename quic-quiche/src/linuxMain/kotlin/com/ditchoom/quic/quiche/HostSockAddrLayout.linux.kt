package com.ditchoom.quic.quiche

import com.ditchoom.udp.SockAddrLayout
import com.ditchoom.udp.linuxSockAddrLayout

internal actual val hostSockAddrLayout: SockAddrLayout = linuxSockAddrLayout
