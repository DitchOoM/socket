package com.ditchoom.tcp

import kotlin.test.Test

class JvmPlainHttpInTheServersPlaceTests {
    @Test
    fun anAnswerInPlainHttpIsAServerThatIsNotTrusted() = runTestNoTimeSkipping { assertPlainHttpIsNotTrusted() }
}
