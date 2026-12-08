package com.ditchoom.socket.quic.natives

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.connectQuic
import com.ditchoom.socket.quic.serveQuic
import com.ditchoom.socket.testkit.flight.recordedBlocking

/**
 * A process whose classpath has no quiche natives ([NoNativesTests] starts it): prints what a connect and a serve answer,
 * twice, since a class that failed to initialise fails differently the second time.
 */
internal object NoNativesChild {
    const val ANSWER = "ANSWER "

    @JvmStatic
    fun main(args: Array<String>) {
        val options = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3))
        // Never read: a serve without natives is refused before it looks at its certificate.
        val tls = QuicTlsConfig("no-such.crt", "no-such.key")
        recordedBlocking {
            repeat(2) {
                report {
                    when (val connect = connectQuic("127.0.0.1", 9, options)) {
                        is QuicConnect.Refused -> connect.refusal
                        else -> connect
                    }
                }
                report {
                    when (val serve = serveQuic(tls, options)) {
                        is QuicServe.Refused -> serve.refusal
                        else -> serve
                    }
                }
            }
        }
        // A pool thread a connect started must not keep the process.
        Runtime.getRuntime().halt(0)
    }

    private inline fun report(answer: () -> Any) =
        println(ANSWER + runCatching(answer).fold({ it.toString() }, { "threw $it, caused by ${it.cause}" }))
}
