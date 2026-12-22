package com.ditchoom.api.proto.sample

/**
 * What a stand-in's lane method hands back. This prototype is compiled, never run: a stand-in opens no lane, so
 * there is no message of the block's [R] to hand back.
 */
@Suppress("UNCHECKED_CAST")
internal fun <R> noLaneToRun(): R = Unit as R
