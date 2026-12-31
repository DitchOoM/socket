package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.serveEarlyQuicOnCore
import com.ditchoom.quic.quiche.serveQuicOnCore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.withContext

/** The next connection of a server that a test did not stop: a stopped one fails the test. */
internal suspend fun CoreServer.accept(): CoreConnection =
    when (val next = next()) {
        is ServerNext.Offered -> next.connection
        is ServerNext.Stopped -> throw ClosedReceiveChannelException("the server stopped")
        is ServerNext.Late -> error("a wait without a limit came to one")
    }

/**
 * [block] with the listener [options] ask for: one that accepts 0-RTT when their rule says so. For a test whose case decides that at run time; the
 * bind of an application decides it by its form.
 */
internal suspend fun <R> serveByItsRule(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    memory: BufferFactory,
    block: suspend (QuicListener<QuicConnection>) -> R,
): QuicServe<R> =
    when (options.earlyData) {
        EarlyDataRule.Refused -> serveQuicOnCore(at, tls, options, memory = memory, block = block)
        EarlyDataRule.Accepted ->
            when (val serving = serveEarlyQuicOnCore(at, tls, options, memory = memory)) {
                is QuicServe.NotServing -> serving
                is QuicServe.Serving ->
                    try {
                        QuicServe.Serving(block(serving.value))
                    } finally {
                        withContext(NonCancellable) { serving.value.closeAll() }
                    }
            }
    }
