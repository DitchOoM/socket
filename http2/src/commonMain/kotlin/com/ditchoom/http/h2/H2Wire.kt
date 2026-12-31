package com.ditchoom.http.h2

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.http.ExperimentalHttpApi

/** The bytes every HTTP/2 client begins its connection with (RFC 9113 section 3.4): what tells it from an HTTP/1.1 client on a clear-text port. */
@ExperimentalHttpApi
public val Http2ClientPreface: String get() = H2Wire.PREFACE

/** RFC 9113 frame types, flags, setting ids and the frame header, as both roles of one connection write and read them. */
internal object H2Wire {
    const val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"
    const val FRAME_HEADER = 9
    const val MAX_STREAM_ID = Int.MAX_VALUE
    const val MAX_WINDOW = Int.MAX_VALUE.toLong()
    const val DEFAULT_TABLE = 4096
    const val ENCODER_TABLE = 4096

    const val DATA = 0x0
    const val HEADERS = 0x1
    const val PRIORITY = 0x2
    const val RST_STREAM = 0x3
    const val SETTINGS = 0x4
    const val PUSH_PROMISE = 0x5
    const val PING = 0x6
    const val GOAWAY = 0x7
    const val WINDOW_UPDATE = 0x8
    const val CONTINUATION = 0x9

    const val END_STREAM = 0x1
    const val ACK = 0x1
    const val END_HEADERS = 0x4
    const val PADDED = 0x8
    const val PRIORITY_FLAG = 0x20

    const val SETTINGS_HEADER_TABLE_SIZE = 0x1
    const val SETTINGS_ENABLE_PUSH = 0x2
    const val SETTINGS_MAX_CONCURRENT_STREAMS = 0x3
    const val SETTINGS_INITIAL_WINDOW_SIZE = 0x4
    const val SETTINGS_MAX_FRAME_SIZE = 0x5
    const val SETTINGS_MAX_HEADER_LIST_SIZE = 0x6

    /** RFC 8441 §3. */
    const val SETTINGS_ENABLE_CONNECT_PROTOCOL = 0x8

    fun frameHeader(
        w: WriteBuffer,
        length: Int,
        type: Int,
        flags: Int,
        stream: Int,
    ) {
        w.writeByte((length ushr 16).toByte())
        w.writeByte((length ushr 8).toByte())
        w.writeByte(length.toByte())
        w.writeByte(type.toByte())
        w.writeByte(flags.toByte())
        w.writeInt(stream)
    }

    fun setting(
        w: WriteBuffer,
        id: Int,
        value: Int,
    ) {
        w.writeShort(id.toShort())
        w.writeInt(value)
    }
}
