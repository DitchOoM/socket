@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.DescriptorErrno
import com.ditchoom.transport.InternalSocketApi

/** Native sockets open through qnet, whose refusals are [NativeSocketRefusal]. */
internal actual fun platformRefusesOpen(thrown: Throwable): Boolean = false

/** qnet and udp carry their numbers; nothing else native names a descriptor. */
internal actual fun platformDescriptorsOf(thrown: Throwable): DescriptorErrno = DescriptorErrno.Other

/** Nothing is built for a native refusal: its number is in it. */
internal actual fun com.ditchoom.quic.quiche.core.ready.SetupLaneProof.prepareOpenRefusals(): Boolean = true
