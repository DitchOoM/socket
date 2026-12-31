@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.tls.TlsVersion
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSTemporaryDirectory
import platform.posix.FILE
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

/** A Node TLS server in a child process, which prints one line for each connection that ended. It exits by itself after 60 s. */
internal actual suspend fun startAskingTlsServer(version: TlsVersion): AskingTlsServer =
    withContext(Dispatchers.IO) {
        val script = "${NSTemporaryDirectory()}asking-tls-server-${Random.nextLong().toULong()}.js"
        val file = fopen(script, "w") ?: error("cannot write $script")
        fputs(nodeAskingServer(version, CompliantTestCertificate.made), file)
        fclose(file)
        val child = popen("exec '${NodeExecutable.required()}' '$script' 2>&1", "r") ?: error("popen(node) failed")
        val line = lineOf(child)
        val numbers = line.orEmpty().split(' ').mapNotNull { it.toIntOrNull() }
        if (numbers.size != 2) {
            pclose(child)
            remove(script)
            error("node did not start a TLS server (is node on PATH?): $line")
        }
        object : AskingTlsServer {
            override val port: Int = numbers[1]

            override suspend fun nextEnded(): ClientCertificateSeen =
                withContext(Dispatchers.IO) { ClientCertificateSeen.valueOf(lineOf(child) ?: error("the server is gone")) }

            override suspend fun close() {
                withContext(Dispatchers.IO) {
                    kill(numbers[0], SIGTERM)
                    pclose(child)
                    remove(script)
                }
            }
        }
    }

internal actual val clientCertificateOver: ClientCertificateOver = ClientCertificateOver.Tls12AndTls13

/** The next line [child] prints, or null at its end. */
private fun lineOf(child: CPointer<FILE>): String? = memScoped { fgets(allocArray<ByteVar>(LINE), LINE, child)?.toKString()?.trim() }

private const val LINE = 512

private fun nodeAskingServer(
    version: TlsVersion,
    certificate: TestCertificate,
): String {
    val protocol = if (version == TlsVersion.Tls13) "TLSv1.3" else "TLSv1.2"
    return """
        const presented = new Set();
        const server = require('tls').createServer(
            { key: `${certificate.keyPem}`, cert: `${certificate.certPem}`,
              minVersion: '$protocol', maxVersion: '$protocol', requestCert: true, rejectUnauthorized: false },
            (peer) => {
                if (peer.getPeerCertificate().subject) presented.add(peer.remotePort);
                peer.on('error', () => {});
                peer.once('data', () => peer.write('${HandshakeSeen.Full}'));
            });
        server.on('tlsClientError', () => {});
        server.on('connection', (connection) => {
            const port = connection.remotePort;
            connection.on('close', () => console.log(
                presented.delete(port) ? '${ClientCertificateSeen.Presented}' : '${ClientCertificateSeen.None}'));
        });
        server.listen(0, '127.0.0.1', () => console.log(process.pid + ' ' + server.address().port));
        setTimeout(() => process.exit(0), 60000);
        """.trimIndent()
}
