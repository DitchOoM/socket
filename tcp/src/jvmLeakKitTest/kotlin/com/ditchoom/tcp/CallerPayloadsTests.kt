package com.ditchoom.tcp

import com.ditchoom.leakkit.CallerPayloads
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The write ownership tests are only as good as the payload counter under them: these plant the two faults they exist to catch
 * (the library freeing a payload that was only lent to it, and a second free after the caller's own) and want the counter red.
 */
class CallerPayloadsTests {
    private val payloads = CallerPayloads()

    @Test
    fun aPayloadFreedByTheLibraryIsNoLongerTheCallers() {
        val payload = payloads.payload(SIZE)
        payloads.giveBack(payload)
        assertFailsWith<AssertionError> { payloads.assertStillTheCallers("the library freed it", payload, SIZE) }
    }

    @Test
    fun aSecondFreeAfterTheCallersOwnIsSeen() {
        val payload = payloads.payload(SIZE)
        payloads.giveBack(payload)
        runCatching { payloads.giveBack(payload) }
        assertFailsWith<AssertionError> { payloads.assertAllBack("freed twice") }
    }

    @Test
    fun aPayloadNobodyFreedIsStillOut() {
        val payload = payloads.payload(SIZE)
        assertFailsWith<AssertionError> { payloads.assertAllBack("never freed") }
        payloads.giveBack(payload)
        payloads.assertAllBack("freed once")
    }

    private companion object {
        const val SIZE = 64
    }
}
