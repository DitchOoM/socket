package com.ditchoom.socket.tcp

actual fun networkCapabilities(): NetworkCapabilities = NetworkCapabilities(setOf(TransportKind.WEB_TRANSPORT, TransportKind.WEB_SOCKET))
