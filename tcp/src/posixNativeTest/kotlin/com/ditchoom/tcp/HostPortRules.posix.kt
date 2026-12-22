@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.tcp

import kotlin.native.OsFamily
import kotlin.native.Platform

internal actual val hostLetsAnyoneListenBelow1024OnEveryAddress: Boolean = Platform.osFamily == OsFamily.MACOSX
