package com.ditchoom.http.h1

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import kotlin.test.Test
import kotlin.test.assertEquals

/** A link cut inside a message may be dialed again: the kind's number is a name, and no bit of it says anything about trying again. */
class H1LossIsDialedAgainTests {
    @Test
    fun aLinkCutInsideAMessageIsTransient() {
        for (kind in listOf(H1Loss.Head, H1Loss.Content, H1Loss.Chunked)) {
            assertEquals<Retry>(Retry.Soon, End.Lost(kind).kind.retry, "$kind")
        }
    }
}
