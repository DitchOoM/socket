@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TlsVersion
import com.ditchoom.trusttable.TABLE_HOST
import com.ditchoom.trusttable.TableAnswer
import com.ditchoom.trusttable.TableIdentity
import com.ditchoom.trusttable.TrustTableEngine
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
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * TLS over TCP on Apple in the table of server checks, against Node servers in child processes: OpenSSL sends any list of certificates, linked or
 * not, keeps its sessions by id and offers tickets, and counts the client certificates it was shown.
 */
internal class NodeTableEngine(
    private val version: TlsVersion,
    private val presentsAClientCertificate: Boolean = false,
) : TrustTableEngine {
    /** The connections that were handed over, and those on which the server saw a client's certificate. */
    var opened = 0
        private set
    var clientCertificatesSeen = 0
        private set

    override suspend fun serving(
        identity: TableIdentity,
        block: suspend (port: Int) -> Unit,
    ) = withTableServer(version, identity, asksForACertificate = presentsAClientCertificate) { server ->
        block(server.port)
        clientCertificatesSeen += server.clientCertificatesSeen()
    }

    override suspend fun dial(
        port: Int,
        check: CertificateCheck,
    ): TableAnswer {
        val tls = TlsConfig.Default.withCertificateCheck(check)
        val config = anyNameIsLoopback(if (presentsAClientCertificate) tls.withClientIdentity(testServerIdentity()) else tls)
        // A byte each way, so that the server is past the client's certificate.
        return connectTcp(Dial(TABLE_HOST, port), config) {
            write { writeText("h") }.orThrow()
            check(readString(deadline = 10.seconds) in listOf("${HandshakeSeen.Full}", "${HandshakeSeen.Resumed}"))
        }.fold({
            opened++
            TableAnswer.Opens
        }, { if (it is Untrusted) TableAnswer.of(it.why) else fail("$check: $it") })
    }
}

internal class RunningTableServer(
    /** Its TLS port on 127.0.0.1. It answers the first bytes with a [HandshakeSeen]. */
    val port: Int,
    private val controlPort: Int,
) {
    /** On how many finished handshakes so far it saw a client's certificate. */
    suspend fun clientCertificatesSeen(): Int =
        connectTcp(Dial("127.0.0.1", controlPort), anyNameIsLoopback(TlsConfig.Default).let { TcpConfig.client(it.transport) }) {
            readString(deadline = 10.seconds).toInt()
        }.fold({ it }, { fail("the server's count: $it") })
}

/** One Node TLS server that presents [identity]. It exits by itself after [SERVER_LIFE_SECONDS]. */
internal suspend fun withTableServer(
    version: TlsVersion,
    identity: TableIdentity,
    asksForACertificate: Boolean = false,
    block: suspend (RunningTableServer) -> Unit,
) {
    val script = "${NSTemporaryDirectory()}table-tls-server-${Random.nextLong().toULong()}.js"
    val (child, numbers) =
        withContext(Dispatchers.IO) {
            val file = fopen(script, "w") ?: error("cannot write $script")
            fputs(nodeTableServer(version, identity, asksForACertificate), file)
            fclose(file)
            val child = popen("exec '${NodeExecutable.required()}' '$script' 2>&1", "r") ?: error("popen(node) failed")
            val line = memScoped { fgets(allocArray<ByteVar>(LINE), LINE, child)?.toKString() }.orEmpty().trim()
            val numbers = line.split(' ').mapNotNull { it.toIntOrNull() }
            if (numbers.size != 3) {
                pclose(child)
                remove(script)
                error("node did not start a TLS server: $line")
            }
            child to numbers
        }
    try {
        block(RunningTableServer(numbers[1], numbers[2]))
    } finally {
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            kill(numbers[0], SIGTERM)
            pclose(child)
            remove(script)
        }
    }
}

private const val LINE = 512
private const val SERVER_LIFE_SECONDS = 240

private fun nodeTableServer(
    version: TlsVersion,
    identity: TableIdentity,
    asksForACertificate: Boolean,
): String {
    val protocol = if (version == TlsVersion.Tls13) "TLSv1.3" else "TLSv1.2"
    return """
        const tls = require('tls'), net = require('net'), held = {};
        let seen = 0;
        const server = tls.createServer(
            { key: `${identity.keyPem}`, cert: `${identity.chainPem}`,
              minVersion: '$protocol', maxVersion: '$protocol', requestCert: $asksForACertificate, rejectUnauthorized: false },
            (peer) => {
                if ($asksForACertificate && peer.getPeerCertificate().subject) seen++;
                peer.on('error', () => {});
                peer.once('data', () => peer.write(peer.isSessionReused() ? '${HandshakeSeen.Resumed}' : '${HandshakeSeen.Full}'));
            });
        server.on('tlsClientError', () => {});
        server.on('newSession', (id, session, done) => { held[id.toString('hex')] = session; done(); });
        server.on('resumeSession', (id, done) => done(null, held[id.toString('hex')] || null));
        const control = net.createServer((asker) => { asker.on('error', () => {}); asker.end(String(seen)); });
        server.listen(0, '127.0.0.1', () => control.listen(0, '127.0.0.1', () =>
            console.log(process.pid + ' ' + server.address().port + ' ' + control.address().port)));
        setTimeout(() => process.exit(0), ${SERVER_LIFE_SECONDS}000);
        """.trimIndent()
}
