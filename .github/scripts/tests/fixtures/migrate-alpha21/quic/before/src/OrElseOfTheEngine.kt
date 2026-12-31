package app

import com.ditchoom.quic.getOrElse

suspend fun both(connect: QuicConnect<QuicConnection>) = connect.getOrElse { error("$it") }.open().getOrElse { error("$it") }
