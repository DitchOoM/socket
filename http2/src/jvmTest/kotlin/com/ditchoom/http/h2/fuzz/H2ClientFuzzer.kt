package com.ditchoom.http.h2.fuzz

/** The Jazzer entry point (`http2ClientFuzz` names this class): the target itself is [H2ClientFuzzTarget], common. */
object H2ClientFuzzer {
    @JvmStatic
    fun fuzzerTestOneInput(data: ByteArray) = H2ClientFuzzTarget.oneInput(data)
}
