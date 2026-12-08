@file:OptIn(ExperimentalNativeApi::class)

package com.ditchoom.socket.quic

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform

internal actual val isMobilePlatform: Boolean =
    when (Platform.osFamily) {
        OsFamily.IOS, OsFamily.TVOS, OsFamily.WATCHOS, OsFamily.ANDROID -> true
        else -> false
    }
