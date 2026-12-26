package com.ditchoom.http.okhttp

import mockwebserver3.MockResponse
import okhttp3.Cache
import okhttp3.CertificatePinner
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.TlsVersion
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownServiceException
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What the app's client is set to is carried out or refused, never left out; and a client with nothing set is not refused. */
class SettingsTests {
    private val rig = Http1Rig()

    @AfterTest
    fun end() = rig.close()

    private val pins = CertificatePinner.Builder().add("example.com", "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=").build()
    private val anyName = HostnameVerifier { _, _ -> true }
    private val ownDns = Dns { listOf(InetAddress.getByName("127.0.0.1")) }
    private val deadProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1))
    private val otherRoots =
        HandshakeCertificates
            .Builder()
            .addTrustedCertificate(
                HeldCertificate
                    .Builder()
                    .commonName("other")
                    .build()
                    .certificate,
            ).build()

    private val ownSockets =
        object : SocketFactory() {
            override fun createSocket(): Socket = Socket()

            override fun createSocket(
                host: String,
                port: Int,
            ): Socket = createSocket()

            override fun createSocket(
                host: String,
                port: Int,
                localHost: InetAddress,
                localPort: Int,
            ): Socket = createSocket()

            override fun createSocket(
                host: InetAddress,
                port: Int,
            ): Socket = createSocket()

            override fun createSocket(
                address: InetAddress,
                port: Int,
                localAddress: InetAddress,
                localPort: Int,
            ): Socket = createSocket()
        }

    private fun platformTrust(): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        return factory.trustManagers.single() as X509TrustManager
    }

    private fun socketsWith(trust: X509TrustManager): SSLSocketFactory =
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory

    /** An app's own factory around the platform's, as one that chooses TLS versions is. */
    private class Wrapped(
        private val inner: SSLSocketFactory,
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = inner.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = inner.supportedCipherSuites

        override fun createSocket(
            s: Socket,
            host: String,
            port: Int,
            autoClose: Boolean,
        ): Socket = inner.createSocket(s, host, port, autoClose)

        override fun createSocket(
            host: String,
            port: Int,
        ): Socket = inner.createSocket(host, port)

        override fun createSocket(
            host: String,
            port: Int,
            localHost: InetAddress,
            localPort: Int,
        ): Socket = inner.createSocket(host, port, localHost, localPort)

        override fun createSocket(
            host: InetAddress,
            port: Int,
        ): Socket = inner.createSocket(host, port)

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int,
        ): Socket = inner.createSocket(address, port, localAddress, localPort)
    }

    private fun refused(
        setting: String,
        configure: OkHttpClient.Builder.() -> Unit,
    ) {
        val thrown = assertFailsWith<IllegalArgumentException>(setting) { http1(configure).over(rig.http) }
        assertContains(thrown.message.orEmpty(), setting)
    }

    private val server by lazy { rig.mock { MockResponse.Builder().body("ok").build() } }

    private fun carried(configure: OkHttpClient.Builder.() -> Unit) =
        assertEquals("ok", http1(configure).over(rig.http).text(get(server.url("/").toString())))

    @Test
    fun aClientWithNothingSetIsTakenHoweverItWasMade() {
        for (client in listOf(
            OkHttpClient(),
            OkHttpClient.Builder().build(),
            OkHttpClient().newBuilder().build(),
            OkHttpClient().over(rig.http).newBuilder().build(),
        )) {
            assertEquals("ok", client.over(rig.http).text(get(server.url("/").toString())))
        }
    }

    @Test
    fun tuningIsNoReasonToRefuse() =
        carried {
            connectTimeout(3, TimeUnit.SECONDS)
            readTimeout(20, TimeUnit.SECONDS)
            pingInterval(5, TimeUnit.SECONDS)
            connectionPool(okhttp3.ConnectionPool(2, 1, TimeUnit.MINUTES))
            dispatcher(okhttp3.Dispatcher())
            fastFallback(false)
        }

    @Test
    fun whatIsSetToOkHttpsOwnDefaultIsTaken() =
        carried {
            val trust = platformTrust()
            sslSocketFactory(socketsWith(trust), trust)
            hostnameVerifier(OkHttpClient().hostnameVerifier)
            dns(Dns.SYSTEM)
            socketFactory(SocketFactory.getDefault())
            certificatePinner(CertificatePinner.DEFAULT)
            connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT))
            proxy(Proxy.NO_PROXY)
        }

    @Test
    fun pinsAreRefused() = refused("certificatePinner") { certificatePinner(pins) }

    @Test
    fun aVerifierOfItsOwnIsRefused() = refused("hostnameVerifier") { hostnameVerifier(anyName) }

    @Test
    fun otherRootsAreRefused() = refused("sslSocketFactory") { sslSocketFactory(otherRoots.sslSocketFactory(), otherRoots.trustManager) }

    @Test
    fun aTrustManagerOfTheAppsOwnClassIsRefused() =
        refused("sslSocketFactory") {
            val own = object : X509TrustManager by platformTrust() {}
            sslSocketFactory(socketsWith(own), own)
        }

    @Test
    fun aSocketFactoryOfTheAppsOwnClassIsRefusedThoughItTrustsWhatThePlatformTrusts() =
        refused("sslSocketFactory") {
            val trust = platformTrust()
            sslSocketFactory(Wrapped(socketsWith(trust)), trust)
        }

    @Test
    fun aProxyDnsSocketsACacheAndNetworkInterceptorsAreRefused() {
        refused("proxy") { proxy(deadProxy) }
        refused("dns") { dns(ownDns) }
        refused("socketFactory") { socketFactory(ownSockets) }
        refused("cache") { cache(Cache(File("build/tmp/never-made"), 1L)) }
        refused("networkInterceptors") { addNetworkInterceptor(Interceptor { it.proceed(it.request()) }) }
    }

    @Test
    fun otherTlsVersionsAreRefused() {
        refused("connectionSpecs") { connectionSpecs(listOf(ConnectionSpec.RESTRICTED_TLS)) }
        refused("connectionSpecs") {
            connectionSpecs(listOf(ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS).tlsVersions(TlsVersion.TLS_1_3).build()))
        }
    }

    @Test
    fun everySettingThatIsLostIsNamedAtOnce() {
        val thrown =
            assertFailsWith<IllegalArgumentException> {
                http1 {
                    certificatePinner(pins)
                    dns(ownDns)
                }.over(rig.http)
            }
        assertContains(thrown.message.orEmpty(), "certificatePinner")
        assertContains(thrown.message.orEmpty(), "dns")
    }

    // ── what an interceptor changes for one call ─────────────────────────────────────────────────────────────────

    private fun refusedOnTheChain(
        setting: String,
        change: Interceptor.Chain.() -> Interceptor.Chain,
    ) {
        val before = server.requestCount
        val client = http1 { addInterceptor(Interceptor { chain -> chain.change().proceed(chain.request()) }) }.over(rig.http)
        val thrown = assertFailsWith<IOException>(setting) { client.text(get(server.url("/").toString())) }
        assertContains(thrown.message.orEmpty(), setting)
        assertEquals(before, server.requestCount, "$setting: nothing was sent")
    }

    @Test
    fun whatAnInterceptorSetsForACallIsLookedAtAgain() {
        refusedOnTheChain("certificatePinner") { withCertificatePinner(pins) }
        refusedOnTheChain("hostnameVerifier") { withHostnameVerifier(anyName) }
        refusedOnTheChain("sslSocketFactory") { withSslSocketFactory(otherRoots.sslSocketFactory(), otherRoots.trustManager) }
        refusedOnTheChain("dns") { withDns(ownDns) }
        refusedOnTheChain("socketFactory") { withSocketFactory(ownSockets) }
        refusedOnTheChain("proxy") { withProxy(deadProxy) }
        refusedOnTheChain("cache") { withCache(Cache(File("build/tmp/never-made"), 1L)) }
    }

    @Test
    fun aCallWhoseInterceptorSetsWhatIsCarriedOutIsSent() {
        val trust = platformTrust()
        val same =
            Interceptor { chain ->
                chain
                    .withReadTimeout(9, TimeUnit.SECONDS)
                    .withProxy(Proxy.NO_PROXY)
                    .withSslSocketFactory(socketsWith(trust), trust)
                    .withRetryOnConnectionFailure(false)
                    .proceed(chain.request())
            }
        carried { addInterceptor(same) }
    }

    @Test
    fun aHalfSetPairOfSocketFactoryAndTrustManagerIsRefusedAndSoIsNoneWhenTheClientHadTls() {
        val trust = platformTrust()
        refusedOnTheChain("sslSocketFactory") { withSslSocketFactory(socketsWith(trust), null) }
        refusedOnTheChain("sslSocketFactory") { withSslSocketFactory(null, trust) }
        refusedOnTheChain("sslSocketFactory") { withSslSocketFactory(null, null) }
    }

    @Test
    fun aSocketFactoryThatEnablesOtherProtocolsThanThePlatformsIsRefused() {
        val trust = platformTrust()
        val only12 = SSLContext.getInstance("TLSv1.2").apply { init(null, arrayOf(trust), null) }.socketFactory
        refused("sslSocketFactory") { sslSocketFactory(only12, trust) }
        refusedOnTheChain("sslSocketFactory") { withSslSocketFactory(only12, trust) }
    }

    @Test
    fun aSubclassOfOkHttpClientIsRefusedForItsNewCallWouldBeLost() {
        val thrown = assertFailsWith<IllegalArgumentException> { object : OkHttpClient() {}.over(rig.http) }
        assertContains(thrown.message.orEmpty(), "newCall")
    }

    @Test
    fun theMainThreadIsToldAtOnceAndEnqueueIsNotAffected() {
        val main =
            java.util.concurrent.atomic
                .AtomicReference<Thread>()
        val guard = MainThreadGuard { if (Thread.currentThread() === main.get()) throw IllegalStateException("on the main thread") }
        val client = http1().over(rig.http, platformCleartext, guard)
        val before = server.requestCount
        main.set(Thread.currentThread())
        assertFailsWith<IllegalStateException> { client.text(get(server.url("/").toString())) }
        assertEquals(before, server.requestCount, "nothing was sent")
        val done = java.util.concurrent.CompletableFuture<String>()
        client.newCall(get(server.url("/").toString())).enqueue(
            object : okhttp3.Callback {
                override fun onFailure(
                    call: okhttp3.Call,
                    e: IOException,
                ) {
                    done.completeExceptionally(e)
                }

                override fun onResponse(
                    call: okhttp3.Call,
                    response: okhttp3.Response,
                ) {
                    done.complete(response.use { it.body.string() })
                }
            },
        )
        assertEquals("ok", done.get(30, TimeUnit.SECONDS))
    }

    @Test
    fun whatToDoIsInTheMessagesOfTheProxyAndOfTheNetworkInterceptors() {
        val network =
            assertFailsWith<IllegalArgumentException> {
                http1 {
                    addNetworkInterceptor(
                        Interceptor { it.proceed(it.request()) },
                    )
                }.over(rig.http)
            }
        assertContains(network.message.orEmpty(), "without over()")
        assertContains(network.message.orEmpty(), "OpenTelemetry")
        val proxy =
            assertFailsWith<IOException> {
                http1 {
                    proxySelector(
                        Selector(listOf(deadProxy)),
                    )
                }.over(rig.http).text(get(server.url("/").toString()))
            }
        assertContains(proxy.message.orEmpty(), "without over()")
    }

    @Test
    fun pinsAddedToTheAdaptedClientAreRefusedByItsCalls() {
        val client =
            http1()
                .over(rig.http)
                .newBuilder()
                .certificatePinner(pins)
                .build()
        assertContains(assertFailsWith<IOException> { client.text(get(server.url("/").toString())) }.message.orEmpty(), "certificatePinner")
    }

    // ── where a request may go ───────────────────────────────────────────────────────────────────────────────────

    private class Selector(
        private val answer: List<Proxy>,
    ) : ProxySelector() {
        val asked = CopyOnWriteArrayList<URI>()

        override fun select(uri: URI): List<Proxy> {
            asked += uri
            return answer
        }

        override fun connectFailed(
            uri: URI,
            address: SocketAddress,
            why: IOException,
        ) = Unit
    }

    @Test
    fun aProxySelectorIsAskedAndARequestThatMustGoByAProxyIsNotSentDirectly() {
        val url = server.url("/").toString()
        val direct = Selector(listOf(Proxy.NO_PROXY))
        assertEquals("ok", http1 { proxySelector(direct) }.over(rig.http).text(get(url)))
        assertEquals(1, direct.asked.size)
        assertEquals("ok", http1 { proxySelector(Selector(listOf(deadProxy, Proxy.NO_PROXY))) }.over(rig.http).text(get(url)))
        assertEquals("ok", http1 { proxySelector(Selector(emptyList())) }.over(rig.http).text(get(url)))
        val before = server.requestCount
        val thrown = assertFailsWith<IOException> { http1 { proxySelector(Selector(listOf(deadProxy))) }.over(rig.http).text(get(url)) }
        assertContains(thrown.message.orEmpty(), "proxy")
        assertEquals(before, server.requestCount)
    }

    /** The message of what [client] throws for [url], which must be the class OkHttp throws. */
    private fun unknownService(
        client: OkHttpClient,
        url: String,
    ): String = assertFailsWith<UnknownServiceException> { client.text(get(url)) }.message.orEmpty()

    @Test
    fun withoutCleartextAnHttpRequestIsRefusedAsOkHttpRefusesIt() {
        val client = http1 { connectionSpecs(listOf(ConnectionSpec.MODERN_TLS)) }
        val url = server.url("/").toString()
        assertEquals(unknownService(client, url), unknownService(client.over(rig.http), url))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun withoutTlsAnHttpsRequestIsRefused() {
        val client = http1 { connectionSpecs(listOf(ConnectionSpec.CLEARTEXT)) }.over(rig.http)
        assertEquals("ok", client.text(get(server.url("/").toString())))
        assertEquals("CLEARTEXT-only client", unknownService(client, "https://127.0.0.1:${server.port}/"))
    }

    @Test
    fun priorKnowledgeOfHttp2IsForHttpOnlyAsWithOkHttp() {
        val client = OkHttpClient.Builder().protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE)).build()
        val url = "https://127.0.0.1:${server.port}/"
        assertEquals(unknownService(client, url), unknownService(client.over(rig.http), url))
    }

    @Test
    fun thePlatformsCleartextPolicyIsAskedForEachHopARedirectsToo() {
        val end = rig.mock { MockResponse.Builder().body("reached").build() }
        val start =
            rig.mock {
                MockResponse
                    .Builder()
                    .code(302)
                    .addHeader("Location", "http://localhost:${end.port}/end")
                    .build()
            }
        val asked = CopyOnWriteArrayList<String>()
        val policy =
            CleartextPolicy { host ->
                asked += host
                host != "localhost"
            }
        val client = http1().over(rig.http, policy)
        assertEquals("ok", client.text(get("http://127.0.0.1:${server.port}/")))
        asked.clear()
        assertEquals(
            "CLEARTEXT communication to localhost not permitted by network security policy",
            unknownService(client, "http://127.0.0.1:${start.port}/"),
        )
        assertEquals(listOf("127.0.0.1", "localhost"), asked)
        assertEquals(0, end.requestCount, "the refused hop was not sent")
    }
}
