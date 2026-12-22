package com.ditchoom.transport

import kotlinx.coroutines.CoroutineDispatcher

/**
 * Where this module's public suspend functions do work that may block a thread (the first read of the process's
 * descriptor limits), so it never runs on the caller's thread, which may be the Android main thread or a desktop UI
 * thread. `Dispatchers.IO` wherever one exists; JS has one thread and nothing to hand the work to.
 */
internal expect val blockingWork: CoroutineDispatcher

/**
 * The process's descriptor limit as code on [blockingWork] reads it: there the platform may ask for what a read on a caller's
 * thread must not (a JVM loads a library of its own for the first read).
 */
internal expect fun descriptorLimitOnBlockingWork(): com.ditchoom.io.DescriptorLimit
