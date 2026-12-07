package com.ditchoom.socket.quic

/** Native sockets open through qnet, whose refusals are [NativeSocketRefusal]. */
internal actual fun platformRefusesOpen(thrown: Throwable): Boolean = false
