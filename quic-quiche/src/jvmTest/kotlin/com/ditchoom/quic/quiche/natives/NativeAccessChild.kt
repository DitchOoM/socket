package com.ditchoom.quic.quiche.natives

import com.ditchoom.address.Dial
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.quiche.connectQuic
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol

/**
 * A process started with natives on its classpath but WITHOUT `--add-opens java.base/java.nio` ([NativeAccessTests] starts
 * it): prints what a connect answers, twice, since a class that failed to initialise fails differently the second time.
 */
internal object NativeAccessChild {
    const val ANSWER = "ANSWER "

    @JvmStatic
    fun main(args: Array<String>) {
        val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        recordedBlocking {
            repeat(2) {
                println(
                    ANSWER +
                        runCatching {
                            when (val connect = connectQuic(Dial("127.0.0.1", 9), options)) {
                                is QuicConnect.Refused -> connect.refusal
                                else -> connect
                            }
                        }.fold({ it.toString() }, { "threw $it" }),
                )
            }
        }
        Runtime.getRuntime().halt(0)
    }
}
