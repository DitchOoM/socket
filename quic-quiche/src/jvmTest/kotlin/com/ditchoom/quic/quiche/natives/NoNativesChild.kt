package com.ditchoom.quic.quiche.natives

import com.ditchoom.address.Dial
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.connectQuic
import com.ditchoom.quic.quiche.serveQuic
import com.ditchoom.testkit.fixtures.emptyIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol

/**
 * A process whose classpath has no quiche natives ([NoNativesTests] starts it): prints what a connect and a serve answer,
 * twice, since a class that failed to initialise fails differently the second time.
 */
internal object NoNativesChild {
    const val ANSWER = "ANSWER "

    @JvmStatic
    fun main(args: Array<String>) {
        val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        // Never read: a serve without natives is refused before it looks at its certificate.
        val tls = QuicTlsConfig.of(emptyIdentity())
        recordedBlocking {
            repeat(2) {
                report {
                    when (val connect = connectQuic(Dial("127.0.0.1", 9), options)) {
                        is QuicConnect.Refused -> connect.refusal
                        else -> connect
                    }
                }
                report {
                    when (val serve = serveQuic(tls, options.forServer())) {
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
