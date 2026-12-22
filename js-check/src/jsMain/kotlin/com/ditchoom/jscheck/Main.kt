@file:OptIn(
    DelicateCoroutinesApi::class,
    InternalSocketApi::class,
    InternalIoApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalDatagramApi::class,
)

package com.ditchoom.jscheck

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.write
import com.ditchoom.network.listNetworkInterfaces
import com.ditchoom.outcome.fold
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.readString
import com.ditchoom.udp.bindUdp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/**
 * The library's Node code, run from the module kind this build was compiled to (ES module or CommonJS): one call through each place
 * that used to read Node's modules with `require`. A line `ok <name>` or `FAILED <name>: <why>` for each; the exit code is the count of
 * failures, so a check that cannot run is not a pass.
 */
fun main() {
    GlobalScope.launch {
        var failed = 0

        suspend fun step(
            name: String,
            body: suspend () -> Unit,
        ) {
            try {
                withTimeout(20.seconds) { body() }
                println("ok $name")
            } catch (e: Throwable) {
                failed++
                println("FAILED $name: ${e.asDynamic().name}: ${e.message}")
            }
        }

        // tls, dns (the name "localhost" is looked up by the library), fs (the roots Node reads), net: a TLS connection whose certificate chain
        // the client checks against NODE_EXTRA_CA_CERTS and whose name it checks against the certificate.
        step("a TLS connection to a trusted server, by name") {
            val fs = nodeModule("fs")
            val options: dynamic = js("({})")
            options.cert = fs.readFileSync(env("JS_CHECK_CERT"), "utf8")
            options.key = fs.readFileSync(env("JS_CHECK_KEY"), "utf8")
            val server: dynamic =
                nodeModule("tls").createServer(options) { peer: dynamic ->
                    peer.on("error") { _: dynamic -> }
                    peer.on("data") { data: dynamic -> peer.write(data) }
                }
            val listening = CompletableDeferred<Int>()
            server.listen(0, "127.0.0.1") { listening.complete((server.address().port as Number).toInt()) }
            val port = listening.await()
            try {
                var heard = ""
                connectTcp(Dial("localhost", port), TcpConfig.client(TransportConfig.Default, tls = TlsConfig.Default)) {
                    write { writeText("hello") }
                    heard = readString(deadline = 5.seconds)
                }.fold({ }, { error("no connection: $it") })
                require(heard == "hello") { "the server echoed '$heard'" }
            } finally {
                server.close()
            }
        }

        // os: the interface list.
        step("the network interfaces are listed") {
            require(listNetworkInterfaces().isNotEmpty()) { "no interface listed" }
        }

        // dgram: a UDP channel bound on the loopback.
        step("a UDP channel binds") {
            com.ditchoom.udp
                .bindUdp(BindTo.loopback(LocalPort.Ephemeral)) { }
                .fold({ }, { error("not bound: $it") })
        }

        println(if (failed == 0) "all checks passed" else "$failed check(s) failed")
        nodeModule("process").exit(failed)
    }
}

private fun env(name: String): String = js("process.env[name]") as String
