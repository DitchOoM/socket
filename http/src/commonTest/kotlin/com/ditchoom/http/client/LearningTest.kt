package com.ditchoom.http.client

import kotlin.test.Test
import kotlin.test.assertTrue

/** The server's demand for HTTP/1.1 stands, whatever ends after it. */
class LearningTest {
    @Test
    fun aHandshakeThatEndsAfterTheDemandDoesNotWeakenIt() {
        val learned = Learning()
        learned.demandsHttp11()
        learned.picksHttp11()
        assertTrue(learned.wantsHttp11())
        assertTrue(learned.speaksHttp11 { false }, "with no connection left it is still known")
    }

    @Test
    fun aDemandBetweenTheLookAndTheForgettingStands() {
        val learned = Learning()
        learned.picksHttp11()
        val spoke =
            learned.speaksHttp11 {
                learned.demandsHttp11()
                false
            }
        assertTrue(spoke, "the call that looked goes over HTTP/1.1 too")
        assertTrue(learned.wantsHttp11())
    }
}
