package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

@InternalIoApi
actual inline fun <R> withinTurn(turn: () -> R): R = turn()
