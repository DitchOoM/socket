package com.ditchoom.ownership

import java.io.File
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every name of a library in `ownership.txt` and in the checkers is there in the version we build with: one that moved would switch its
 * check off. The names of this repository are looked up in its sources, by `scripts/OwnershipNamesCheck.java`.
 */
class LibraryNamesTest {
    private val classes =
        System
            .getProperty("java.class.path")
            .split(File.pathSeparator)
            .filter { it.endsWith(".jar") && ("coroutines" in it || "buffer" in it) }
            .flatMap { jar -> JarFile(jar).use { open -> open.entries().asSequence().map { it.name }.toList() } }
            .filter { it.endsWith(".class") && !it.startsWith("META-INF") }
            .groupBy { it.substringBeforeLast('/') }

    private fun load(name: String): Class<*>? = runCatching { Class.forName(name.replace('/', '.'), false, javaClass.classLoader) }.getOrNull()

    /** A function whose parameters are value classes has a hash behind its name. */
    private fun Class<*>.has(function: String) = (methods + declaredMethods).any { it.name == function || it.name.startsWith("$function-") || it.name.startsWith("$function$") }

    private fun inPackage(
        packageName: String,
        function: String,
    ) = classes[packageName].orEmpty().any { file -> file.endsWith("Kt.class") && load(file.removeSuffix(".class"))?.has(function) == true }

    private fun isThere(id: String): Boolean {
        val owner = id.substringBeforeLast('/')
        val name = id.substringAfterLast('/')
        if ('.' !in name) return inPackage(owner, name) || load(id) != null
        return load("$owner/${name.substringBeforeLast('.').replace('.', '$')}")?.has(name.substringAfterLast('.')) == true
    }

    private fun isALibrarys(id: String) = !id.startsWith("com/ditchoom/") || id.startsWith("com/ditchoom/buffer/")

    @Test
    fun everyLibraryNameIsThere() {
        val rules = Rules.read(File(System.getProperty("ownership.rules")))
        val functions = with(rules) { listOf(makers, collected, takers, guards, cancellable, unwraps, timers, arrivals, launches, STARTS, SAYS_AN_END, setOf(FLOW), EMITS) }.flatten()
        val missing = functions.filter { isALibrarys(it) && !isThere(it) }
        val ends =
            rules.owned.filterKeys(::isALibrarys).flatMap { (type, ends) ->
                ends.filterNot { load(type)?.has(it) == true || inPackage(type.substringBeforeLast('/'), it) }.map { "$type $it" }
            }
        assertEquals(emptyList(), missing + ends)
        assertEquals(listOf(false, false, true), listOf("kotlinx/coroutines/withContxt", "kotlinx/coroutines/Deferred.awaited", "kotlinx/coroutines/Deferred.await").map(::isThere))
    }
}
