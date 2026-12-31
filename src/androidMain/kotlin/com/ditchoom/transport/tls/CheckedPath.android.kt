package com.ditchoom.transport.tls

import android.net.http.X509TrustManagerExtensions
import com.ditchoom.transport.InternalSocketApi
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/** A manager with a `checkServerTrusted(X509Certificate[], String, String)` is given the server's name in it, any other the chain alone. */
@InternalSocketApi
object AskAsConscrypt : AskPlainManager {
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

/**
 * The platform's own word for it: it checks the chain once more, for [serverName], and hands out the path. A manager that has no such answer gets
 * the path that the JDK's builder finds to its roots.
 */
@InternalSocketApi
actual fun checkedPath(
    manager: X509TrustManager,
    chain: Array<X509Certificate>,
    keyExchange: String,
    serverName: String,
): List<X509Certificate> {
    val named =
        try {
            X509TrustManagerExtensions(manager)
        } catch (e: IllegalArgumentException) {
            // Its constructor's answer for a manager without that form.
            return builtPath(manager, chain)
        }
    return named.checkServerTrusted(chain, keyExchange, serverName)
}
