package com.ditchoom.http.okhttp

import com.ditchoom.http.client.HttpClient
import okhttp3.OkHttpClient

/**
 * This OkHttp client with its network calls sent through [http]: an app that uses OkHttp, and so Retrofit, Coil or Apollo, keeps its code
 * and changes one line.
 *
 * ```kotlin given="okHttp: OkHttpClient, http: HttpClient"
 * val client = okHttp.over(http)                                    // the one line; read "What cannot be seen" below first
 * val retrofit = Retrofit.Builder().client(client).baseUrl("https://api.example.com/").build()
 * ```
 *
 * What comes back is an [OkHttpClient] like the one it was made from: every [okhttp3.Call.Factory] and `WebSocket.Factory` consumer takes it.
 * The adapter is the last application interceptor of that client, so its other application interceptors, cookie jar, authenticator,
 * [okhttp3.EventListener], [okhttp3.Call.timeout] and `cancel` go on working, and the interceptors added to [okhttp3.OkHttpClient.Builder]
 * after this call cannot be reached: call `over` last. The module's documentation has the whole table ("What an app keeps").
 *
 * A client rebuilt from the result (`newBuilder()`) keeps the adapter, and loses what only the adapter could see: its network interceptors never
 * run, its `connectionSpecs` and `protocols` are those the adapter took at `over` (a later `protocols(...)` or `connectionSpecs(...)` is not
 * carried out), and every interceptor added after the adapter is never reached. Nothing of this can be looked at for a call without OkHttp's
 * internal classes, so none of it is refused: set all of it before `over`. A subclass of [OkHttpClient] is refused, because a `newCall` that
 * it overrides would be lost.
 *
 * A setting that says who is talked to or what is trusted, and that the HTTP client cannot carry out, is refused and never left out:
 *
 * | The OkHttp client's | Here |
 * |---|---|
 * | `certificatePinner`, `hostnameVerifier`, `dns`, `socketFactory`, `cache`, network interceptors | refused when set |
 * | `sslSocketFactory` | refused unless it is the platform's, with the platform's roots |
 * | `connectionSpecs` | `MODERN_TLS` and `CLEARTEXT` are carried out: without `CLEARTEXT` an `http` request fails, a redirect's too; others are refused |
 * | `proxy` | refused, but for `Proxy.NO_PROXY` |
 * | `proxySelector` | asked for each request: one that must go by a proxy fails, and is not sent directly |
 * | Android's network security policy | asked for each `http` request, a redirect's too, as OkHttp does |
 * | `retryOnConnectionFailure(false)` | a request the server may have read is not sent again |
 * | pool, `connectTimeout`, `fastFallback`, pings | the HTTP client's own ([com.ditchoom.http.client.HttpSettings]) |
 *
 * An interceptor can change most of these for one call: they are looked at again there, and that call fails with an [java.io.IOException]. A
 * socket factory is looked at for its TLS versions too: an `SSLContext` that enables other protocols than the platform's is refused.
 *
 * **What cannot be seen** (and is therefore not refused): a client certificate, a revocation check, or a pinning trust manager that sits
 * inside an `SSLContext` that has the platform's roots, and a factory with such a trust manager inside that is given the platform's own trust
 * manager as its second argument (`sslSocketFactory(pinning, platformTrust)`). Give a client certificate to `HttpSettings.withTls`, and do
 * not use `over` for a client that relies on a pin or a revocation check of this kind: keep those calls on the OkHttp client without `over`.
 *
 * Calls are made as OkHttp makes them: `execute` blocks its caller and nothing else, and on Android's main thread it throws
 * `NetworkOnMainThreadException`, as OkHttp's does; `enqueue` runs on the client's own dispatcher, so a call made from a main thread
 * blocks no one but the dispatcher's thread. The call timeout also ends a wait for a free connection of the HTTP client's pool. A response body is read as it arrives and holds the connection back
 * while the app does not read; a request body is written as the app writes it and is never held whole. What a call waits for never needs a
 * thread that callers may hold: `execute` works on `Dispatchers.Default`, `Dispatchers.IO` and executors of any size, all of them full.
 *
 * A request that asks to change its protocol (`Upgrade`, so a `WebSocket`) is sent by OkHttp's own stack, with OkHttp's own connections.
 *
 * Needs OkHttp 5.5 or later at run time; this module never brings OkHttp itself.
 *
 * @param http the client every call is sent through. Its settings decide what OkHttp's do not: pool, versions, TLS, connect limit.
 * @throws IllegalArgumentException when this client is a subclass of [OkHttpClient], or has a setting that would be lost; the message names each.
 */
public fun OkHttpClient.over(http: HttpClient): OkHttpClient = over(http, platformCleartext)

/** As [over], asking [cleartext] in place of the platform's policy. */
internal fun OkHttpClient.over(
    http: HttpClient,
    cleartext: CleartextPolicy,
    mainThread: MainThreadGuard = platformMainThread,
): OkHttpClient {
    if (javaClass != OkHttpClient::class.java) throw SubclassNotCarried(javaClass)
    return newBuilder()
        .addInterceptor(OurHttpInterceptor(http, protocols, CarriedSettings.of(this), cleartext, mainThread))
        .build()
}
