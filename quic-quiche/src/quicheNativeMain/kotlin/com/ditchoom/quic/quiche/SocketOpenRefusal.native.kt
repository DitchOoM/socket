@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.transport.DescriptorErrno
import com.ditchoom.transport.InternalSocketApi

/** Native sockets open through qnet, whose refusals are [NativeSocketRefusal]. */
internal actual fun platformRefusesOpen(thrown: Throwable): Boolean = false

/** qnet and udp carry their numbers; nothing else native names a descriptor. */
internal actual fun platformDescriptorsOf(thrown: Throwable): DescriptorErrno = DescriptorErrno.Other
