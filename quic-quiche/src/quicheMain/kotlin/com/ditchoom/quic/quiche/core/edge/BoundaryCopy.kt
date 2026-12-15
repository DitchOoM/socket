@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.transport.BoundaryCopies
import com.ditchoom.transport.InternalSocketApi

/** [bytes] of a managed caller buffer were copied into native memory: told to this factory when it counts them or a strict test holds it to none. */
internal fun BufferFactory.copiedAcross(bytes: Int) {
    if (this is BoundaryCopies) copied(bytes)
}
