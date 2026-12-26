package com.ditchoom.http.h3.foreign

import kotlin.test.Test

/** [ForeignHttp3ServerTests] against quic-go (`http3/docker-interop/quicgo`, UDP 4435, and 4436 for `/goaway`, on this host). */
class QuicGoHttp3Tests : ForeignHttp3ServerTests("quic-go", "127.0.0.1", 4435, QuicGoHttp3Tests::class, goawayPort = 4436) {
    @Test fun get() = getsAnswerAndBody()

    @Test fun largeDownload() = aLargeDownloadArrivesWhole()

    @Test fun unreadDownload() = aDownloadThatWaitsForItsReaderHoldsNobodyUp()

    @Test fun upload() = anUploadArrivesWhole()

    @Test fun head() = aHeadHasTheHeadersAndNoBody()

    @Test fun notFound() = a404IsItsOwnAnswerNotAFailure()

    @Test fun redirect() = aRedirectIsFollowed()

    @Test fun trailers() = trailersArrive()

    @Test fun twoHundredRequests() = twoHundredRequestsShareOneConnection()

    @Test fun goaway() = aGoawayEndsTheConnectionForNewCallsAndTheNextOneDialsAgain()

    @Test fun http3First() = http3FirstIsAnsweredOverQuic()

    @Test fun http3FirstWhenUdpIsSwallowed() = http3FirstFallsBackToHttp2AndRemembers(4437)
}
