package com.ditchoom.http.h3

import com.ditchoom.http.quic.Http3QuicOptions
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The options `withHttp3` and `withHttp3Only` take have no word on how a server is checked or which client certificate is shown: that is
 * `HttpSettings.withTls`, for every version. Before, those options were the QUIC client's own, a check in them compiled, and the exception came
 * when the client was made (an app saw a screen that never left "Checking"). The type is what makes it impossible: this test is the tripwire for
 * a setting that would be added to it.
 */
class Http3QuicOptionsHaveNoCheckTest {
    @Test
    fun noMemberSpeaksOfHowAServerIsChecked() {
        val names = Http3QuicOptions::class.java.methods.map { it.name.lowercase() }
        val offenders = names.filter { n -> listOf("certificate", "identity", "verif", "trust", "pinned", "roots").any { it in n } }
        assertEquals(emptyList(), offenders)
    }
}
