package com.ditchoom.quic.quiche

import android.net.http.X509TrustManagerExtensions
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/** Android's own trust manager, asked with the server's name. */
internal actual val systemTrust: SystemTrust =
    SystemTrust.Judge(trustManagerChainTrust(KEY_EXCHANGE, AskAsConscrypt, ::defaultTrustManagers))

/** A manager with a `checkServerTrusted(X509Certificate[], String, String)` is given the server's name in it, any other the chain alone. */
internal object AskAsConscrypt : AskPlainManager {
    override fun ask(
        manager: X509TrustManager,
        chain: Array<X509Certificate>,
        keyExchange: String,
        serverName: String,
    ) {
        val named =
            try {
                X509TrustManagerExtensions(manager)
            } catch (e: IllegalArgumentException) {
                // Its constructor's answer for a manager without that form.
                return manager.checkServerTrusted(chain, keyExchange)
            }
        named.checkServerTrusted(chain, keyExchange, serverName)
    }
}

/** TLS 1.3 names no key exchange in its cipher suite; Conscrypt gives a trust manager this word for it. */
private const val KEY_EXCHANGE = "GENERIC"
