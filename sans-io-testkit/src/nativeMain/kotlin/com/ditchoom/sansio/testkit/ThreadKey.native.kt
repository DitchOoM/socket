@file:OptIn(kotlin.native.concurrent.ObsoleteWorkersApi::class, kotlin.ExperimentalStdlibApi::class)

package com.ditchoom.sansio.testkit

import kotlin.native.concurrent.Worker

internal actual fun currentThreadKey(): Long = Worker.current.platformThreadId.toLong()
