package com.ditchoom.tcp

import com.ditchoom.transport.isNodeJs

actual fun networkCapabilities(): NetworkCapabilities = NetworkCapabilities(if (isNodeJs) NODE else BROWSER)

/** A browser opens no sockets of its own. */
private val BROWSER = setOf(TransportKind.WEB_TRANSPORT, TransportKind.WEB_SOCKET)

private val NODE = BROWSER + setOf(TransportKind.TCP, TransportKind.QUIC)
