package com.ditchoom.socket.tools.heap

import kotlinx.coroutines.CompletableDeferred

/** Coroutines that park on lines marked `parks: <where>`, for a heap dump to find them there. */
internal object HeapFixtures {
    suspend fun readerParks(gate: CompletableDeferred<Int>): Int {
        val got = gate.await() // parks: reader
        return got + 1
    }

    suspend fun writerParks(gate: CompletableDeferred<Int>): Int {
        val got = nested(gate) // parks: writer outer
        return got + 1
    }

    private suspend fun nested(gate: CompletableDeferred<Int>): Int {
        val got = gate.await() // parks: writer inner
        return got * 2
    }
}
