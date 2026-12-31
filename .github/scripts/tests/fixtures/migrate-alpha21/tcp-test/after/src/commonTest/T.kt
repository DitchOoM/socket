package app

import com.ditchoom.tcp.ClientTls

suspend fun t(dial: Dial) {
    connectTcp(dial, ClientTls.Plaintext) { }
}
