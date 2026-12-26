package com.ditchoom.http.h3.foreign

import kotlin.test.Test

/** [ForeignHttp3ServerTests] against aioquic (`http3/docker-interop/run-server.sh start`, UDP 4433 on this host). */
class AioquicHttp3Tests : ForeignHttp3ServerTests("aioquic", "127.0.0.1", 4433, AioquicHttp3Tests::class) {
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
}
