package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi

private val system: PowerSource by lazy { if (isNode() && platformName() == "linux") SysPower(FileSystem.System) else UnknownPower }

@ExperimentalIoApi
actual val PowerSource.Companion.System: PowerSource get() = system
