package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MutableDataBuffer
import com.ditchoom.buffer.NSDataBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.convert
import platform.Foundation.NSData
import platform.Foundation.NSMakeRange
import platform.Foundation.subdataWithRange

/**
 * Converts the remaining bytes of a ReadBuffer (`[position(), limit())`) to NSData for
 * network writes.
 *
 * The zero-copy paths for `MutableDataBuffer` / `NSDataBuffer` must honour position and
 * limit — returning the raw backing NSData was a bug that leaked unrelated prefix/suffix
 * bytes onto the wire whenever the caller had positioned the buffer inside a larger
 * allocation (the websocket codec's reserved-prefix pattern is the motivating case).
 */
@OptIn(ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class, UnsafeNumber::class)
internal fun ReadBuffer.toNSData(): NSData =
    when (this) {
        is MutableDataBuffer -> {
            val pos = position()
            val rem = remaining()
            if (pos == 0 && rem == data.length.toInt()) {
                data
            } else {
                data.subdataWithRange(NSMakeRange(pos.convert(), rem.convert()))
            }
        }
        is NSDataBuffer -> {
            val pos = position()
            val rem = remaining()
            if (pos == 0 && rem == data.length.toInt()) {
                data
            } else {
                data.subdataWithRange(NSMakeRange(pos.convert(), rem.convert()))
            }
        }
        else -> {
            // Fallback for any other ReadBuffer (a wrapper, a slice, a custom type): copy its remaining bytes by
            // absolute index into a native scratch buffer and hand that out. The source is only read, never moved
            // and restored; NWSocketWrapper.write advances its position once the send completes.
            val remaining = remaining()
            if (remaining == 0) {
                NSData()
            } else {
                val scratch = BufferFactory.Default.allocate(remaining.bytes)
                val view = slice() // leaves this buffer's position alone
                try {
                    scratch.write(view) // the buffer's bulk copy
                } finally {
                    // A pooled buffer's slice holds a reference to it: not given back, the buffer never returns to its pool.
                    view.freeIfNeeded()
                }
                scratch.resetForRead()
                scratch.toNSData()
            }
        }
    }
