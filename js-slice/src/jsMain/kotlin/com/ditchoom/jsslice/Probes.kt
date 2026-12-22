@file:OptIn(ExperimentalJsExport::class, ExperimentalJsStatic::class)
@file:Suppress("unused")

package com.ditchoom.jsslice

import com.ditchoom.address.Port
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Outcome
import kotlin.time.Duration

// What @JsExport says to each Kotlin shape our API uses. Every declaration here is read in the findings table against the
// generated d.ts and the compiler's own warnings/errors. Kept in the probe so the table is reproducible.

@JsExport @JvmInline value class P1(val n: Int)

@JsExport fun valueClassParam(p: P1): Int = p.n

@JsExport fun valueClassReturn(n: Int): P1 = P1(n)

@JsExport fun libraryValueClass(p: Port): Int = 0

@JsExport fun outcomeReturn(): Outcome<String> = Outcome.ok("x")

@JsExport fun longParam(n: Long): Long = n + 1

@JsExport class WithLong(val total: Long, val time: Duration)

@JsExport sealed interface SealedI { val tag: String }

@JsExport data class DataCase(val a: Int, val b: String) : SealedI { override val tag: String get() = "data" }

@JsExport object ObjCase : SealedI { override val tag: String get() = "obj" }

@JsExport enum class Color { Red, Green }

@JsExport fun byteArrayBack(): ByteArray = ByteArray(3)

@JsExport fun readBufferParam(b: ReadBuffer): Int = b.remaining()

@JsExport fun listBack(): List<String> = listOf("a")

@JsExport fun mapBack(): Map<String, Int> = mapOf("a" to 1)

@JsExport fun arrayBack(): Array<String> = arrayOf("a")

@JsExport fun lambdaParam(f: (Int) -> Int): Int = f(1)

@JsExport fun defaulted(a: Int, b: String = "x"): String = "$a$b"

@JsExport inline fun inlineFun(f: () -> Int): Int = f()

@JsExport inline fun <reified T> reifiedFun(x: Any): Boolean = x is T

@JsExport fun <T> genericFun(x: T): T = x

@JsExport suspend fun suspendFun(): Int = 1

@JsExport fun nullableBack(): String? = null

@JsExport fun failureBack(): com.ditchoom.outcome.Failure = com.ditchoom.outcome.End.PeerFinished
