package com.ditchoom.http.h3.fuzz

/** The Jazzer entry point (`wtCapsuleFuzz` names this class): the target itself is [WebTransportCapsuleTarget], common. */
object WebTransportCapsuleFuzzer {
    @JvmStatic
    fun fuzzerTestOneInput(data: ByteArray) = WebTransportCapsuleTarget.oneInput(data)
}
