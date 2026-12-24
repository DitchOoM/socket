@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readString
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.invoke
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.pointed
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toLong
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import platform.Network.nw_endpoint_create_host
import platform.Network.nw_proxy_config_add_match_domain
import platform.Network.nw_proxy_config_create_http_connect
import platform.darwin.NSObject
import platform.posix.RTLD_DEFAULT
import platform.posix.dlsym
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * `NW_DEFAULT_PRIVACY_CONTEXT` and the calls that take it, by address: the constant is a block, which Kotlin/Native cannot hold as an
 * object.
 */
private object ProcessContext {
    private val context: COpaquePointer = named("_nw_privacy_context_default_context").reinterpret<COpaquePointerVar>().pointed.value!!

    fun add(proxy: NSObject?) =
        named("nw_privacy_context_add_proxy")
            .reinterpret<CFunction<(COpaquePointer, COpaquePointer?) -> Unit>>()
            .invoke(context, proxy.objcPtr().toLong().toCPointer())

    fun clear() = named("nw_privacy_context_clear_proxies").reinterpret<CFunction<(COpaquePointer) -> Unit>>().invoke(context)

    private fun named(symbol: String): COpaquePointer = dlsym(RTLD_DEFAULT, symbol) ?: error("Network.framework has no $symbol")
}

/** A proxy the app set for the process (`NW_DEFAULT_PRIVACY_CONTEXT`) carries our connections, those with privacy contexts of their own too. */
class AppleProxyTests {
    @Test
    fun aProxyOfTheProcessCarriesAPlainConnection() = proxied(ClientTls.Plaintext)

    @Test
    fun aProxyOfTheProcessCarriesAConnectionThatMakesEveryCheck() = proxied(TlsConfig.Default)

    @Test
    fun aProxyOfTheProcessCarriesAConnectionThatMakesNoCheck() = proxied(TlsConfig.Insecure)

    /** The proxy is asked for the name dialled, says no, and that is all this test needs of it: the name exists nowhere. */
    private fun proxied(tls: ClientTls) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val proxy = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
            val asked = CompletableDeferred<String>()
            val serving =
                launch(Dispatchers.Default) {
                    proxy.serve {
                        val request = readString(deadline = 10.seconds)
                        asked.complete(request.lineSequence().first()).let { }
                    }
                }
            try {
                val config = nw_proxy_config_create_http_connect(nw_endpoint_create_host(LOOPBACK_V4, "${proxy.port.number}"), null)
                // Only this name: nothing else the process dials meanwhile goes to the proxy.
                nw_proxy_config_add_match_domain(config, PROXIED)
                ProcessContext.add(config)
                val refused = dialFailure(PROXIED, 443, TransportConfig.Default.leaked().withConnectTimeout(10.seconds), tls = tls)
                val line = if (asked.isCompleted) asked.await() else fail("the proxy heard nothing; the dial ended with $refused")
                assertEquals("CONNECT $PROXIED:443 HTTP/1.1", line)
            } finally {
                ProcessContext.clear()
                serving.cancelAndJoin()
                proxy.stopAccepting()
            }
        }

    private companion object {
        const val PROXIED = "proxied.test"
    }
}
