package com.ditchoom.tcp

import kotlin.test.Test

class LinuxListenersOnTwoAddressesTests {
    @Test
    fun listenersOnTwoAddressesOfThisMachineShareAPort() =
        runTestNoTimeSkipping { assertListenersOnTwoAddressesShareAPort() }
}
