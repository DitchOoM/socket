package com.ditchoom.webtransport

import com.ditchoom.http.Url
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame

/**
 * Public-API surface smoke test for the browser WebTransport provider on JS/wasmJs, compiled into both
 * jsTest and wasmJsTest from the non-gated `src/browserSmoke` dir.
 *
 * Runs on the **node** test tasks only (jsNodeTest / wasmJsNodeTest): the module's browser test tasks
 * stay Chrome-gated by design (a default CI `check` must never require Chrome — see the module build),
 * so this class is excluded from them. The real browser end-to-end coverage lives in
 * [BrowserWebTransportInteropTest] (opt-in `-PwtBrowserInterop`, real headless Chrome). Construction is
 * runtime-agnostic — the browser actual builds its provider without touching the platform `WebTransport`
 * global — so node validates the surface fully without a server or Chrome.
 *
 * It pins the consumer-visible contract that otherwise had zero non-opt-in coverage: [connectWebTransport] resolves on JS/wasmJs in
 * its three forms (the expect/actual is wired), and there is no held-connection surface to reach: the browser pools connections
 * internally and exposes none.
 */
class WebTransportSurfaceSmokeTest {
    @Test
    fun connectWebTransport_resolvesOnBrowserTargetsInItsThreeForms() {
        val plain: suspend ConnectionScope.(
            Url.Https,
        ) -> Outcome<WebTransportSession, Failure> = { connectWebTransport(BrowserWebTransport(), it) }
        val onOwner: suspend ConnectionScope.(Url.Https) -> Outcome<Unit, Failure> = { connectWebTransport(BrowserWebTransport(), it) { } }
        val ownOwner: suspend (Url.Https) -> Outcome<Unit, Failure> = { connectWebTransport(BrowserWebTransport(), it) { } }
        assertNotNull(plain)
        assertNotNull(onOwner)
        assertNotNull(ownOwner)
    }

    /** A browser does not say which address it dials, so a config with a check is refused, never ignored. */
    @Test
    fun aConfigWithADialCheckDialsNothing() =
        recordedTest {
            val config = TransportConfig.Default.withDialCheck(DialCheck.PublicAddressesOnly)
            val failure =
                connectWebTransport(BrowserWebTransport(), Url.Https("https://example.test/"), config = config) { }
                    .fold({ error("connected") }, { it })
            assertSame(WebTransportFailure.DialCheckNotPossible, assertIs<WebTransportRejected>(failure).failure)
        }
}
