@file:OptIn(ExperimentalNativeApi::class)

package com.ditchoom.quic.quiche.trace

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.identityHashCode

internal actual fun identityOf(any: Any): Int = any.identityHashCode()
