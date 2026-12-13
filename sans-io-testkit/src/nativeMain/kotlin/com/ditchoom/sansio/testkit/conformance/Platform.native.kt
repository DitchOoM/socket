@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.sansio.testkit.conformance

import kotlin.native.Platform

internal actual fun platformName(): String = "native-${Platform.osFamily.name.lowercase()}-${Platform.cpuArchitecture.name.lowercase()}"

internal actual fun budgetScale(): Int = 3
