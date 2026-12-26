package com.ditchoom.http.okhttp

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Versions
import com.ditchoom.http.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response

/**
 * The last application interceptor of an [okhttp3.OkHttpClient] made by [over]: it answers every call itself, from the HTTP client, and
 * never calls `proceed`; except for a request that asks to change its protocol, which OkHttp's own stack carries.
 */
internal class OurHttpInterceptor(
    private val http: HttpClient,
    private val protocols: List<Protocol>,
    private val settings: CarriedSettings,
    cleartext: CleartextPolicy = platformCleartext,
    private val mainThread: MainThreadGuard = platformMainThread,
) : Interceptor {
    /** What OkHttp's `protocols` say, as the versions a request may use; the settings of the HTTP client for the default pair. */
    private val versions: VersionChoice =
        when {
            Protocol.H2_PRIOR_KNOWLEDGE in protocols -> VersionChoice.Only(Versions.Only(HttpVersion.Http2))
            protocols == listOf(Protocol.HTTP_1_1) -> VersionChoice.Only(Versions.Only(HttpVersion.Http11))
            else -> VersionChoice.Settings
        }

    private val routes = RouteCheck(settings.schemes, protocols, cleartext)

    private val scope = CoroutineScope(SupervisorJob() + callThreads)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        // A WebSocket, or any other change of protocol: a call is a request and its answer, and the protocol that takes over is another module's.
        if (request.header("Upgrade") != null) return chain.proceed(request)
        mainThread.check()
        settings.verify(chain)
        return Hops(http, scope, versions, protocols, routes, chain).run()
    }
}
