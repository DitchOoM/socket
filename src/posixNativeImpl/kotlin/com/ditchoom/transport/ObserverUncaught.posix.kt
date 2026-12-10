package com.ditchoom.transport

import kotlin.experimental.ExperimentalNativeApi

/** The process's unhandled-exception hook, which ends the process unless the app set one. */
@OptIn(ExperimentalNativeApi::class)
internal actual fun uncaughtOnThisThread(failure: Throwable) = processUnhandledException(failure)
