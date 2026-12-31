package com.ditchoom.webtransport

import com.ditchoom.outcome.EndCode

/** The browser a page of the interop test is in, with what it does differently from the others on purpose. */
internal sealed interface InteropBrowser {
    /** The codes the server may hear when the page resets or stops a stream with [code]. */
    fun sentFor(code: WebTransportAppErrorCode): Set<WebTransportAppErrorCode>

    /** The codes the page may be told when the server resets or stops a stream with [code]. */
    fun toldOf(code: WebTransportAppErrorCode): Set<EndCode>

    /** What the page's close does to a stream whose finish the page has just answered. */
    val finishAtClose: FinishAtClose

    data object Chrome : InteropBrowser {
        override val finishAtClose get() = FinishAtClose.Arrives

        /** A Chrome with the older constructor of `WebTransportError` has one byte for the code: a larger one arrives as 255, never as 0. */
        override fun sentFor(code: WebTransportAppErrorCode) = setOf(code, WebTransportAppErrorCode(minOf(code.value, 255u)))

        /** Chrome may tell none: when the stream's pipe closes before the notification is there, it drops the code. */
        override fun toldOf(code: WebTransportAppErrorCode) = setOf(code.end, EndCode.None)
    }

    /** WebKit has the W3C's `WebTransportError`, with 32 bits for the code, and hands the peer's code to the page. */
    data object Safari : InteropBrowser {
        /**
         * WebKit answers a finish once the system's network stack took it, not once the peer has it, and its close cancels every stream: one whose
         * finish has not left yet is reset. Its `getStats()` says bytes written for bytes acknowledged, so a page has nothing to wait for.
         */
        override val finishAtClose get() = FinishAtClose.MayBeCut

        override fun sentFor(code: WebTransportAppErrorCode) = setOf(code)

        override fun toldOf(code: WebTransportAppErrorCode) = setOf(code.end)
    }

    companion object {
        /** Chrome's user agent names Safari too, so Chrome is asked for first. */
        fun ofThisPage(): InteropBrowser {
            val agent = pageUserAgent()
            return when {
                "Chrome/" in agent -> Chrome
                "Version/" in agent && "Safari/" in agent -> Safari
                else -> error("a browser nobody has said the behaviour of: $agent")
            }
        }
    }
}

/** What becomes of a finished stream that the close of its session follows at once. */
internal enum class FinishAtClose {
    /** The page answers a finish once the peer has the stream whole, so a close after it cuts nothing. */
    Arrives,

    /** The close may turn the finish into a reset. */
    MayBeCut,
}

// Each is the whole body of its function: that is the only `js(...)` Kotlin/Wasm takes.

internal fun pageUserAgent(): String = js("navigator.userAgent")

internal fun pageIsSecure(): Boolean = js("globalThis.isSecureContext === true")

internal fun pageHasWebTransport(): Boolean = js("typeof globalThis.WebTransport === 'function'")

/** What a red needs to know of the page: its address, and which parts of the interface this browser has. */
internal fun pageFacts(): String =
    js(
        "location.href + ', secure ' + globalThis.isSecureContext + ', visible ' + document.visibilityState + ', WebTransport [' + " +
            "['WebTransport', 'WebTransportError', 'WebTransportDatagramDuplexStream'].map(function (name) { " +
            "var it = globalThis[name]; return name + ': ' + (it ? Object.getOwnPropertyNames(it.prototype).join(' ') : 'none'); }).join('; ') + ']'",
    )
