@file:OptIn(InternalSocketApi::class)

package com.ditchoom.socket.quic

import com.ditchoom.socket.DescriptorErrno
import com.ditchoom.socket.InternalSocketApi

/** Native sockets open through qnet, whose refusals are [NativeSocketRefusal]. */
internal actual fun platformRefusesOpen(thrown: Throwable): Boolean = false

/** qnet and socket-udp carry their numbers; nothing else native names a descriptor. */
internal actual fun platformDescriptorsOf(thrown: Throwable): DescriptorErrno = DescriptorErrno.Other
