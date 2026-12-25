@file:OptIn(ExperimentalStdlibApi::class)

package com.ditchoom.testshared

/** Tells [WasmLinearMemoryGuard] how many buffers the fixtures of this module still hold, so a class that keeps one fails by its own name. */
@EagerInitialization
private val told: Unit = WasmLinearMemoryGuard.fixturesAre(FixtureBuffers::stillOut)
