package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.tls.ChainJudge
import com.ditchoom.transport.tls.SystemTrustVerdict
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * What [this] says of [chain]; a judge that throws has not said that it trusts the chain, so that is a refusal, as for a verifier. A caller that
 * left, or a bound that came, is no word of the judge's and passes through.
 */
internal suspend fun ChainJudge.judgedOrRefused(
    serverName: String,
    chain: List<ReadBuffer>,
): SystemTrustVerdict =
    try {
        judge(serverName, chain)
    } catch (e: Throwable) {
        currentCoroutineContext().ensureActive()
        SystemTrustVerdict.Refused(PeerCertificateRejection.RejectedByVerifier("the judge threw $e"))
    }
