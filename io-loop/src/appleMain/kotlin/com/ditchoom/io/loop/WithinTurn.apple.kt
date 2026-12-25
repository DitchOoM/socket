@file:OptIn(BetaInteropApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.autoreleasepool

@InternalIoApi
actual inline fun <R> withinTurn(turn: () -> R): R = autoreleasepool(turn)
