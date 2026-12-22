package com.ditchoom.tcp

import android.os.Build
import javax.net.ssl.SSLEngine

/**
 * The public ALPN API from Android API 29. API 28 (our minimum) has it only in the platform Conscrypt's hidden `Conscrypt` class,
 * reached by reflection as OkHttp does; where that is missing or the hidden-API policy blocks it, nothing is offered and the
 * handshake reports ProtocolNegotiation.UnsupportedByPlatform. The one reflective call left in this library: it can go with
 * API 28.
 */
internal actual fun alpnOfThisRuntime(): EngineAlpn =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) EngineAlpn.Standard else hiddenConscryptAlpn()

private fun hiddenConscryptAlpn(): EngineAlpn =
    try {
        val conscrypt = Class.forName("com.android.org.conscrypt.Conscrypt")
        val set = conscrypt.getMethod("setApplicationProtocols", SSLEngine::class.java, Array<String>::class.java)
        val get = conscrypt.getMethod("getApplicationProtocol", SSLEngine::class.java)
        EngineAlpn.Hidden(
            setProtocols = { engine, names -> set.invoke(null, engine, names) },
            getProtocol = { engine -> get.invoke(null, engine) as String? },
        )
    } catch (_: ReflectiveOperationException) {
        EngineAlpn.Absent // Absent, or hidden by the hidden-API policy (which answers NoSuchMethodException).
    } catch (_: LinkageError) {
        EngineAlpn.Absent
    } catch (_: SecurityException) {
        EngineAlpn.Absent
    }
