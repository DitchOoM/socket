@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey

/** The payload the interface of the bound address [local] carries, read now; unknown for a wildcard or an address no interface has. */
internal fun payloadLimitOf(local: PeerKey): PayloadLimit = LinkedSocketCalls.readInterfaceMtus(BufferFactory.deterministic()).of(local)
