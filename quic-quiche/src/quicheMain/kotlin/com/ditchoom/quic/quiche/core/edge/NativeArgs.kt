@file:OptIn(com.ditchoom.quic.InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nulTerminatedSize
import com.ditchoom.buffer.writeNulTerminated
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.core.udp.ReadAddress

/** The native address of [buffer], which quiche reads; a buffer with none ends the handshake with a typed failure. */
internal fun addressOf(buffer: com.ditchoom.buffer.PlatformBuffer): Long =
    when (
        val at =
            com.ditchoom.quic.quiche.core.udp.NativeBytes
                .addressOf(buffer)
    ) {
        is ReadAddress.At -> at.address
        is ReadAddress.NotAddressable -> raise(Raised.FactoryNotNative(buffer), QuicCloseCircumstance.HandshakeFailed)
    }

/** [text] as UTF-8 with a trailing NUL, for a C string argument. */
internal fun nullTerminated(
    text: String,
    factory: BufferFactory,
): com.ditchoom.buffer.PlatformBuffer =
    factory.allocate(text.nulTerminatedSize(Utf8.Strict).bytes).apply {
        writeNulTerminated(text, Utf8.Strict)
        resetForRead()
    }
