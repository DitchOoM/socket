package com.ditchoom.tcp

import kotlin.test.Test

class LinuxPlainHttpInTheServersPlaceTests {
    @Test
    fun anAnswerInPlainHttpIsAServerThatIsNotTrusted() = runTestNoTimeSkipping { assertPlainHttpIsNotTrusted() }
}
