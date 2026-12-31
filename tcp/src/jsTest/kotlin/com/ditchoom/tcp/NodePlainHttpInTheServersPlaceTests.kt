package com.ditchoom.tcp

import kotlin.test.Test

class NodePlainHttpInTheServersPlaceTests {
    @Test
    fun anAnswerInPlainHttpIsAServerThatIsNotTrusted() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            assertPlainHttpIsNotTrusted()
        }
}
