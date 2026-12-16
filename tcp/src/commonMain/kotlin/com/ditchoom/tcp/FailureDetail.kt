package com.ditchoom.tcp

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What a failed connect knew that its public answer does not carry: the last few snapshots a stalled TLS handshake took of
 * itself (Linux native), newest last. A failed dial answers `Unreachable(why)`, which holds no cause and whose shape is public
 * API, so the detail lives here for a test's failure text and its flight file. Written only on a failure path; bounded; text
 * that names no peer address and no host name.
 */
@OptIn(ExperimentalAtomicApi::class)
internal object FailureDetail {
    private const val KEPT = 8
    private val notes = AtomicReference<List<String>>(emptyList())

    fun note(text: String) {
        while (true) {
            val now = notes.load()
            if (notes.compareAndSet(now, (now + text).takeLast(KEPT))) return
        }
    }

    fun recent(): List<String> = notes.load()

    fun clear() = notes.store(emptyList())
}
