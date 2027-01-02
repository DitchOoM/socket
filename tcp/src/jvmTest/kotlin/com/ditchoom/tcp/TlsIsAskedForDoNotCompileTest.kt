package com.ditchoom.tcp

import kotlin.test.Test
import kotlin.test.assertIs

/**
 * The proofs that clear text is never what a forgotten argument means: `tls` is the second argument of every TCP open and bind, and it has
 * no default, so a call without it does not compile, and neither does a config where the TLS setting belongs. Each refusal has a control that
 * compiles, so a refusal is the missing argument's and not a typo's.
 */
class TlsIsAskedForDoNotCompileTest {
    private val prelude =
        "package probe\nimport com.ditchoom.address.*\nimport com.ditchoom.tcp.*\nimport com.ditchoom.transport.*\n" +
            "import com.ditchoom.outcome.*\nimport com.ditchoom.sansio.*\nimport kotlin.time.Duration.Companion.seconds\n"

    private fun compiles(body: String) {
        val r = CompileProbe.compile(prelude + body)
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    private fun refused(body: String) {
        assertIs<CompileProbe.Result.Refused>(CompileProbe.compile(prelude + body))
    }

    @Test
    fun theControlsCompile() {
        compiles("suspend fun f() = connectTcp(Dial(\"h\", 1), ClientTls.Plaintext) { }\n")
        compiles("suspend fun f() = connectTcp(Dial(\"h\", 1), TlsConfig.Default) { }\n")
        compiles("suspend fun f() = connectTcp(Dial(\"h\", 1), TlsConfig.Default, config = TransportConfig.Default) { }\n")
        compiles("suspend fun f(owner: ConnectionScope) = owner.connectTcp(Dial(\"h\", 1), ClientTls.Plaintext)\n")
        compiles("suspend fun f() = bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext) { }\n")
        compiles("suspend fun f(owner: ConnectionScope) = owner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext)\n")
        compiles(
            "@ExperimentalSansIoApi fun f() = TcpConnection.transport(Dial(\"h\", 1), ClientTls.Plaintext, config = TransportConfig.Default)\n",
        )
        compiles("suspend fun f(c: TcpConnection): ShutdownReport = c.close(5.seconds)\n")
        compiles("suspend fun f(c: TcpConnection) = c.close(kotlin.time.Duration.INFINITE)\n")
        compiles("fun f(c: TcpConnection) = c.abort()\n")
    }

    @Test
    fun aConnectWithoutTlsDoesNotCompile() {
        refused("suspend fun f() = connectTcp(Dial(\"h\", 1)) { }\n")
        refused("suspend fun f(owner: ConnectionScope) = owner.connectTcp(Dial(\"h\", 1))\n")
        refused("suspend fun f() = connectTcp(Dial(\"h\", 1), config = TransportConfig.Default) { }\n")
        refused("suspend fun f() = connectTcp(Dial(\"h\", 1), options = TcpOptions.Default) { }\n")
    }

    @Test
    fun aBindWithoutTlsDoesNotCompile() {
        refused("suspend fun f() = bindTcp(BindTo.loopback(LocalPort.Ephemeral)) { }\n")
        refused("suspend fun f(owner: ConnectionScope) = owner.bindTcp(BindTo.loopback(LocalPort.Ephemeral))\n")
        refused("suspend fun f() = bindTcp(BindTo.loopback(LocalPort.Ephemeral), backlog = Backlog.OsDefault) { }\n")
    }

    @Test
    fun aTransportWithoutTlsDoesNotCompile() {
        refused("@ExperimentalSansIoApi fun f() = TcpConnection.transport(Dial(\"h\", 1), config = TransportConfig.Default)\n")
        refused("@ExperimentalSansIoApi fun f() = TcpConnection.transport(Dial(\"h\", 1))\n")
    }

    /** The old second place was the config: it is the TLS setting now, so a config given by position is a type error. */
    @Test
    fun aConfigWhereTheTlsBelongsDoesNotCompile() {
        refused("suspend fun f() = connectTcp(Dial(\"h\", 1), TransportConfig.Default) { }\n")
        refused("suspend fun f() = bindTcp(BindTo.loopback(LocalPort.Ephemeral), TransportConfig.Default) { }\n")
        refused("@ExperimentalSansIoApi fun f() = TcpConnection.transport(Dial(\"h\", 1), TransportConfig.Default)\n")
    }

    /** A TCP connection closes by waiting ([close] with a limit), at once ([close]) or by cutting ([abort]); there is no `Shutdown` to pass. */
    @Test
    fun aTcpConnectionTakesNoShutdown() {
        refused("suspend fun f(c: TcpConnection) = c.close(Shutdown.Graceful())\n")
        refused("suspend fun f(c: TcpConnection) = c.close(Shutdown.Immediate)\n")
    }
}
