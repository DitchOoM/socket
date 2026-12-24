package com.ditchoom.http.h2.client

import com.ditchoom.http.NotProcessed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.asEnd
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What a request that never got a stream is told: a lost link may be tried again at once, a peer that refused us for good may not. */
class Http2RefusedForGoodTests {
    @OptIn(InternalOutcomeApi::class)
    @Test
    fun aRefusalForGoodIsNotToldAsUnprocessed() {
        assertIs<NotProcessed>(Http2Core.unprocessed(End.Lost(LossKind.NetworkGone)))
        val refused = End.Lost.refusedForGood(LossKind.NetworkGone)
        assertSame(refused, Http2Core.unprocessed(refused))
    }

    /** A session dials a server that was not trusted again later; one request does not. */
    @OptIn(InternalSocketApi::class)
    @Test
    fun aServerThatWasNotTrustedIsNotToldAsUnprocessed() {
        val untrusted = Untrusted(TrustFailure.Chain(PeerCertificateRejection.NoPeerCertificate)).asEnd()
        assertSame(untrusted, Http2Core.unprocessed(untrusted))
    }
}
