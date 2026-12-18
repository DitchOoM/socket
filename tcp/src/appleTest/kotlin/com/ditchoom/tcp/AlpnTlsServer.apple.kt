@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSTemporaryDirectory
import platform.posix.fclose
import platform.posix.fgets
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.pclose
import platform.posix.popen
import platform.posix.remove
import kotlin.random.Random

/**
 * A Node `tls` server in a child process (macOS: Network.framework has no TLS listener this test can give a
 * certificate without the keychain). Node answers an offer it shares nothing with by `no_application_protocol`.
 * It serves one connection, then exits; it exits after 30 s if none comes.
 */
internal actual suspend fun startAlpnTlsServer(
    alpn: ServerAlpn,
    ends: ServerEnds,
): AlpnTlsServer =
    withContext(Dispatchers.IO) {
        val script = "${NSTemporaryDirectory()}alpn-tls-server-${Random.nextLong().toULong()}.js"
        val file = fopen(script, "w") ?: error("cannot write $script")
        fputs(nodeServer(alpn, ends), file)
        fclose(file)
        val child = popen("'${NodeExecutable.required()}' '$script' 2>&1", "r") ?: error("popen(node) failed")
        val line =
            memScoped {
                val chars = allocArray<ByteVar>(LINE)
                fgets(chars, LINE, child)?.toKString()
            }
        val port = line?.trim()?.toIntOrNull()
        if (port == null) {
            pclose(child)
            remove(script)
            error("node did not start a TLS server (is node on PATH?): $line")
        }
        object : AlpnTlsServer {
            override val port: Int = port

            override suspend fun close() {
                withContext(Dispatchers.IO) {
                    pclose(child)
                    remove(script)
                }
            }
        }
    }

private const val LINE = 512

private fun nodeServer(
    alpn: ServerAlpn,
    ends: ServerEnds,
): String {
    val answer =
        when (ends) {
            ServerEnds.AfterTheClient ->
                "peer.on('data', (chunk) => peer.write(chunk)); peer.on('end', () => peer.end('$TLS_SERVER_TRAILER'));"
            ServerEnds.AfterTheFirstEcho -> "peer.once('data', (chunk) => peer.end(chunk)); peer.on('end', () => peer.end());"
        }
    val protocols =
        when (alpn) {
            is ServerAlpn.Supports -> ", ALPNProtocols: [" + alpn.protocols.joinToString { "'$it'" } + "]"
            ServerAlpn.Absent -> ""
        }
    return """
        const tls = require('tls');
        const server = tls.createServer(
            { key: `${AlpnTestCertificate.KEY_PEM}`, cert: `${AlpnTestCertificate.CERT_PEM}`, allowHalfOpen: true$protocols },
            (peer) => {
                peer.on('error', () => {});
                $answer
            });
        server.on('tlsClientError', () => {});
        server.once('connection', () => server.close());
        server.listen(0, '127.0.0.1', () => console.log(server.address().port));
        setTimeout(() => process.exit(0), 30000).unref();
        """.trimIndent()
}

internal actual val tlsWriteShutdown: WriteShutdown = WriteShutdown.Unsupported

internal actual val tlsTruncation: TlsTruncation = TlsTruncation.LooksLikeAnEnd

internal actual val identitiesArePkcs12Only: Boolean = true

/** Whether closing a server ends the connections it accepted: Node destroys them with the server, every other platform keeps them. */
internal actual val serverCloseEndsAccepted: Boolean = false
