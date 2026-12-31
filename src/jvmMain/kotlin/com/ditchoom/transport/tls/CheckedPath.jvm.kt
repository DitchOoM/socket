package com.ditchoom.transport.tls

import com.ditchoom.transport.InternalSocketApi
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/** Java's trust managers do not say which path they checked, so it is built and checked once more. */
@InternalSocketApi
actual fun checkedPath(
    manager: X509TrustManager,
    chain: Array<X509Certificate>,
    keyExchange: String,
    serverName: String,
): List<X509Certificate> = builtPath(manager, chain)
