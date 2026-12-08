@file:OptIn(InternalSocketApi::class)

package com.ditchoom.socket.quic

import com.ditchoom.socket.DescriptorErrno
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.descriptorErrnoOf
import java.net.SocketException

/** A JDK-opened socket's refusal is a `SocketException`: `BindException`, `NoRouteToHostException`, and the like. */
internal actual fun platformRefusesOpen(thrown: Throwable): Boolean = thrown is SocketException

/** The JDK names a full descriptor table only by strerror's phrase. */
internal actual fun platformDescriptorsOf(thrown: Throwable): DescriptorErrno = descriptorErrnoOf(thrown)
