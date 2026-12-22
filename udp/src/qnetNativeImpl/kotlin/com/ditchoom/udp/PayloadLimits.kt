@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey

/** The payload the interface of the bound address [local] carries, asked of the C compiled into this binary. */
internal fun payloadLimitOf(local: PeerKey): PayloadLimit = LinkedSocketCalls.payloadLimitOf(local, BufferFactory.deterministic())
