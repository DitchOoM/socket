package com.ditchoom.ownership

import java.io.File

/**
 * What the checkers know of our code, from `ownership.txt`, one fact a line. What is said of a class holds for all that extends it, and
 * of a function for all that overrides it ([Known]):
 *
 * - `owned <class> <function>...`: whoever has one gives it on, or ends it with one of these functions;
 * - `carries <class>`: holds something owned and has no end itself: only a caller who never sees it is told;
 * - `makes <function>`: what it answers is its caller's;
 * - `collected <function>`: a maker called on what it answers makes something the garbage collector takes: nobody owes it an end;
 * - `takes <function>`: whom it is called on, or given, is its own from then on;
 * - `guard <function>`: what is made in its block is ended by it when the caller never sees it;
 * - `cancellable <function>`: a call whose caller, cancelled meanwhile, never sees what it answered;
 * - `unwraps <function>`: answers what its receiver holds;
 * - `timer <function>`: waits for a time, so that nobody waits for the work behind it;
 * - `arrival <function>`: takes what arrived out of what it is called on, which then has it no more;
 * - `launch <function or class>`: may start a coroutine whose end nobody is told.
 */
internal class Rules(
    val owned: Map<String, Set<String>>,
    val carriers: Set<String>,
    val makers: Set<String>,
    val collected: Set<String>,
    val takers: Set<String>,
    val guards: Set<String>,
    val cancellable: Set<String>,
    val unwraps: Set<String>,
    val timers: Set<String>,
    val arrivals: Set<String>,
    val launches: Set<String>,
) {
    companion object {
        private val KINDS = setOf("owned", "carries", "makes", "collected", "takes", "guard", "cancellable", "unwraps", "timer", "arrival", "launch")

        fun read(file: File): Rules {
            val facts =
                file
                    .readLines()
                    .map { it.substringBefore('#').trim() }
                    .filter { it.isNotEmpty() }
                    .map { it.split(Regex("\\s+")) }

            fun named(kind: String) = facts.filter { it[0] == kind }

            fun ids(kind: String) = named(kind).map { it[1] }.toSet()
            require(facts.all { it[0] in KINDS }) { "$file: a line of no known kind" }
            return Rules(
                named("owned").associate { it[1] to it.drop(2).toSet() },
                ids("carries"),
                ids("makes"),
                ids("collected"),
                ids("takes"),
                ids("guard"),
                ids("cancellable"),
                ids("unwraps"),
                ids("timer"),
                ids("arrival"),
                ids("launch"),
            )
        }
    }
}
