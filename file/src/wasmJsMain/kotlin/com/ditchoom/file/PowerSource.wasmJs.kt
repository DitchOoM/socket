package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi

@ExperimentalIoApi
actual val PowerSource.Companion.System: PowerSource get() = UnknownPower
