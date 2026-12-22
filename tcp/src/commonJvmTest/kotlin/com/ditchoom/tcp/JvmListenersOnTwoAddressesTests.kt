package com.ditchoom.tcp

import kotlin.test.Test

class JvmListenersOnTwoAddressesTests {
    @Test
    fun listenersOnTwoAddressesOfThisMachineShareAPort() = runTestNoTimeSkipping { assertListenersOnTwoAddressesShareAPort() }
}
