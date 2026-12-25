@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.tls.TlsVersion
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSTemporaryDirectory
import platform.posix.SIGTERM
import platform.posix.fclose
import platform.posix.fgets
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.kill
import platform.posix.pclose
import platform.posix.popen
import platform.posix.remove
import kotlin.random.Random

internal actual suspend fun startSessionTlsServer(
    version: TlsVersion,
    alpn: List<String>,
): SessionTlsServer = startSessionTlsServer(version, alpn, SessionsHeld.InTickets)

/** Where a TLS 1.2 server keeps its sessions (TLS 1.3 has tickets only). */
internal enum class SessionsHeld { InTickets, ByTheServer }

/** One Node TLS server in a child process presenting [certificate], fed by two listeners. It exits by itself after 60 s. */
internal suspend fun startSessionTlsServer(
    version: TlsVersion,
    alpn: List<String>,
    held: SessionsHeld,
    certificate: TestCertificate = TestCertificate(AlpnTestCertificate.CERT_PEM, AlpnTestCertificate.KEY_PEM),
): SessionTlsServer =
    withContext(Dispatchers.IO) {
        val script = "${NSTemporaryDirectory()}session-tls-server-${Random.nextLong().toULong()}.js"
        val file = fopen(script, "w") ?: error("cannot write $script")
        fputs(nodeSessionServer(version, alpn, held, certificate), file)
        fclose(file)
        val child = popen("exec '${NodeExecutable.required()}' '$script' 2>&1", "r") ?: error("popen(node) failed")
        val line =
            memScoped {
                val chars = allocArray<ByteVar>(LINE)
                fgets(chars, LINE, child)?.toKString()
            }
        val numbers =
            line
                .orEmpty()
                .trim()
                .split(' ')
                .mapNotNull { it.toIntOrNull() }
        if (numbers.size != 3) {
            pclose(child)
            remove(script)
            error("node did not start a TLS server (is node on PATH?): $line")
        }
        object : SessionTlsServer {
            override val port: Int = numbers[1]
            override val otherPort: Int = numbers[2]

            override suspend fun close() {
                withContext(Dispatchers.IO) {
                    kill(numbers[0], SIGTERM)
                    pclose(child)
                    remove(script)
                }
            }
        }
    }

private const val LINE = 512

private fun nodeSessionServer(
    version: TlsVersion,
    alpn: List<String>,
    held: SessionsHeld,
    certificate: TestCertificate,
): String {
    val protocol = if (version == TlsVersion.Tls13) "TLSv1.3" else "TLSv1.2"
    val protocols = if (alpn.isEmpty()) "" else ", ALPNProtocols: [" + alpn.joinToString { "'$it'" } + "]"
    val noTickets = if (held == SessionsHeld.ByTheServer) ", secureOptions: require('constants').SSL_OP_NO_TICKET" else ""
    val byId =
        if (held == SessionsHeld.ByTheServer) {
            "server.on('newSession', (id, session, done) => { held[id.toString('hex')] = session; done(); });" +
                "server.on('resumeSession', (id, done) => done(null, held[id.toString('hex')] || null));"
        } else {
            ""
        }
    return """
        const tls = require('tls'), net = require('net'), held = {};
        const server = tls.createServer(
            { key: `${certificate.keyPem}`, cert: `${certificate.certPem}`,
              minVersion: '$protocol', maxVersion: '$protocol'$protocols$noTickets },
            (peer) => {
                peer.on('error', () => {});
                peer.once('data', () => peer.write(peer.isSessionReused() ? '${HandshakeSeen.Resumed}' : '${HandshakeSeen.Full}'));
            });
        server.on('tlsClientError', () => {});
        $byId
        const listen = (then) => {
            const listener = net.createServer((socket) => { socket.on('error', () => {}); server.emit('connection', socket); });
            listener.listen(0, '127.0.0.1', () => then(listener.address().port));
        };
        listen((one) => listen((two) => console.log(process.pid + ' ' + one + ' ' + two)));
        setTimeout(() => process.exit(0), 60000);
        """.trimIndent()
}

/**
 * Network.framework keeps the sessions itself, and offers each once. It resumes TLS 1.3 only on a connection that may send
 * early data, which nothing in the SDK's headers turns on for TLS over TCP without sending some.
 */
internal actual fun reconnectsOver(version: TlsVersion): Reconnects =
    if (version == TlsVersion.Tls13) Reconnects.NotResumed else Reconnects.ResumedEverySecondTime

/** Network.framework checks the certificate against the name as given. */
internal actual fun underscoreNameCheckedBy(): UnderscoreName = UnderscoreName.CheckedAsAnyOther
