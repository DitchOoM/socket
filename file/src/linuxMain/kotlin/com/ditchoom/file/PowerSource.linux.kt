package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi

private val system: PowerSource by lazy { SysPower(FileSystem.System) }

@ExperimentalIoApi
actual val PowerSource.Companion.System: PowerSource get() = system
